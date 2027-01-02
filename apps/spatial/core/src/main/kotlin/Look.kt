package io.github.haor.overlap.core

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sqrt

const val CROP = 96
private const val SIZE = 48.0
const val DOTS = 40

/** The two-eye outline network: per eye 96 x 96 x 6 numbers in, 48 x 48 x 2 out. Left eye first. */
interface Net {
    fun run(left: FloatArray, right: FloatArray): Array<FloatArray>

    /** Many at once; a network behind a queue can take them back to back. */
    fun all(x: List<Array<FloatArray>>): List<Array<FloatArray>> = x.map { run(it[0], it[1]) }
}

/**
 * Outline of a station in one picture: hull corners (stretched rows) and which shape points they
 * are.
 */
class Outline(val at: DoubleArray, val ids: IntArray)

fun outline(rig: Rig, c: Camera, eye: Int, r: DoubleArray, p: DoubleArray, shape: Shape): Outline? {
    val n = shape.points.size / 3
    val u = DoubleArray(2 * n)
    val o = tv(c.r, sub(p, c.o))
    val x = DoubleArray(3)
    for (i in 0 until n) {
        for (j in 0..2) x[j] = shape.points[3 * i + j]
        val q = tv(c.r, mv(r, x))
        val z = q[2] + o[2]
        if (z < .3) return null
        rig.project(q[0] + o[0], q[1] + o[1], z, eye, u, 2 * i)
    }
    val h = hull(u)
    return Outline(DoubleArray(2 * h.size) { u[2 * h[it / 2] + it % 2] }, h)
}

/** Square around an outline: x' = a x + b y + tx, y' = c x + d y + ty. */
internal class Square(
    val a: Double,
    val b: Double,
    val c: Double,
    val d: Double,
    val tx: Double,
    val ty: Double,
) {
    val zoom = sqrt(abs(a * d - b * c))

    fun x(u: Double, v: Double) = a * u + b * v + tx

    fun y(u: Double, v: Double) = c * u + d * v + ty

    fun back(x: Double, y: Double, out: DoubleArray) {
        val e = a * d - b * c
        out[0] = (d * (x - tx) - b * (y - ty)) / e
        out[1] = (-c * (x - tx) + a * (y - ty)) / e
    }
}

/** The station's world up points up in the square, and both eyes get the same scale. */
private fun squares(g: List<Outline>, up: List<DoubleArray>): List<Square> {
    class Pre(val r: DoubleArray, val z: Double, val cx: Double, val cy: Double)
    val p =
        g.zip(up) { o, w ->
            val s = hypot(w[0], w[1])
            val ux = w[0] / s
            val uy = w[1] / s
            val r = doubleArrayOf(-uy, ux, -ux, -uy)
            var x0 = 1e9
            var x1 = -1e9
            var y0 = 1e9
            var y1 = -1e9
            for (i in 0 until o.at.size / 2) {
                val x = r[0] * o.at[2 * i] + r[1] * o.at[2 * i + 1]
                val y = r[2] * o.at[2 * i] + r[3] * o.at[2 * i + 1]
                x0 = min(x0, x)
                x1 = max(x1, x)
                y0 = min(y0, y)
                y1 = max(y1, y)
            }
            val mx = (x0 + x1) / 2
            val my = (y0 + y1) / 2
            Pre(r, SIZE / max(x1 - x0, y1 - y0), r[0] * mx + r[2] * my, r[1] * mx + r[3] * my)
        }
    val z = p.minOf { it.z }
    return p.map { q ->
        val a = z * q.r[0]
        val b = z * q.r[1]
        val c = z * q.r[2]
        val d = z * q.r[3]
        Square(a, b, c, d, CROP / 2.0 - a * q.cx - b * q.cy, CROP / 2.0 - c * q.cx - d * q.cy)
    }
}

/**
 * 40 even places along the closed outline: place 2, outward normal 2, edge number, share of the
 * edge.
 */
private fun around(o: Outline, s: Square): DoubleArray {
    val n = o.ids.size
    val q =
        DoubleArray(2 * n) {
            val u = o.at[it / 2 * 2]
            val v = o.at[it / 2 * 2 + 1]
            if (it % 2 == 0) s.x(u, v) else s.y(u, v)
        }
    val l = DoubleArray(n + 1)
    var mx = 0.0
    var my = 0.0
    for (i in 0 until n) {
        val j = (i + 1) % n
        l[i + 1] = l[i] + hypot(q[2 * j] - q[2 * i], q[2 * j + 1] - q[2 * i + 1])
        mx += q[2 * i] / n
        my += q[2 * i + 1] / n
    }
    val out = DoubleArray(6 * DOTS)
    var i = 0
    for (m in 0 until DOTS) {
        val t = (m + .5) / DOTS * l[n]
        while (i < n - 1 && l[i + 1] < t) i++
        val j = (i + 1) % n
        val e = l[i + 1] - l[i]
        val dx = (q[2 * j] - q[2 * i]) / e
        val dy = (q[2 * j + 1] - q[2 * i + 1]) / e
        val k = (t - l[i]) / e
        val x = q[2 * i] + dx * k * e
        val y = q[2 * i + 1] + dy * k * e
        val g = sign((x - mx) * dy - (y - my) * dx).let { if (it == 0.0) 1.0 else it }
        out[6 * m] = x
        out[6 * m + 1] = y
        out[6 * m + 2] = dy * g
        out[6 * m + 3] = -dx * g
        out[6 * m + 4] = i.toDouble()
        out[6 * m + 5] = k
    }
    return out
}

private fun cubic(t: Double, w: DoubleArray) {
    val a = -.75
    w[0] = ((a * (t + 1) - 5 * a) * (t + 1) + 8 * a) * (t + 1) - 4 * a
    w[1] = ((a + 2) * t - (a + 3)) * t * t + 1
    val s = 1 - t
    w[2] = ((a + 2) * s - (a + 3)) * s * s + 1
    w[3] = 1 - w[0] - w[1] - w[2]
}

/**
 * The square of the picture as the network wants it: RGB made even, then the drawn outline. Most of
 * the calculation time is spent here, so it reads the bytes itself.
 */
private fun input(rig: Rig, p: Patch, s: Square, dots: DoubleArray, rgb: DoubleArray): FloatArray {
    val w = DoubleArray(4)
    val sub = if (s.zoom < .8) 3 else 1
    val g = .42
    val k =
        DoubleArray(sub) {
            if (sub == 1) 1.0 else exp(-(it - 1.0) * (it - 1.0) * (.6 * .6) / (2 * g * g))
        }
    val total = k.sum() * k.sum()
    val bytes = p.rgb
    val step = 3 * p.w
    val right = p.w - 1
    val low = p.h - 1
    // back() of the square, written out
    val e = s.a * s.d - s.b * s.c
    for (y in 0 until CROP) for (x in 0 until CROP) {
        var red = 0.0
        var green = 0.0
        var blue = 0.0
        for (b in 0 until sub) for (a in 0 until sub) {
            val px = x + .5 + (if (sub == 1) 0.0 else (a - 1) * .6) - s.tx
            val py = y + .5 + (if (sub == 1) 0.0 else (b - 1) * .6) - s.ty
            val u = (s.d * px - s.b * py) / e - .5
            val v = (-s.c * px + s.a * py) / e / rig.image.stretch - .5
            val u0 = floor(u).toInt()
            val v0 = floor(v).toInt()
            val f = u - u0
            cubic(v - v0, w)
            val i0 = 3 * min(max(u0 - p.x, 0), right)
            val i1 = 3 * min(max(u0 + 1 - p.x, 0), right)
            var r0 = 0.0
            var r1 = 0.0
            var r2 = 0.0
            for (r in 0..3) {
                val row = step * min(max(v0 - 1 + r - p.y, 0), low)
                val m = row + i0
                val n = row + i1
                val h = w[r]
                r0 += h * ((bytes[m].toInt() and 255) * (1 - f) + (bytes[n].toInt() and 255) * f)
                r1 +=
                    h *
                        ((bytes[m + 1].toInt() and 255) * (1 - f) +
                            (bytes[n + 1].toInt() and 255) * f)
                r2 +=
                    h *
                        ((bytes[m + 2].toInt() and 255) * (1 - f) +
                            (bytes[n + 2].toInt() and 255) * f)
            }
            val q = k[a] * k[b] / total
            red += q * min(max(r0, 0.0), 255.0)
            green += q * min(max(r1, 0.0), 255.0)
            blue += q * min(max(r2, 0.0), 255.0)
        }
        val i = 3 * (y * CROP + x)
        rgb[i] = red
        rgb[i + 1] = green
        rgb[i + 2] = blue
    }
    var m = 0.0
    for (x in rgb) m += x
    m /= rgb.size
    var d = 0.0
    for (x in rgb) d += (x - m) * (x - m)
    d = sqrt(d / (rgb.size - 1)) + 4
    val out = FloatArray(CROP * CROP * 6)
    // Consecutive samples on a straight edge have the same normal. For every pixel
    // the smallest offset gives the largest distance. Keep edge order for ties.
    val nx = DoubleArray(DOTS)
    val ny = DoubleArray(DOTS)
    val far = DoubleArray(DOTS)
    var edges = 0
    for (i in dots.indices step 6) {
        val x = dots[i + 2]
        val y = dots[i + 3]
        val offset = dots[i] * x + dots[i + 1] * y
        val last = edges - 1
        if (
            last >= 0 &&
                x.toRawBits() == nx[last].toRawBits() &&
                y.toRawBits() == ny[last].toRawBits()
        ) {
            if (offset < far[last]) far[last] = offset
        } else {
            nx[edges] = x
            ny[edges] = y
            far[edges++] = offset
        }
    }
    for (y in 0 until CROP) for (x in 0 until CROP) {
        val i = y * CROP + x
        for (c in 0..2) out[6 * i + c] = ((rgb[3 * i + c] - m) / d).toFloat()
        val px = x + .5
        val py = y + .5
        var best = -1e9
        var j = 0
        for (n in 0 until edges) {
            val t = px * nx[n] + py * ny[n] - far[n]
            if (t > best) {
                best = t
                j = n
            }
        }
        out[6 * i + 3] = (best / 8).coerceIn(-2.0, 2.0).toFloat()
        out[6 * i + 4] = nx[j].toFloat()
        out[6 * i + 5] = ny[j].toFloat()
    }
    return out
}

private fun pick(map: FloatArray, x: Double, y: Double, c: Int): Double {
    val n = CROP / 2
    val u = x / 2 - .5
    val v = y / 2 - .5
    val a = floor(u).toInt()
    val b = floor(v).toInt()
    var s = 0.0
    for (j in 0..1) for (i in 0..1) {
        val p = a + i
        val q = b + j
        if (p in 0 until n && q in 0 until n)
            s +=
                map[(q * n + p) * 2 + c] *
                    (if (i == 0) a + 1 - u else u - a) *
                    (if (j == 0) b + 1 - v else v - b)
    }
    return s
}

/**
 * Reading time of the part of the picture that shows the point p. The mean time of both eyes stays
 * as the lens numbers say.
 */
fun Rig.lateAt(s: Pose, eye: Int, d: DoubleArray?, at: Int, p: DoubleArray): Double {
    val c = camera(s, eye, d, at)
    val q = tv(c.r, sub(p, c.o))
    if (q[2] < .2) return n[30]
    val u = DoubleArray(2)
    project(q[0], q[1], q[2], eye, u, 0)
    return late(u[0], u[1], eye)
}

/** One station in one picture: pieces of both eyes' pictures. f: number of its pose in a solve. */
class Sight(val id: Int, val pose: Pose, val eyes: List<Patch>, val score: Double) {
    /** The last reading: for which station, shape and answer it was made. */
    var read: Reading? = null
    var readFor = -1
    var readShape = -1
    var readNo = 0
    var readAt = DoubleArray(0)
}

/**
 * What the network says about a station at a guessed place. Null when the guess leaves the stored
 * picture. move: median shift still wanted, px of the picture. blur: how unsure it is about the
 * outline, median, px of its own small picture.
 */
class Reading(val obs: List<Obs>, val move: Double, val blur: Double)

/** A station in one picture, cut out for the network at a guessed place. */
class Ready
internal constructor(
    internal val f: Int,
    internal val k: Int,
    internal val shape: Shape,
    internal val outlines: List<Outline>,
    internal val squares: List<Square>,
    internal val dots: List<DoubleArray>,
    internal val late: DoubleArray,
    val x: Array<FloatArray>,
)

fun prepare(
    rig: Rig,
    layout: Layout,
    shape: Shape,
    s: Sight,
    f: Int,
    k: Int,
    q: DoubleArray,
    d: DoubleArray?,
): Ready? {
    if (s.eyes.size < 2) return null
    val r = stationTurn(q, layout, k)
    val p = stationPlace(q, layout, k)
    val late = DoubleArray(2) { rig.lateAt(s.pose, it, d, 6 * f, p) }
    val cam = List(2) { rig.camera(s.pose, it, d, 6 * f, late[it]) }
    val g = List(2) { outline(rig, cam[it], it, r, p, shape) ?: return null }
    for (e in 0..1) {
        val a = g[e].at
        var x0 = 1e9
        var x1 = -1e9
        var y0 = 1e9
        var y1 = -1e9
        for (i in 0 until a.size / 2) {
            x0 = min(x0, a[2 * i])
            x1 = max(x1, a[2 * i])
            y0 = min(y0, a[2 * i + 1])
            y1 = max(y1, a[2 * i + 1])
        }
        if (
            x0 < 10 ||
                y0 < 10 ||
                x1 > rig.image.width - 10 ||
                y1 > rig.image.rows - 10 ||
                !s.eyes[e].holds(
                    x0 - 4,
                    y0 / rig.image.stretch - 4,
                    x1 + 4,
                    y1 / rig.image.stretch + 4,
                )
        )
            return null
    }
    val sq = squares(g, cam.map { doubleArrayOf(it.r[3], it.r[4]) })
    val dots = List(2) { around(g[it], sq[it]) }
    val rgb = DoubleArray(CROP * CROP * 3)
    val inputs = Array(2) { input(rig, s.eyes[it], sq[it], dots[it], rgb) }
    return Ready(f, k, shape, g, sq, dots, late, inputs)
}

fun finish(a: Ready, map: Array<FloatArray>, trust: Double): Reading {
    val moves = DoubleArray(2 * DOTS)
    val blurs = DoubleArray(2 * DOTS)
    val obs =
        List(2) { e ->
            val g = a.outlines[e]
            val y = DoubleArray(3 * DOTS)
            val t = DoubleArray(2 * DOTS)
            val n = DoubleArray(2 * DOTS)
            val w = DoubleArray(DOTS)
            val b = a.dots[e]
            val z = a.squares[e]
            val o = DoubleArray(2)
            for (m in 0 until DOTS) {
                val x = b[6 * m]
                val v = b[6 * m + 1]
                val out = pick(map[e], x, v, 0) * 4 / z.zoom
                val sd = pick(map[e], x, v, 1).coerceIn(-4.0, 4.0)
                z.back(x, v, o)
                val nx = (b[6 * m + 2] * z.a + b[6 * m + 3] * z.c) / z.zoom
                val ny = (b[6 * m + 2] * z.b + b[6 * m + 3] * z.d) / z.zoom
                val i = b[6 * m + 4].toInt()
                val p = g.ids[i]
                val c = g.ids[(i + 1) % g.ids.size]
                val h = b[6 * m + 5]
                for (j in 0..2) y[3 * m + j] =
                    a.shape.points[3 * p + j] * (1 - h) + a.shape.points[3 * c + j] * h
                t[2 * m] = o[0] + nx * out
                t[2 * m + 1] = o[1] + ny * out
                n[2 * m] = nx
                n[2 * m + 1] = ny
                w[m] = (exp(sd) / z.zoom * 1.4 + .05) * trust * sqrt(DOTS / 12.0)
                moves[e * DOTS + m] = abs(out)
                blurs[e * DOTS + m] = exp(sd)
            }
            Obs(a.f, e, a.k, y, t, n, w, a.late[e])
        }
    return Reading(obs, median(moves), median(blurs))
}
