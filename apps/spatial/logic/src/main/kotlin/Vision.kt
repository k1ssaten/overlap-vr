package io.github.haor.overlap

import io.github.haor.overlap.core.CameraClock
import io.github.haor.overlap.core.Exposure
import io.github.haor.overlap.core.Find
import io.github.haor.overlap.core.ImageSize
import io.github.haor.overlap.core.Net
import io.github.haor.overlap.core.Openings
import io.github.haor.overlap.core.Patch
import io.github.haor.overlap.core.WallsFirst
import kotlin.math.max
import kotlin.math.min

/** Read each answer on the calling thread, including the last check before a picture. */
class VisionHost(
    val bootTime: () -> Double,
    val openings: Openings,
    val epoch: () -> Long,
    val cameraReady: () -> Boolean,
    val poseReady: (Boolean) -> Boolean,
    val mayUseCamera: () -> Boolean,
    val networksMayLoad: () -> Boolean,
    val lost: () -> Boolean,
    val visible: () -> Boolean,
    val wallsMayFind: (WallsFirst, Double) -> Boolean,
    val note: (String) -> Unit,
)

/** A camera belongs to its caller. The shared networks stay on their own worker. */
interface Vision {
    val image: ImageSize
    /** Seconds between pictures before the finder has loaded. */
    val initialInterval: Double

    fun openCamera(forFinder: Boolean, active: () -> Boolean): Camera

    interface Camera : AutoCloseable {
        val exposure: Exposure
        val clock: CameraClock

        /** The first submission opens the cameras. The picture expires at the next take or close. */
        fun take(): Picture?
    }

    /** A borrowed stereo pair. A caller can keep the stamp after the next exposure. */
    interface Picture {
        val image: ImageSize
        val stamp: IntArray

        /** Packed RGB for the left (0) or right (1) eye. */
        fun read(eye: Int, pixels: ByteArray)

        /** Read the 3 by 3 lens matrix only when requested. */
        fun readLens(matrix: FloatArray)

        /** Only for a camera opened for the finder. The caller owns the destination. */
        fun copyTo(frame: Frame)
    }

    /** The same buffers circulate between the camera and network threads. */
    fun frame(): Frame

    class Frame(val image: ImageSize, private val side: Int) {
        val left = ByteArray(image.bytes)
        val right = ByteArray(image.bytes)
        val small = ByteArray(side * side * 3)

        fun cut(eye: Int, x: Int, y: Int, w: Int, h: Int) =
            image.cut(if (eye == 0) left else right, x, y, w, h)

        fun inPicture(hit: Detection) =
            Find(
                hit.score,
                FloatArray(2 * POINTS) {
                    hit.points[it] * (if (it % 2 == 0) image.width else image.height) / side
                },
            )
    }

    /** Only the name and interval outlive the network session. */
    class FinderInfo(val name: String, val interval: Double)

    interface Tools {
        val processor: FinderInfo
        val net: Net
        val resting: Boolean

        fun find(frame: Frame, step: (String) -> Unit = {}): List<Detection>
    }

    val held: Boolean

    fun warm()

    fun hold()

    fun used()

    fun withFinder(short: Boolean, work: (Tools) -> Unit)

    /** Run on saved crops without opening the cameras. */
    fun outlines(work: (checkActive: () -> Unit, net: Net) -> Unit)

    /** A short look shares one session between the cameras and the outline network. */
    fun inspection(): Inspection

    interface Inspection {
        val recovering: Boolean

        fun available(): Boolean

        /** The session owns the camera and closes it when the callback ends. */
        fun run(active: () -> Boolean, work: (camera: Camera, net: Net, processor: String) -> Unit)
    }
}

/** The first point is the tracking origin. All coordinates are in pixels of the finder image. */
class Detection(val score: Float, val points: FloatArray) {
    val size
        get() = max(range(0), range(1))

    private fun range(k: Int): Float {
        var a = Float.MAX_VALUE
        var b = -Float.MAX_VALUE
        for (i in 0 until POINTS) {
            val v = points[2 * i + k]
            a = min(a, v)
            b = max(b, v)
        }
        return b - a
    }
}

const val POINTS = 11

// Keep the camera's packed RGB order all the way to the precise network.
fun ImageSize.cut(b: ByteArray, x: Int, y: Int, w: Int, h: Int): Patch {
    val row = 3 * w
    val rgb = ByteArray(row * h)
    for (i in 0 until h) {
        val start = 3 * ((y + i) * width + x)
        b.copyInto(rgb, i * row, start, start + row)
    }
    return Patch(x, y, w, h, rgb)
}
