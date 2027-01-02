@file:JvmName("Safety")

package io.github.haor.overlap

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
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
import io.github.haor.overlap.core.Wake
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow

internal object AndroidSystem : HeadsetSystem {
    override fun bootNanos() = SystemClock.elapsedRealtimeNanos()

    override fun awakeNanos() = System.nanoTime()

    override fun cameraPermission() =
        Hub.context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun serviceDenied(error: RuntimeException) =
        error is ForegroundServiceStartNotAllowedException || error is SecurityException

    override fun displayOn() =
        Hub.context.getSystemService(PowerManager::class.java).isInteractive &&
            Hub.context
                .getSystemService(DisplayManager::class.java)
                .getDisplay(Display.DEFAULT_DISPLAY)
                ?.state == Display.STATE_ON

    override fun watchDisplay(off: () -> Unit) {
        Hub.context.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    off()
                    val pending = goAsync()
                    Diagnostics.flush { pending.finish() }
                }
            },
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            Context.RECEIVER_NOT_EXPORTED,
        )
    }
}

internal val wake = Wake(Device.rest)
internal val alive
    get() = Hub.safety.alive
internal val Hub.cameraService
    get() = safety.cameraService
val Hub.serviceUnavailable
    get() = safety.serviceUnavailable

internal val displaySince
    get() = Hub.safety.displaySince
internal val darkSince
    get() = Hub.safety.darkSince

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

val Hub.lost
    get() = safety.lost
val Hub.epoch
    get() = safety.epoch
val Hub.noCamera
    get() = safety.noCamera

internal fun Hub.cameraReady() = safety.cameraReady()

internal fun Hub.poseReady(opened: Boolean) = safety.poseReady(opened)

fun Hub.camerasMayOpen() = safety.camerasMayOpen()

fun Hub.networksMayLoad() = safety.networksMayLoad()

fun Hub.mayUseCamera() = safety.mayUseCamera()

fun Hub.awake() = safety.awake()

fun Hub.awakeFor() = safety.awakeFor()

internal fun slept() = Hub.safety.slept()
