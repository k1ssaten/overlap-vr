@file:JvmName("Safety")

package io.github.haor.overlap

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.haor.overlap.core.SleepTime
import io.github.haor.overlap.core.Wake
import io.github.haor.overlap.Foreground.visible
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow

private enum class CameraService {
    IDLE,
    UNAVAILABLE,
    TRACKING,
    CAMERA,
}

// Start, stop and revocation all use the Hub monitor. Readers need one snapshot.
@Volatile private var service = CameraService.IDLE
internal val alive
    get() =
        when (service) {
            CameraService.TRACKING,
            CameraService.CAMERA -> true
            else -> false
        }
internal val Hub.cameraService
    get() = service == CameraService.CAMERA
val Hub.serviceUnavailable
    get() = service == CameraService.UNAVAILABLE

fun Hub.serviceRefused() = synchronized(this) { if (!alive) service = CameraService.UNAVAILABLE }

internal fun Hub.startService(camera: Boolean): Boolean {
    check(Thread.holdsLock(this))
    if (cameraService != camera) note("camera service: $camera")
    val starting = !alive
    service = if (camera) CameraService.CAMERA else CameraService.TRACKING
    return starting
}

internal fun Hub.stopService() {
    check(Thread.holdsLock(this))
    service = CameraService.UNAVAILABLE
    screenOff()
}

internal fun Hub.checkPermission() {
    if (!cameraService || !cameraWanted() || hasCameraPermission()) return
    synchronized(this) {
        if (cameraService) {
            service = CameraService.TRACKING
            note("camera permission revoked")
        }
    }
}

internal val wake = Wake(Device.rest)
private val displayRead = Any()
@Volatile
internal var displaySince = Double.POSITIVE_INFINITY
    private set

// The worker often sees the display go dark before the broadcast arrives.
@Volatile
internal var darkSince = Double.POSITIVE_INFINITY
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

internal fun Hub.watchDisplay(c: Context) {
    c.registerReceiver(
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                screenOff()
                Visit.displayOff()
                note("display off")
                val pending = goAsync()
                Diagnostics.flush { pending.finish() }
            }
        },
        IntentFilter(Intent.ACTION_SCREEN_OFF),
        Context.RECEIVER_NOT_EXPORTED,
    )
}

// A solver can still own the pictures after its window has closed.
internal enum class CameraOwner {
    IDLE,
    LOOK,
    MEASUREMENT,
    INSTALL;

    val capturing
        get() = this == LOOK || this == MEASUREMENT
}

/**
 * One user of the cameras at a time. A measurement goes before the looks that nobody has asked for:
 * it says that it waits, the look in progress ends, and no other one begins.
 */
internal class CameraTurns(private val finishing: () -> Boolean) {
    val owner = MutableStateFlow(CameraOwner.IDLE)

    /** A measurement waits for the cameras. */
    @Volatile
    var asked = false
        private set

    private fun take(next: CameraOwner) =
        !finishing() && owner.compareAndSet(CameraOwner.IDLE, next)

    fun look() = !asked && take(CameraOwner.LOOK)

    /** False: [wanted] has ended before the cameras were free. */
    suspend fun measure(wanted: () -> Boolean): Boolean {
        asked = true
        try {
            while (wanted()) {
                if (take(CameraOwner.MEASUREMENT)) return true
                delay(30)
            }
            return false
        } finally {
            asked = false
        }
    }

    fun end() {
        owner.value = CameraOwner.IDLE
    }
}

internal val cameraTurns = CameraTurns { finishingCapture }
internal val cameraOwner = cameraTurns.owner
internal val measuringStations
    get() = cameraOwner.value.capturing

/** Without permission, the system can stop this app after 30 s in the background. */
private var exempt by mutableStateOf(true)
val Hub.staysAwake
    get() = exempt

fun Hub.lookAtPower() {
    exempt =
        context
            .getSystemService(PowerManager::class.java)
            .isIgnoringBatteryOptimizations(context.packageName)
}

/** The headset is awake, but does not know where it is. */
val Hub.lost
    get() = wake.lost(bootTime())

internal fun Hub.cameraReady() = cameraService && hasCameraPermission() && awake() && currentRoom()

/** Ask this immediately before the cameras are opened. [awake] tells if they may stay open. */
fun Hub.camerasMayOpen() = cameraReady() && poseReady(false)

// Exposure calls this after the last display query, which can outlast permission or service.
internal fun Hub.poseReady(opened: Boolean) =
    hasCameraPermission() && cameraService && currentRoom() && wake.poseReady(bootTime(), opened)

/** The same for a session that only calculates and never asks for a picture. */
fun Hub.networksMayLoad() = cameraReady() && wake.mayLoad(bootTime(), visible)

private fun Hub.hasCameraPermission() =
    context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

val Hub.epoch
    get() = wake.epoch

val Hub.noCamera
    get() = alive && (!cameraService || !hasCameraPermission())

// Loading and loaded sessions must also end when the game has the headset to itself.
private fun cameraWanted() = visible || measuringStations || Foreground.justHidden

fun Hub.mayUseCamera() = cameraService && cameraWanted() && awake() && !lost

/** True only while the display is on. No camera work may go on otherwise. */
fun Hub.awake(): Boolean {
    check(!Thread.holdsLock(outgoing)) { "Release outgoing before querying the display" }
    // A system display query can block. Pose ingestion and screen-off must not wait behind it.
    return synchronized(displayRead) {
        val before = epoch
        val on =
            context.getSystemService(PowerManager::class.java).isInteractive &&
                context
                    .getSystemService(DisplayManager::class.java)
                    .getDisplay(Display.DEFAULT_DISPLAY)
                    ?.state == Display.STATE_ON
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
fun Hub.awakeFor() = if (awake()) wake.awake(bootTime()) else .0

/** The time that the headset has slept since its start, s. */
internal fun slept(): Double? {
    val sample = SleepTime.read(System::nanoTime, SystemClock::elapsedRealtimeNanos)
    if (sample.seconds == null) Hub.note("sleep clock sample too wide: ${sample.width / 1000} us")
    return sample.seconds
}
