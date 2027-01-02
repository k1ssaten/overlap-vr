package io.github.haor.overlap

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import io.github.haor.overlap.core.AnchorReading
import io.github.haor.overlap.core.guardedRead
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal fun Context.anchorStopFile() = File(noBackupFilesDir, "anchor-stop")

private const val STOP = -1
private const val FOUND = 0
private const val MISSING = 1
private const val UNAVAILABLE = 2
private const val NO_SLOT = 3

/** No Stage, cameras, link or pose stream in this process. */
class AnchorService : Service() {
    private val worker = HandlerThread("anchors")

    private external fun read(id: String?, survey: Boolean, out: FloatArray): Int

    override fun onCreate() {
        super.onCreate()
        worker.start()
    }

    override fun onDestroy() {
        worker.quitSafely()
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder =
        Messenger(
                Handler(worker.looper) { request ->
                    val response = sample(request.data.getString("key"), request.arg1 == 1)
                    try {
                        request.replyTo.send(response)
                    } catch (_: RemoteException) {
                        // The caller has exited. No one is waiting for this sample.
                    }
                    true
                }
            )
            .binder

    private fun sample(id: String?, survey: Boolean): Message {
        val values = FloatArray(22)
        var code = STOP
        var start = bootTime()
        var end = start
        try {
            val ok =
                guardedRead(anchorStopFile()) {
                    System.loadLibrary("anchors")
                    start = bootTime()
                    code = read(id, survey, values)
                    end = bootTime()
                    code in FOUND..NO_SLOT
                }
            if (!ok) code = STOP
        } catch (_: IOException) {
            code = STOP
        } catch (_: LinkageError) {
            code = STOP
        }
        return Message.obtain().apply {
            what = code
            data =
                Bundle().apply {
                    putDouble("start", start)
                    putDouble("end", end)
                    if (code != STOP) putFloatArray("values", values)
                }
        }
    }
}

internal class AnchorSample(val status: String, val row: AnchorReading? = null)

/** Keep the binding across sleep. PICO may refuse to start a new background process. */
internal class AnchorReader(private val context: Context) : ServiceConnection {
    private val ready = CompletableDeferred<Messenger?>()
    private var bound = false
    @Volatile private var stopped = false
    @Volatile private var pending: CompletableDeferred<Pair<Int, Bundle>?>? = null

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        ready.complete(Messenger(binder))
    }

    override fun onServiceDisconnected(name: ComponentName) {
        stopped = true
        ready.complete(null)
        pending?.complete(null)
    }

    fun close() {
        if (bound) context.unbindService(this)
        bound = false
    }

    suspend fun sample(id: UUID?, survey: Boolean): AnchorSample {
        if (stopped) return AnchorSample("stopped")
        if (!bound) {
            bound =
                context.bindService(
                    Intent(context, AnchorService::class.java),
                    this,
                    Context.BIND_AUTO_CREATE,
                )
            if (!bound) return AnchorSample("unbound")
        }
        val result = CompletableDeferred<Pair<Int, Bundle>?>()
        pending = result
        try {
            return withTimeoutOrNull(3000) {
                val service = ready.await() ?: return@withTimeoutOrNull AnchorSample("disconnected")
                service.send(
                    Message.obtain().apply {
                        arg1 = if (survey) 1 else 0
                        data = Bundle().apply { putString("key", id?.toString()) }
                        replyTo =
                            Messenger(
                                Handler(Looper.getMainLooper()) { reply ->
                                    result.complete(reply.what to reply.data)
                                    true
                                }
                            )
                    }
                )
                val (code, data) =
                    result.await() ?: return@withTimeoutOrNull AnchorSample("disconnected")
                decode(code, data)
            } ?: AnchorSample("timeout").also { stopped = true }
        } catch (_: RemoteException) {
            stopped = true
            return AnchorSample("disconnected")
        } finally {
            pending = null
        }
    }

    private fun decode(code: Int, data: Bundle): AnchorSample {
        val status =
            when (code) {
                FOUND -> "found"
                MISSING -> "missing"
                UNAVAILABLE -> "no-library"
                NO_SLOT -> "no-anchor"
                else -> {
                    stopped = true
                    return AnchorSample("stopped")
                }
            }
        val values = checkNotNull(data.getFloatArray("values"))
        fun block(at: Int, n: Int) = DoubleArray(n) { values[at + it].toDouble() }
        fun pose(p: Int, q: Int) = AnchorReading.trackingPose(block(p, 3), block(q, 4))
        val row =
            AnchorReading(
                data.getDouble("start"),
                data.getDouble("end"),
                if (code == FOUND) pose(4, 0) else null,
                if (code == FOUND) pose(11, 7) else null,
                if ((17..20).any { values[it] != 0f }) pose(14, 17) else null,
                when (values[21]) {
                    1f -> true
                    -1f -> false
                    else -> null
                },
            )
        return AnchorSample(status, row)
    }
}
