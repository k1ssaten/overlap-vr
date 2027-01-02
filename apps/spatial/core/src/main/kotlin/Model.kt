package io.github.haor.overlap.core

import kotlin.math.sqrt

/** Dimensions of the PICO rectified stream. */
const val PW = 1624
const val PH = 1232
/**
 * The rectified picture has pixels that are wider than high in angle; all numbers here use rows
 * stretched by this factor, so that pixels are square.
 */
const val STRETCH = 1601.0 / 1232.0

/** Raw pixel dimensions and the vertical scale used for square-pixel geometry. */
data class ImageSize(val width: Int, val height: Int, val stretch: Double) {
    init {
        require(width > 0 && height > 0 && width % 2 == 0 && height % 2 == 0)
        require(stretch > 0 && stretch.isFinite())
    }

    val rows = height * stretch

    /** Of one RGB picture. */
    val bytes
        get() = 3 * width * height

    companion object {
        val PICO = ImageSize(PW, PH, STRETCH)
    }
}

/**
 * Lenses of both eyes and where they sit in the head. n: per eye fx fy cx cy k1 k2 k3 p1 p2; turn 3
 * and place 3 of the left eye in the head; turn 3 and place 3 of the right eye from the left;
 * delay, and the time between the reading of the first and the last column and row (s).
 */
class Rig(
    val n: DoubleArray,
    val sizeBias: Double,
    val skew: Double = .0,
    val image: ImageSize,
) {
    // The original stream uses a design projection even when a previous fit is available.
    // A second stream starts from its supplied lens and mounting values.
    internal fun reference() = if (image == ImageSize.PICO) design(image) else this

    companion object {
        /**
         * Start from the rectified field of view. No camera measurement belongs to the model
         * assets.
         */
        fun design(image: ImageSize) = Rig(SelfCal.nominal(image).copyOf(33), 1.0, image = image)
    }

    private val flip = doubleArrayOf(1.0, 0.0, 0.0, 0.0, -1.0, 0.0, 0.0, 0.0, -1.0)
    val mount = mm(flip, rot(n, 18))
    val place = vec(n[21], n[22], n[23])
    val between = rot(n, 24)
    val offset = vec(n[27], n[28], n[29])

    /**
     * When this place of the picture (stretched rows) was read, against the time of the picture.
     */
    fun late(u: Double, v: Double) =
        n[30] + n[31] * (u / image.width - .5) + n[32] * (v / image.rows - .5)

    /** The camera timestamp refers to the mean exposure of both eyes. */
    fun late(u: Double, v: Double, eye: Int) = late(u, v) + (eye - .5) * skew

    /** Left eye 0, right eye 1: camera axes x right, y down, z forward. */
    fun camera(p: Pose, eye: Int, d: DoubleArray?, at: Int, delay: Double = n[30]): Camera {
        val turn = rot(p.w[0] * delay, p.w[1] * delay, p.w[2] * delay)
        val r = mm(if (d == null) turn else mm(turn, rot(d, at)), p.r)
        var o = add(p.p, p.v, delay)
        if (d != null) {
            o = vec(o[0] + d[at + 3], o[1] + d[at + 4], o[2] + d[at + 5])
        }
        val left = mm(r, mount)
        val c = add(o, mv(r, place))
        return if (eye == 0) Camera(left, c)
        else Camera(mm(left, between), add(c, mv(left, offset)))
    }

    /** Picture place of a point in camera axes. */
    fun project(x: Double, y: Double, z: Double, eye: Int, out: DoubleArray, at: Int) {
        val a = x / z
        val b = y / z
        val r2 = a * a + b * b
        val l = 9 * eye
        val g = 1 + r2 * (n[l + 4] + r2 * (n[l + 5] + r2 * n[l + 6]))
        out[at] = n[l] * (a * g + 2 * n[l + 7] * a * b + n[l + 8] * (r2 + 2 * a * a)) + n[l + 2]
        out[at + 1] =
            n[l + 1] * (b * g + n[l + 7] * (r2 + 2 * b * b) + 2 * n[l + 8] * a * b) + n[l + 3]
    }

    /** Direction in camera axes of a picture place (stretched rows). */
    fun ray(u: Double, v: Double, eye: Int): DoubleArray {
        val l = 9 * eye
        val x = (u - n[l + 2]) / n[l]
        val y = (v - n[l + 3]) / n[l + 1]
        var a = 0.0
        var b = 0.0
        repeat(8) {
            val r2 = a * a + b * b
            val g = 1 + r2 * (n[l + 4] + r2 * (n[l + 5] + r2 * n[l + 6]))
            val dx = 2 * n[l + 7] * a * b + n[l + 8] * (r2 + 2 * a * a)
            val dy = n[l + 7] * (r2 + 2 * b * b) + 2 * n[l + 8] * a * b
            a = (x - dx) / g
            b = (y - dy) / g
        }
        val s = sqrt(a * a + b * b + 1)
        return vec(a / s, b / s, 1 / s)
    }
}

class Camera(val r: DoubleArray, val o: DoubleArray)

/** Head pose at the time of a picture with its speeds (world axes). */
class Pose(
    val t: Double,
    val r: DoubleArray,
    val p: DoubleArray,
    val w: DoubleArray,
    val v: DoubleArray,
)

/** Head poses on one clock (seconds), with straight lines between them. */
class PoseTrack(private val keep: Int = 6000) {
    private val rows = ArrayList<DoubleArray>() // t, x y z, qx qy qz qw
    val last
        get() = synchronized(rows) { rows.lastOrNull()?.get(0) ?: 0.0 }

    val size
        get() = synchronized(rows) { rows.size }

    fun add(t: Double, p: DoubleArray, q: DoubleArray) =
        synchronized(rows) {
            if (rows.isEmpty() || t > rows.last()[0]) {
                rows += doubleArrayOf(t, p[0], p[1], p[2], q[0], q[1], q[2], q[3])
                if (rows.size > keep) rows.subList(0, keep / 4).clear()
            }
        }

    private fun mix(t: Double): DoubleArray? {
        var a = 0
        var b = rows.size
        while (a < b) {
            val m = (a + b) / 2
            if (rows[m][0] < t) a = m + 1 else b = m
        }
        if (a == 0 || a >= rows.size || rows[a][0] - rows[a - 1][0] > .05) return null
        val x = rows[a - 1]
        val y = rows[a]
        val k = (t - x[0]) / (y[0] - x[0])
        val s = if (x[4] * y[4] + x[5] * y[5] + x[6] * y[6] + x[7] * y[7] < 0) -1.0 else 1.0
        return DoubleArray(8) {
            if (it < 4) x[it] * (1 - k) + y[it] * k else x[it] * (1 - k) + s * y[it] * k
        }
    }

    /**
     * Rows only append or expire. A pose from this track stays valid until its first bracket
     * expires.
     */
    internal fun retains(pose: Pose) = synchronized(rows) { rows.first()[0] < pose.t - HALF_SPAN }

    fun at(t: Double): Pose? =
        synchronized(rows) {
            val m = mix(t) ?: return null
            val a = mix(t - HALF_SPAN) ?: return null
            val b = mix(t + HALF_SPAN) ?: return null
            Pose(
                t,
                quatMatrix(m.copyOfRange(4, 8)),
                m.copyOfRange(1, 4),
                mul(turnBetween(a.copyOfRange(4, 8), b.copyOfRange(4, 8)), 1 / (2 * HALF_SPAN)),
                mul(sub(b.copyOfRange(1, 4), a.copyOfRange(1, 4)), 1 / (2 * HALF_SPAN)),
            )
        }

    private companion object {
        const val HALF_SPAN = .012
    }
}

/** One base station as the PC lists it: rotation and place in the PC's world. */
class Listed(val name: String, val r: DoubleArray, val p: DoubleArray)

/** The PC's stations; the first one is the reference. */
class Layout(all: List<Listed>) {
    val stations = all.map { Listed(it.name, it.r, sub(it.p, all[0].p)) }
    val size
        get() = stations.size
}

/** Outer shape by its corner points in station axes (m). */
class Shape(val name: String, val points: DoubleArray) {
    /** 1.0 or 2.0: they differ in size, the shapes of one generation do not. */
    val generation
        get() = name.substringBefore('.')
}

/** A piece of a picture: RGB, with its place in the source picture. */
class Patch(val x: Int, val y: Int, val w: Int, val h: Int, val rgb: ByteArray) {
    fun at(u: Int, v: Int, c: Int): Int =
        rgb[((v - y).coerceIn(0, h - 1) * w + (u - x).coerceIn(0, w - 1)) * 3 + c].toInt() and 255

    fun holds(u0: Double, v0: Double, u1: Double, v1: Double) =
        u0 >= x && v0 >= y && u1 <= x + w && v1 <= y + h
}

/** What the finder saw: score and 11 points (x, y in the source picture). */
class Find(val score: Float, val points: FloatArray)

/**
 * The answer: turn of the PC's world and place of the first station, small turns of each body, how
 * fat each outline looks, the change in disparity and the mean shift between the eyes (px): a
 * hundredth of a degree between the eyes makes everything look farther or nearer.
 */
fun size(l: Layout) = 10 + 4 * l.size

fun worldTurn(q: DoubleArray) = mm(rot(q[1], 0.0, q[2]), rot(0.0, q[0], 0.0))

fun stationTurn(q: DoubleArray, l: Layout, k: Int) =
    mm(mm(worldTurn(q), l.stations[k].r), rot(q, 6 + 3 * k))

fun stationPlace(q: DoubleArray, l: Layout, k: Int) =
    add(vec(q[3], q[4], q[5]), mv(worldTurn(q), l.stations[k].p))
