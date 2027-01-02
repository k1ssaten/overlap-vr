package io.github.haor.overlap

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * Keeps the head poses and the link to the PC at work while the user plays. It ends by itself when
 * nobody needs it.
 */
class Runner : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val look =
        object : Runnable {
            override fun run() {
                if (!Foreground.visible && Hub.pc == null && awakeTime() - Hub.idleSince > IDLE)
                    stopSelf()
                else handler.postDelayed(this, 30_000)
            }
        }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (cameraOwner.value == CameraOwner.INSTALL) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val channel =
            NotificationChannel(
                "link",
                getString(R.string.link_channel),
                NotificationManager.IMPORTANCE_LOW,
            )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val open =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
        val note =
            Notification.Builder(this, "link")
                .setSmallIcon(R.drawable.ic_note)
                .setContentTitle(getString(R.string.link_title))
                .setContentText(getString(R.string.link_text))
                .setContentIntent(open)
                .setOngoing(true)
                .build()
        // The camera type lets the app look for the stations by itself after a sleep.
        val link = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        val camera = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        val permitted =
            intent != null &&
                checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        // A repeat start can arrive after onStop. Keep the active type until permission is lost.
        if (permitted && Hub.cameraService && !Foreground.visible) return START_NOT_STICKY
        var useCamera = permitted && Foreground.visible
        try {
            try {
                startForeground(1, note, if (useCamera) link or camera else link)
            } catch (e: SecurityException) {
                if (!useCamera) throw e
                Hub.note("no camera in the background: $e")
                useCamera = false
                startForeground(1, note, link)
            }
        } catch (e: RuntimeException) {
            if (e !is ForegroundServiceStartNotAllowedException && e !is SecurityException) throw e
            Hub.serviceRefused()
            Hub.note("foreground service refused: $e")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        Hub.start(useCamera)
        if (useCamera && BuildConfig.FLAVOR == "headset") Hub.brain.warm()
        handler.removeCallbacks(look)
        handler.postDelayed(look, 30_000)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(look)
        Hub.stop()
        super.onDestroy()
    }

    companion object {
        /**
         * Without a PC and without a window the service ends after this time awake, s. A night asleep
         * is no reason to end: the user starts the stream first thing in the morning.
         */
        const val IDLE = 900.0

        fun start(c: Context) {
            if (cameraOwner.value == CameraOwner.INSTALL) return
            try {
                c.startForegroundService(Intent(c, Runner::class.java))
            } catch (e: RuntimeException) {
                if (e !is ForegroundServiceStartNotAllowedException && e !is SecurityException)
                    throw e
                Hub.serviceRefused()
                Hub.note("foreground service refused: $e")
            }
        }
    }
}
