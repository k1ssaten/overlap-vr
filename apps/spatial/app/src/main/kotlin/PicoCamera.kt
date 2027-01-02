package io.github.haor.overlap

import com.pico.spatial.ml.securemr.GlobalTensor
import io.github.haor.overlap.core.CameraClock

/** The camera writes into the same pair of tensors on every submission. */
internal class PicoCamera(private val ml: Ml, forFinder: Boolean) : Vision.Camera, Vision.Picture {
    override val image = Device.image
    private val left = ml.image(image.height, image.width)
    private val right = ml.image(image.height, image.width)
    override val clock = CameraClock()
    private val time = ml.stamp()
    private val lens = ml.floats(3, 3)
    private val camera = ml.camera(right, left, time, lens)
    private val finder = if (forFinder) FinderCopy(ml, left) else null

    override val exposure
        get() = ml.exposure

    override lateinit var stamp: IntArray
        private set

    override fun take(): Vision.Picture? {
        if (!camera.run()) return null
        stamp = ml.read(time) { b -> IntArray(4) { b.getInt(4 * it) } }
        return this
    }

    override fun read(eye: Int, pixels: ByteArray) =
        ml.readRows(if (eye == 0) left else right, pixels, image.height)

    override fun readLens(matrix: FloatArray) {
        ml.read(lens) { it.asFloatBuffer().get(matrix, 0, 9) }
    }

    override fun copyTo(frame: Vision.Frame) {
        val copy = checkNotNull(finder)
        copy.graph.run()
        read(0, frame.left)
        read(1, frame.right)
        ml.readRows(copy.small, frame.small, SIDE)
    }

    override fun close() = ml.close()

    private class FinderCopy(ml: Ml, left: GlobalTensor) {
        val small = ml.image(SIDE, SIDE)
        val graph =
            ml.Graph {
                with(ml) { shrink(left, small, Device.image.height, Device.image.width, SIDE, SIDE) }
            }
    }
}
