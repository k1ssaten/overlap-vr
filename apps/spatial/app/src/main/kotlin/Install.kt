package io.github.haor.overlap

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import io.github.haor.overlap.core.Apk
import io.github.haor.overlap.core.HeadsetUpdate
import io.github.haor.overlap.core.UpdateProblem
import java.io.File

/** The receiver has no intent filter and is not exported. Only our session gets this callback. */
class InstallResult : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (id < 0 || id != Updates.session) return
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                if (confirm == null) abandonInstall(context, UpdateProblem.REFUSED)
                else Updates.confirmation = confirm
            }
            PackageInstaller.STATUS_SUCCESS -> Updates.finish(null)
            PackageInstaller.STATUS_FAILURE_STORAGE -> Updates.finish(UpdateProblem.SPACE)
            PackageInstaller.STATUS_FAILURE_ABORTED -> Updates.finish(UpdateProblem.CANCELLED)
            else -> Updates.finish(UpdateProblem.REFUSED)
        }
    }
}

/** A committed session can still be waiting for a system window that could not open. */
internal fun abandonInstall(context: Context, reason: UpdateProblem) {
    val id = Updates.session
    Updates.finish(reason)
    try {
        context.packageManager.packageInstaller.abandonSession(id)
    } catch (_: SecurityException) {
        // The system already removed the session.
    }
}

private fun PackageInfo.apk() =
    Apk(
        packageName,
        longVersionCode,
        versionName,
        signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet().orEmpty(),
    )

/** The caller owns this session until commit, including during cancellation of the IO worker. */
internal class Install(private val context: Context) : AutoCloseable {
    private val pm = context.packageManager
    private val installer = pm.packageInstaller
    private var id = -1

    fun prepare(release: HeadsetUpdate, apk: File, active: () -> Unit): Boolean {
        val flags =
            PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        val current = pm.getPackageInfo(context.packageName, flags)
        val candidate = pm.getPackageArchiveInfo(apk.path, flags)
        release.verify(current.apk(), candidate?.apk())
        if (!pm.canRequestPackageInstalls()) return false
        active()
        val params =
            PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                setSize(apk.length())
            }
        id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { input ->
                    val chunk = ByteArray(65536)
                    while (true) {
                        active()
                        val n = input.read(chunk)
                        if (n < 0) break
                        out.write(chunk, 0, n)
                    }
                }
                session.fsync(out)
            }
        }
        return true
    }

    /** On the main thread, exclude a new camera job before stopping the running service. */
    fun commit(): Boolean {
        val status =
            PendingIntent.getBroadcast(
                context,
                id,
                Intent(context, InstallResult::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
        installer.openSession(id).use { session ->
            if (!cameraOwner.compareAndSet(CameraOwner.IDLE, CameraOwner.INSTALL)) return false
            Updates.session = id
            Hub.stop()
            context.stopService(Intent(context, Runner::class.java))
            session.commit(status.intentSender)
            id = -1
        }
        return true
    }

    override fun close() {
        if (id >= 0) installer.abandonSession(id)
    }
}
