package io.github.haor.overlap

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Pause
import io.github.haor.overlap.core.quatMatrix
import io.github.haor.overlap.core.vec
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

const val TAG = "Overlap"

// Native timestamps are positive. A negative one carries the service's exit
// code to the app and its PC log, even when the first pose never arrived.
private fun poseTime(ns: Long): Double {
    if (ns > 0) return ns * 1e-9
    val reason =
        when (-ns) {
            1L -> "system tracking library unavailable"
            2L -> "required tracking functions missing"
            3L -> "cannot create tracking client"
            5L -> "unknown system pose layout"
            6L -> "cannot load bundled pose reader"
            else -> "invalid pose header"
        }
    throw IOException(reason)
}

/** A head pose: s on the boot clock, m, rotation w x y z. */
class HeadPose(
    val t: Double,
    val p: DoubleArray,
    val q: DoubleArray,
    val local: Move? = null,
    val map: Pause.Comparison? = null,
    val firstInStream: Boolean = false,
    val frame: MapSample? = null,
)

/** The optional stationary frame travels with the pose at which the system was asked for it. */
class MapSample(val start: Double, val end: Double, val stationary: Move)

internal fun ByteBuffer.mapSample(): MapSample {
    val start = long * 1e-9
    val end = long * 1e-9
    val p = DoubleArray(3) { float.toDouble() }
    val q = DoubleArray(4) { float.toDouble() }
    // The tracking basis is (-y, x, z). The native quaternion is wxyz.
    val rotation = quatMatrix(doubleArrayOf(-q[2], q[1], q[3], q[0]))
    return MapSample(start, end, Move(rotation, vec(-p[1], p[0], p[2])))
}

internal enum class PoseFailure {
    RETRYING,
    REPEATED,
}

/** Main thread. Only a pose proves the new reader works. A binding alone proves nothing. */
internal class PoseRetry(private val bind: () -> Unit, private val later: (Long, Runnable) -> Unit) {
    private var needed = false
    private var pending: Runnable? = null
    private var pause = 1000L
    var failure by mutableStateOf<PoseFailure?>(null)
        private set

    fun start() {
        if (needed) return
        needed = true
        bind()
    }

    fun stop() {
        needed = false
        pending = null
        received()
    }

    fun received() {
        failure = null
        pause = 1000L
    }

    fun ended(reconnecting: Boolean = false) {
        if (!needed || pending != null) return
        failure = if (failure == null) PoseFailure.RETRYING else PoseFailure.REPEATED
        if (reconnecting) return
        val retry =
            object : Runnable {
                override fun run() {
                    if (pending !== this) return
                    pending = null
                    bind()
                }
            }
        pending = retry
        later(pause, retry)
        pause = minOf(30_000L, 2 * pause)
    }
}

/** Reads the head poses from the process that asks the system for them. */
class HeadPoses(
    private val context: Context,
    private val take: (HeadPose) -> Unit,
    private val note: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val retry = PoseRetry(::bind) { ms, work -> main.postDelayed(work, ms) }
    internal val failure
        get() = retry.failure

    private var link: Connection? = null
    @Volatile private var reader: ParcelFileDescriptor? = null

    private inner class Connection : ServiceConnection {
        fun failed(reason: String) {
            if (link !== this) return
            note(reason)
            unbind()
            retry.ended()
        }

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (link !== this) return
            val (read, write) = ParcelFileDescriptor.createPipe()
            try {
                write.use {
                    Messenger(binder)
                        .send(
                            Message.obtain().apply {
                                data = Bundle().apply { putParcelable(PIPE, write) }
                            }
                        )
                }
            } catch (e: RemoteException) {
                read.close()
                Log.w(TAG, "head poses disconnected", e)
                if (binder.isBinderAlive) failed("head pose pipe refused")
                return
            }
            replaceReader(read)
            Thread({ read(read, binder) }, "head poses").start()
        }

        // The process has died. The system starts it again, and onServiceConnected follows.
        override fun onServiceDisconnected(name: ComponentName) {
            if (link !== this) return
            replaceReader(null)
            retry.ended(reconnecting = true)
        }

        // A dead binding, unlike a dead process, will never reconnect.
        override fun onBindingDied(name: ComponentName) = failed("head pose binding died")

        override fun onNullBinding(name: ComponentName) = failed("head pose binding empty")
    }

    fun start() = retry.start()

    private fun bind() {
        if (link != null) return
        val connection = Connection()
        link = connection
        val bound =
            context.bindService(
                Intent(context, PoseService::class.java),
                connection,
                Context.BIND_AUTO_CREATE,
            )
        if (!bound) connection.failed("head pose binding refused")
    }

    fun stop() {
        retry.stop()
        unbind()
    }

    private fun unbind() {
        val connection = link ?: return
        link = null
        replaceReader(null)
        context.unbindService(connection)
    }

    private fun replaceReader(next: ParcelFileDescriptor?) {
        val previous = reader
        reader = next
        previous?.close()
    }

    private fun read(from: ParcelFileDescriptor, binder: IBinder) {
        val row = ByteArray(ROW)
        val b = ByteBuffer.wrap(row).order(ByteOrder.LITTLE_ENDIAN)
        var local: Move? = null
        var first = true
        try {
            DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(from).buffered(ROW * 16))
                .use { input ->
                    while (reader === from) {
                        input.readFully(row)
                        b.rewind()
                        val t = poseTime(b.getLong())
                        val p = DoubleArray(3) { b.getDouble() }
                        val q = DoubleArray(4) { b.getDouble() }
                        var map: Pause.Comparison? = null
                        var frame: MapSample? = null
                        when (val change = b.getLong()) {
                            -1L -> local = null
                            1L -> {
                                input.readFully(row, 0, 56)
                                b.rewind()
                                val shift = DoubleArray(3) { b.getDouble() }
                                local = Move(matrix(DoubleArray(4) { b.getDouble() }), shift)
                            }
                            2L,
                            -2L,
                            3L,
                            4L -> {
                                input.readFully(row, 0, 64)
                                b.rewind()
                                val shift = b.getDouble()
                                val turn = b.getDouble()
                                frame = b.mapSample()
                                // The first sample has no earlier map to compare with. A later
                                // one comes without a break: the room is still the same.
                                if (change == 4L) {
                                    if (!Pause.Comparison(true, shift, turn).still)
                                        note(
                                            "another map without a break, changed %.1f mm %.2f deg"
                                                .format(shift * 1000, Math.toDegrees(turn))
                                        )
                                } else if (change != 3L) {
                                    map = Pause.Comparison(change == 2L, shift, turn)
                                    note(
                                        "same map %b, stationary relative to world changed %.1f mm %.2f deg"
                                            .format(
                                                change == 2L,
                                                shift * 1000,
                                                Math.toDegrees(turn),
                                            )
                                    )
                                }
                            }
                        }
                        if (reader !== from) return
                        take(HeadPose(t, p, q, local, map, first, frame))
                        if (first) main.post { if (reader === from) retry.received() }
                        first = false
                    }
                }
        } catch (e: IOException) {
            // Android reconnects a dead process. Only replace a live service whose reader ended.
            main.post {
                if (reader === from && binder.isBinderAlive) link?.failed("head poses ended: $e")
            }
        }
    }

    companion object {
        const val PIPE = "pipe"
        const val ROW = 72
    }
}

/** Runs in the process ":pose". */
class PoseService : Service() {
    private var worker: Thread? = null

    override fun onBind(intent: Intent): IBinder =
        Messenger(
                Handler(Looper.getMainLooper()) { m ->
                    @Suppress("DEPRECATION")
                    val out: ParcelFileDescriptor? = m.data.getParcelable(HeadPoses.PIPE)
                    if (out != null) {
                        if (worker == null)
                            worker = Thread({ work(out) }, "poses").apply { start() }
                        else out.close()
                    }
                    true
                }
            )
            .binder

    private fun work(out: ParcelFileDescriptor) =
        ParcelFileDescriptor.AutoCloseOutputStream(out).use { pipe ->
            val code =
                try {
                    System.loadLibrary("headpose")
                    run(out.fd)
                } catch (e: LinkageError) {
                    Log.e(TAG, "no head poses", e)
                    6
                }
            Log.i(TAG, "head poses ended with code $code")
            if (code != 0 && code != 4) { // neither a normal stop nor a closed reader
                val row = ByteBuffer.allocate(HeadPoses.ROW).order(ByteOrder.LITTLE_ENDIAN)
                try {
                    pipe.write(row.putLong(-code.toLong()).array())
                } catch (e: IOException) {
                    Log.w(TAG, "could not report pose service failure", e)
                }
            }
        }

    override fun onUnbind(intent: Intent): Boolean {
        try {
            quit()
            worker?.join(1500)
        } catch (_: LinkageError) {}
        Process.killProcess(
            Process.myPid()
        ) // the system library keeps its threads until the process ends
        return false
    }

    companion object {
        @JvmStatic external fun run(out: Int): Int

        @JvmStatic external fun quit()
    }
}
