package io.github.haor.overlap.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Add to the original rig once. x, y and horizontal fit SD are in square pixels, roll in radians.
 * The SD assumes a fixed lens model. Scale is the fractional change in right image size for this
 * measurement only.
 */
class EyeShift(
    val x: Double,
    val y: Double,
    val sd: Double,
    val roll: Double = 0.0,
    val scale: Double = 0.0,
) {
    internal fun disagrees(other: EyeShift?, slack: Double = 1.0) =
        scale != (other?.scale ?: 0.0) ||
            abs(x - (other?.x ?: 0.0)) > 3 * slack ||
            abs(y - (other?.y ?: 0.0)) > 2 * slack

    fun applyTo(rig: Rig): Rig {
        val n = rig.n.copyOf()
        n[9] *= 1 + scale
        n[10] *= 1 + scale
        n[11] += x
        n[12] += y
        n[26] += roll
        return Rig(n, rig.sizeBias, rig.skew, rig.image)
    }
}

/** Compare the observed disparity with the range from the left eye alone. */
internal class Stereo(private val rig: Rig, private val saved: EyeShift?) {
    private class Match(val dx: Double, val dy: Double, val u: Double, val v: Double)

    private val field = ArrayList<Match>()
    private var scale = 0.0

    // An offset depends on picture position if one eye magnifies more. Fit translation,
    // roll and relative scale together. A distance error affects horizontal disparity
    // much more than vertical disparity, so give it less weight.
    private fun magnification(m: Match): Double {
        field += m
        if (field.size > 24) field.removeAt(0)
        if (field.size < 6) return 0.0
        val u = field.sumOf { it.u } / field.size
        val v = field.sumOf { it.v } / field.size
        val dx = field.sumOf { it.dx } / field.size
        val dy = field.sumOf { it.dy } / field.size
        val w = 1.0 / 12
        // Weak priors of about 0.003 rad and 1% at half a pixel of matching noise.
        var rr = 200.0 * 200
        var rs = 0.0
        var ss = 55.0 * 55
        var dr = 0.0
        var ds = 0.0
        for (p in field) {
            val x = p.u - u
            val y = p.v - v
            rr += x * x + w * y * y
            rs += (w - 1) * x * y
            ss += y * y + w * x * x
            dr += w * y * (p.dx - dx) - x * (p.dy - dy)
            ds += y * (p.dy - dy) + w * x * (p.dx - dx)
        }
        // Eliminate roll before testing the evidence for a change in scale.
        val weight = ss - rs * rs / rr
        val zoom = (ds - rs * dr / rr) / weight
        if (abs(zoom) < .005 || abs(zoom) > .025) return 0.0
        val roll = (dr - rs * zoom) / rr
        var along = 0.0
        var across = 0.0
        var vertical = 0.0
        for (p in field) {
            val x = p.u - u
            val y = p.v - v
            // A single distant match must not decide the scale.
            val a = y + rs * x / rr
            val b = x - rs * y / rr
            if (a * a + w * b * b > weight / 2) return 0.0
            val ex = p.dx - dx - zoom * x - roll * y
            val ey = p.dy - dy - zoom * y + roll * x
            along += w * ex * ex
            across += ey * ey
            vertical += y * (p.dy - dy)
        }
        val variance = maxOf(.55 * .55, across / (field.size - 3), along / (field.size - 2))
        // Require evidence in height, even if the horizontal offsets agree.
        return if (vertical * zoom > 1 && zoom * zoom * weight > 9 * variance) zoom else 0.0
    }

    private val samples = ArrayList<Match>()
    /** The horizontal shift in clear looks of the precise network. */
    private val exact = ArrayList<Double>()
    private var lastRead: Int? = null
    var shift: EyeShift? = saved
        private set

    private var last: Int? = null
    private var time = 0.0
    private var looks = 0

    /** How far the precise network must look beside [shift], px. */
    val unsure
        get() = if (exact.size > 1 || shift != null && shift === saved) .75 else 3.0

    /**
     * A clear look of the precise network at one station. Its outlines tell the shift to half a
     * pixel; the finder, which only knows a rough distance, can be wrong by three.
     */
    fun read(id: Int, x: Double) {
        if (id == lastRead) return
        lastRead = id
        exact += x
        if (exact.size > KEEP) exact.removeAt(0)
        val now = shift
        if (exact.size > 1 && now !== saved || now == null)
            shift = EyeShift(middle(), now?.y ?: 0.0, .5, now?.roll ?: 0.0, scale)
    }

    private fun middle() = median(exact.toDoubleArray())

    fun add(s: Sight, position: () -> DoubleArray?) {
        if (
            // The newest looks replace the first ones, but slowly: a wrong object that was seen
            // first must not keep its offset.
            samples.size == KEEP && s.pose.t - time < 1 ||
                last == s.id ||
                s.score < .6 ||
                norm(s.pose.w) > .5 ||
                s.eyes.size < 2
        )
            return
        val sample = match(s, position() ?: return) ?: return
        last = s.id
        val zoom = if (scale == 0.0) magnification(sample) else scale
        samples += sample
        if (samples.size > KEEP) samples.removeAt(0)
        fun centre(value: (Match) -> Double) =
            median(DoubleArray(samples.size) { value(samples[it]) })
        val dx = centre { it.dx - zoom * it.u }
        val dy = centre { it.dy - zoom * it.v }
        val spread = centre { abs(it.dx - zoom * it.u - dx) }
        if (spread > 2.0) return
        if (zoom != scale) {
            // The old readings refer to different parts of the picture. Keep the new
            // scale fixed for this measurement so that later readings share one origin.
            exact.clear()
            scale = zoom
        }
        time = s.pose.t
        looks++
        // A roll moves the right image across its radius. The vertical disparity is
        // more reliable: it hardly depends on the distance to the case.
        var roll = 0.0
        // The short window cannot also distinguish roll from a change in scale.
        if (scale == 0.0 && abs(dy) > 1.5 && samples.size >= 3) {
            val u = centre { it.u }
            val v = centre { it.v }
            var a = 0.0
            var b = 150.0 * 150.0
            for (m in samples) {
                val x = m.u - u
                val y = m.v - v
                a += (m.dx - dx).coerceIn(-2.0, 2.0) * y / 4 - (m.dy - dy) * x
                b += y * y / 4 + x * x
            }
            roll = (a / b).coerceIn(-.005, .005)
        }
        val x =
            if (exact.size > 1) middle() - roll * centre { it.v }
            else centre { it.dx - zoom * it.u - roll * it.v }
        val y = centre { it.dy - zoom * it.v + roll * it.u }
        val found =
            EyeShift(
                x,
                if (scale == 0.0 && abs(y) < 1.5) 0.0 else y,
                max(.75, 1.5 * spread),
                roll,
                scale,
            )
        // A saved value never narrows the search. It comes from a whole measurement, and this
        // estimate can be wrong by 3 pixels. But if no sound answer comes, the saved one is wrong.
        shift =
            if (saved != null && looks < PATIENCE && !found.disagrees(saved, 1.5)) saved else found
    }

    private fun match(s: Sight, at: DoubleArray): Match? {
        val p = s.pose
        val uv =
            List(2) { e ->
                val c = rig.camera(p, e, null, 0, rig.lateAt(p, e, null, 0, at))
                val q = tv(c.r, sub(at, c.o))
                if (q[2] < .3) return null
                DoubleArray(2).also {
                    rig.project(q[0], q[1], q[2], e, it, 0)
                    it[1] /= rig.image.stretch
                }
            }
        val u = uv[0][0].roundToInt()
        val v = uv[0][1].roundToInt()
        val dx = uv[1][0] - uv[0][0]
        val dy = uv[1][1] - uv[0][1]
        val distance = norm(sub(at, p.p))
        val radius = rig.n[0] * .044 / distance
        val left = s.eyes[0]
        val right = s.eyes[1]
        val cols = IntArray(17) { u + ((it - 8) * radius / 8).roundToInt() }
        val rows = IntArray(17) { v + ((it - 8) * radius / (8 * rig.image.stretch)).roundToInt() }
        // Normalised correlation rejects flat patches and ignores different exposure.
        val template = IntArray(cols.size * rows.size)
        var a = 0
        var aa = 0
        for (i in template.indices) {
            val l = left.at(cols[i % cols.size], rows[i / cols.size], 1)
            template[i] = l
            a += l
            aa += l * l
        }
        val n = template.size.toDouble()
        val variance = aa - a * (a / n)
        if (variance <= 0) return null
        var best = .8
        var x = 0
        var y = 0
        for (i in dx.roundToInt() - 18..dx.roundToInt() + 18) for (j in
            dy.roundToInt() - 5..dy.roundToInt() + 5) {
            var index = 0
            var b = 0
            var bb = 0
            var ab = 0
            for (row in rows) for (col in cols) {
                val r = right.at(col + i, row + j, 1)
                b += r
                bb += r * r
                ab += template[index++] * r
            }
            val score = (ab - a * (b / n)) / sqrt((variance + 1) * (bb - b * (b / n) + 1))
            if (score > best) {
                best = score
                x = i
                y = j
            }
        }
        if (best <= .8 || abs(x - dx) > 16) return null
        // The front of the case is closer than the tracking origin.
        return Match(
            x - dx + .04 * rig.n[0] * rig.offset[0] / (distance * distance),
            (y - dy) * rig.image.stretch,
            uv[1][0] - rig.n[11],
            uv[1][1] * rig.image.stretch - rig.n[12],
        )
    }

    private companion object {
        const val KEEP = 9
        /** Looks, about one each second after the first ones. */
        const val PATIENCE = 40
    }
}
