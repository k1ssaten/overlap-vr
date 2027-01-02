package io.github.haor.overlap

import android.content.Context
import android.os.SharedMemory
import android.os.SystemClock
import android.util.Log
import com.pico.spatial.ml.readback.readbackContent
import com.pico.spatial.ml.securemr.BaseHandle
import com.pico.spatial.ml.securemr.GlobalTensor
import com.pico.spatial.ml.securemr.Pipeline
import com.pico.spatial.ml.securemr.SpatialMLInstance
import com.pico.spatial.ml.securemr.SpatialMLSession
import com.pico.spatial.ml.securemr.Tensor
import com.pico.spatial.ml.securemr.Tensor.DataType
import com.pico.spatial.ml.securemr.Tensor.MultiDimensionalInitInfo
import io.github.haor.overlap.core.Exposure
import io.github.haor.overlap.core.NoOutput
import io.github.haor.overlap.core.Openings
import io.github.haor.overlap.core.Wake
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

typealias Backend = Pipeline.ModelInferenceType

/**
 * One SpatialML session. All calls belong to one worker thread. The library frees nothing by
 * itself: its cleaner waits for references that are collected together with their objects. Without
 * [close] each session stays in the service until the app ends.
 */
class Ml internal constructor(
    private val context: Context,
    private val host: VisionHost,
    width: Int,
    height: Int,
    private val cameras: Boolean = true,
    private val active: () -> Boolean,
) : AutoCloseable {
    private val epoch = host.epoch()
    internal val exposure = Exposure(epoch, host.epoch, active, host.cameraReady, host.poseReady)

    fun checkActive() {
        if (!Wake.active(epoch, active, host.epoch)) throw InterruptedException("session ended")
    }

    private val owner = Thread.currentThread().name
    private val session: SpatialMLSession

    init {
        val info =
            SpatialMLSession.InitInfo(
                width,
                height,
                0,
                0,
                0,
                SpatialMLSession.ContainerType.DISABLED,
            )
        val service = connect(context, active)
        if (cameras) {
            while (!openings.begin(bootTime())) {
                checkActive()
                Thread.sleep(50)
            }
        }
        try {
            // Binding and the pause can take seconds. Check again just before opening.
            if (cameras) {
                if (!exposure.allowed()) throw InterruptedException("cannot open cameras")
            } else {
                if (!host.networksMayLoad()) throw InterruptedException("cannot load networks")
                checkActive()
            }
            session = checkNotNull(service.createSession(info)) { "SpatialML gave no session" }
        } catch (e: Throwable) {
            if (cameras) openings.end(bootTime())
            throw e
        }
        Log.i(TAG, "SpatialML $owner opened")
    }

    private val tensors = ArrayList<BaseHandle>()
    private val pipelines = ArrayList<Pipeline>()
    private val graphs = ArrayList<Graph>()

    private fun tensor(info: Tensor.InitInfo): GlobalTensor {
        checkActive()
        return session.newGlobalTensor(info).also { tensors += it }
    }

    /** Ends the session as soon as its work is done. Nothing of it may be used after this. */
    override fun close() {
        try {
            release()
        } finally {
            if (cameras) openings.end(bootTime())
        }
    }

    private fun release() {
        val end = SystemClock.elapsedRealtime() + 2000
        for (g in graphs) try {
            if (g.pending) g.drain(end)
        } catch (_: InterruptedException) {
            break
        } catch (e: Throwable) {
            if (e !is Exception && e !is LinkageError) throw e
            Log.w(TAG, "SpatialML still at work", e)
        }
        var closed = true
        for (h in pipelines + tensors + session) try {
            // Never a second time by the cleaner.
            h.destructor.clear()
            h.destructor.destroy()
        } catch (e: Throwable) {
            if (e !is Exception && e !is LinkageError) throw e
            closed = false
            Log.w(TAG, "SpatialML $owner close failed", e)
        }
        if (closed) Log.i(TAG, "SpatialML $owner closed")
        graphs.clear()
        pipelines.clear()
        tensors.clear()
    }

    fun image(h: Int, w: Int, type: DataType.Image = DataType.Image.R8G8B8_U): GlobalTensor =
        tensor(MultiDimensionalInitInfo(type, intArrayOf(h, w)))

    fun floats(rows: Int, columns: Int): GlobalTensor =
        tensor(MultiDimensionalInitInfo(DataType.FLOAT32, intArrayOf(rows, columns)))

    fun stamp(): GlobalTensor = tensor(Tensor.TimeStampInitInfo())

    fun camera(
        right: GlobalTensor,
        left: GlobalTensor,
        stamp: GlobalTensor,
        lens: GlobalTensor,
    ): Graph {
        check(cameras) { "this session must not take pictures" }
        return Graph(picture = true) { rectifiedVSTAccess(right, left, stamp, lens) }
    }

    /** A pipeline whose last operation copies a number, so that its end can be seen from here. */
    inner class Graph(private val picture: Boolean = false, build: Pipeline.() -> Unit) {
        private val seed = tensor(MultiDimensionalInitInfo(DataType.INT32, intArrayOf(1, 1)))
        private val ack = tensor(MultiDimensionalInitInfo(DataType.INT32, intArrayOf(1, 1)))

        init {
            checkActive()
        }

        private val pipeline =
            session.newPipeline().apply {
                pipelines += this
                checkActive()
                build()
                checkActive()
                copy(seed, ack)
            }
        private var n = 0
        var pending = false
            private set

        init {
            write(ack) { it.putInt(0) }
            graphs += this
        }

        fun submit(): Boolean {
            // A run can end after its time limit. To load everything again takes longer.
            if (pending) await(1000)
            n++
            write(seed) { it.putInt(n) }
            fun send() = pipeline.submit(emptyMap(), null, null)
            if (picture) {
                if (!exposure.submit { send() }) return false
            } else {
                checkActive()
                send()
            }
            pending = true
            return true
        }

        // The owner may have cancelled a picture while the service was still writing it.
        // Only read the completion flag. Never submit or keep a session across sleep.
        fun drain(end: Long) {
            while (host.mayUseCamera() && host.epoch() == epoch) {
                if (complete()) return
                check(SystemClock.elapsedRealtime() < end) { "still pending at close" }
                Thread.sleep(4)
            }
        }

        private fun complete(): Boolean {
            if (ack.readbackContent().use { it.buffer.getInt(0) } != n) return false
            pending = false
            return true
        }

        /** Waits for the newest submission. */
        fun await(limitMs: Long = 3000) {
            val start = SystemClock.elapsedRealtime()
            val end = start + limitMs
            while (true) {
                checkActive()
                if (complete()) return
                val now = SystemClock.elapsedRealtime()
                check(now < end) { "not finished after $limitMs ms" }
                // Each poll maps shared memory. Keep short runs responsive and back off on cold
                // runs.
                Thread.sleep(minOf(end - now, if (now - start < 50) 1L else 8L))
            }
        }

        fun run(limitMs: Long = 3000): Boolean {
            if (!submit()) return false
            await(limitMs)
            return true
        }
    }

    /** Adds a model from the assets to a pipeline. */
    fun Pipeline.model(
        name: String,
        backend: Backend,
        inputs: List<Pair<String, Tensor>>,
        outputs: List<Pair<String, GlobalTensor>>,
    ) {
        checkActive()
        // The service can execute the final copy even when inference fails. Mark
        // each output in this pipeline, after the previous run and before this one.
        val marker = newLocalTensor(MultiDimensionalInitInfo(DataType.FLOAT32, intArrayOf(1, 1)))
        write(marker) { it.putFloat(NoOutput.MARK) }
        for ((_, output) in outputs) copy(marker, output[0..0, 0..0])
        // The models are uncompressed assets. Do not keep a second whole model in the heap.
        context.assets.openFd("ml/$name.tflite").use { file ->
            lend(
                file.length.toInt(),
                { b ->
                    // Read directly into the service buffer. An APK entry has its own offset.
                    FileInputStream(file.fileDescriptor).channel.use { channel ->
                        while (b.position() < b.capacity()) {
                            checkActive()
                            b.limit(minOf(b.capacity(), b.position() + 256 * 1024))
                            val n = channel.read(b, file.startOffset + b.position())
                            check(n > 0) { "short model: $name" }
                        }
                    }
                },
            ) { memory ->
                runModelInference(
                    name,
                    backend,
                    memory,
                    inputs.map { Pipeline.ModelNodeEncoding(it.first, it.second) }.toTypedArray(),
                    outputs.map { Pipeline.ModelNodeEncoding(it.first, it.second) }.toTypedArray(),
                )
            }
        }
    }

    /** Smaller copy of a picture, by plain interpolation. */
    fun Pipeline.shrink(from: Tensor, to: Tensor, h: Int, w: Int, h2: Int, w2: Int) {
        checkActive()
        val sx = w2.toFloat() / w
        val sy = h2.toFloat() / h
        val a = newLocalTensor(MultiDimensionalInitInfo(DataType.FLOAT32, intArrayOf(2, 3)))
        writeFloats(a, floatArrayOf(sx, 0f, .5f * sx - .5f, 0f, sy, .5f * sy - .5f))
        checkActive()
        applyAffine(a, from, to)
    }

    fun Pipeline.localImage(
        h: Int,
        w: Int,
        type: DataType.Image = DataType.Image.R8G8B8_U,
    ): Tensor {
        checkActive()
        return newLocalTensor(MultiDimensionalInitInfo(type, intArrayOf(h, w)))
    }

    companion object {
        /** For the whole app: every session with cameras begins here. */
        internal val openings = Openings()

        private var instance: SpatialMLInstance? = null

        @Synchronized
        private fun connect(context: Context, active: () -> Boolean): SpatialMLInstance {
            if (!active()) throw InterruptedException("display off")
            // Android reconnects the same binding. Keep it even when a wait is cancelled.
            val i =
                instance
                    ?: SpatialMLInstance.create(context.applicationContext).also { instance = it }
            val end = SystemClock.elapsedRealtime() + 9000
            while (!i.ready) {
                if (!active()) throw InterruptedException("display off")
                if (SystemClock.elapsedRealtime() >= end) {
                    // A failed bind has no callback. Let the next request try again.
                    instance = null
                    error("the SpatialML service does not answer")
                }
                Thread.sleep(50)
            }
            return i
        }
    }

    private fun lend(size: Int, fill: (ByteBuffer) -> Unit, use: (SharedMemory) -> Unit) {
        checkActive()
        Shared.lend(size, fill) {
            checkActive()
            use(it)
        }
    }

    fun write(t: Tensor, fill: (ByteBuffer) -> Unit) =
        lend(t.config.dimensions.fold(1, Int::times) * 4, fill) { t.tensorResource = it }

    fun writeFloats(t: Tensor, v: FloatArray) =
        lend(v.size * 4, { it.asFloatBuffer().put(v) }) { t.tensorResource = it }

    fun writeBytes(t: Tensor, v: ByteArray) = lend(v.size, { it.put(v) }) { t.tensorResource = it }

    fun <R> read(t: GlobalTensor, use: (ByteBuffer) -> R): R {
        checkActive()
        return t.readbackContent().use { c ->
            use(c.buffer.duplicate().order(ByteOrder.nativeOrder()).apply { rewind() })
        }
    }

    /** A picture without the bytes that the service may put at the end of each row. */
    fun readRows(t: GlobalTensor, dst: ByteArray, rows: Int) {
        read(t) { b ->
            val row = dst.size / rows
            val step = b.remaining() / rows
            check(b.remaining() % rows == 0 && step in row..row + 256) {
                "${b.remaining()} bytes, not ${dst.size}"
            }
            if (step == row) b.get(dst)
            else
                for (y in 0 until rows) {
                    b.position(y * step)
                    b.get(dst, y * row, row)
                }
        }
    }

    /** Check the marker before decoding any part of the map, including on a warm-up. */
    fun <R> output(t: GlobalTensor, n: Int, use: (FloatBuffer) -> R): R =
        read(t) { b ->
            check(b.remaining() == n * 4) { "${b.remaining()} bytes, not ${n * 4}" }
            NoOutput.check(b.getFloat(0))
            use(b.asFloatBuffer())
        }

    fun readFloats(t: GlobalTensor, n: Int): FloatArray =
        output(t, n) { b -> FloatArray(n).also { b.get(it) } }
}
