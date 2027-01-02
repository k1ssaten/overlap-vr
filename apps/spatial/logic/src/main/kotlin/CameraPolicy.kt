package io.github.haor.overlap

import io.github.haor.overlap.core.SleepTime
import io.github.haor.overlap.core.Wake

/** Service changes use the owner's monitor. Display reads take displayRead, then wake. */
class CameraPolicy(
    private val system: HeadsetSystem,
    private val wake: Wake,
    private val owner: Any,
    private val outgoing: Any,
    private val currentRoom: () -> Boolean,
    private val measuring: () -> Boolean,
    private val note: (String) -> Unit,
) {
    private val awakeNanos = system::awakeNanos
    private val bootNanos = system::bootNanos

    private fun bootTime() = system.bootNanos() * 1e-9

    // Activities and Stage compositions overlap. Only the main thread counts them.
    @Volatile private var count = 0
    @Volatile private var hiddenAt = Double.NEGATIVE_INFINITY

    val visible
        get() = count > 0

    // Keep a warm loader through a brief gap between the window and the Stage.
    private val justHidden
        get() = bootTime() - hiddenAt < 1

    fun show() {
        count++
    }

    fun hide() {
        if (count == 1) hiddenAt = bootTime()
        count--
    }

    private enum class CameraService {
        IDLE,
        UNAVAILABLE,
        TRACKING,
        CAMERA,
    }

    // Start, stop and revocation all use the owner monitor. Readers need one snapshot.
    @Volatile private var service = CameraService.IDLE
    val alive
        get() =
            when (service) {
                CameraService.TRACKING,
                CameraService.CAMERA -> true
                else -> false
            }
    val cameraService
        get() = service == CameraService.CAMERA
    val serviceUnavailable
        get() = service == CameraService.UNAVAILABLE

    private fun serviceRefused() = synchronized(owner) { if (!alive) service = CameraService.UNAVAILABLE }

    fun startService(camera: Boolean): Boolean {
        check(Thread.holdsLock(owner))
        if (cameraService != camera) note("camera service: $camera")
        val starting = !alive
        service = if (camera) CameraService.CAMERA else CameraService.TRACKING
        return starting
    }

    fun stopService() {
        check(Thread.holdsLock(owner))
        service = CameraService.UNAVAILABLE
        screenOff()
    }

    fun checkPermission() {
        if (!cameraService || !cameraWanted() || system.cameraPermission()) return
        synchronized(owner) {
            if (cameraService) {
                service = CameraService.TRACKING
                note("camera permission revoked")
            }
        }
    }

    enum class Start { KEEP, TRACKING, CAMERA, REFUSED }

    /** A repeat start after onStop must keep the active type until permission is lost. */
    fun promote(hasIntent: Boolean, start: (Boolean) -> Unit): Start {
        val permitted = hasIntent && system.cameraPermission()
        if (permitted && cameraService && !visible) return Start.KEEP
        var useCamera = permitted && visible
        try {
            try {
                start(useCamera)
            } catch (e: SecurityException) {
                if (!useCamera) throw e
                note("no camera in the background: $e")
                useCamera = false
                start(false)
            }
        } catch (e: RuntimeException) {
            refused(e)
            return Start.REFUSED
        }
        return if (useCamera) Start.CAMERA else Start.TRACKING
    }

    fun requestService(start: () -> Unit) {
        try {
            start()
        } catch (e: RuntimeException) {
            refused(e)
        }
    }

    private fun refused(e: RuntimeException) {
        if (!system.serviceDenied(e)) throw e
        serviceRefused()
        note("foreground service refused: $e")
    }

    private val displayRead = Any()
    @Volatile
    var displaySince = Double.POSITIVE_INFINITY
        private set

    // The worker often sees the display go dark before the broadcast arrives.
    @Volatile
    var darkSince = Double.POSITIVE_INFINITY
        private set

    private fun dark(now: Double) {
        if (displaySince.isFinite() || !darkSince.isFinite()) darkSince = now
        displaySince = Double.POSITIVE_INFINITY
    }

    private fun screenOff() =
        synchronized(wake) {
            val now = bootTime()
            dark(now)
            wake.look(now, false, slept())
        }

    fun watchDisplay(onOff: () -> Unit) {
        system.watchDisplay {
            screenOff()
            onOff()
            note("display off")
        }
    }

    /** The headset is awake, but does not know where it is. */
    val lost
        get() = wake.lost(bootTime())

    fun cameraReady() = cameraService && system.cameraPermission() && awake() && currentRoom()

    /** Ask this immediately before the cameras are opened. [awake] tells if they may stay open. */
    fun camerasMayOpen() = cameraReady() && poseReady(false)

    // Exposure calls this after the last display query, which can outlast permission or service.
    fun poseReady(opened: Boolean) =
        system.cameraPermission() && cameraService && currentRoom() && wake.poseReady(bootTime(), opened)

    /** The same for a session that only calculates and never asks for a picture. */
    fun networksMayLoad() = cameraReady() && wake.mayLoad(bootTime(), visible)

    val epoch
        get() = wake.epoch

    val noCamera
        get() = alive && (!cameraService || !system.cameraPermission())

    // Loading and loaded sessions must also end when the game has the headset to itself.
    private fun cameraWanted() = visible || measuring() || justHidden

    fun mayUseCamera() = cameraService && cameraWanted() && awake() && !lost

    /** True only while the display is on. No camera work may go on otherwise. */
    fun awake(): Boolean {
        check(!Thread.holdsLock(outgoing)) { "Release outgoing before querying the display" }
        // A system display query can block. Pose ingestion and screen-off must not wait behind it.
        return synchronized(displayRead) {
            val before = epoch
            val on = system.displayOn()
            synchronized(wake) {
                val current = on && before == epoch
                val now = bootTime()
                val sleep = slept()
                wake.look(now, current, sleep)
                if (!current) dark(now)
                else if (!displaySince.isFinite()) {
                    displaySince = now
                    note("display on")
                }
                current && sleep != null
            }
        }
    }

    /** Continuous display time, including a sleep that fell between two checks by the room. */
    fun awakeFor() = if (awake()) wake.awake(bootTime()) else .0

    /** The time that the headset has slept since its start, s. */
    fun slept(): Double? {
        val sample = SleepTime.read(awakeNanos, bootNanos)
        if (sample.seconds == null) note("sleep clock sample too wide: ${sample.width / 1000} us")
        return sample.seconds
    }
}
