package io.github.haor.overlap.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

private const val RAD = PI / 180
internal const val TILT = .7 * RAD

internal const val ARM = .7

/** Add RMS errors because the turn and the shift at the head can be correlated. */
internal fun handSpread(positionVariance: Double, turnVariance: Double) =
    sqrt(positionVariance) + ARM * sqrt(turnVariance)

// A common outline bias can tilt the room about the line between two stations without
// moving either centre. Both time halves can agree. Compare with the level alternative.
internal fun pairTilt(points: List<DoubleArray>, head: DoubleArray, q: DoubleArray): Double {
    if (points.size != 2) return .0
    val line = sub(points[1], points[0])
    if (norm(line) <= .5) return .0
    val axis = unit(line)
    val along = abs(q[1] * axis[0] + q[2] * axis[2])
    // With no evidence favouring one cause, the two plausible hand positions
    // have equal mass. Use their RMS displacement about the published one.
    val lever = norm(cross(axis, sub(head, points[0])))
    return P80 * along * sqrt(.5 * (lever * lever + 2 * HAND_DISTANCE * HAND_DISTANCE / 3))
}

class Solution(
    val q: DoubleArray,
    val d: DoubleArray,
    val cost: Double,
    val cov: DoubleArray?,
    val each: DoubleArray,
    /** Squared Mahalanobis distance of the three disparity modes from zero. */
    internal val driftSignal: Double = .0,
) {
    /**
     * A height difference constrains the tilt across the station line. Rotation around that line is
     * ambiguous. Estimate its effect at arm's length if either body, or gravity, was right about
     * that rotation. Return null when the pictures do not support the slope.
     */
    internal fun tiltAtHand(layout: Layout, head: DoubleArray): Double? {
        val c = cov ?: return null
        if (layout.size != 2) return null
        val line = layout.stations[1].p
        if (norm(line) <= .5) return null
        val world = worldTurn(q)
        val axis = mv(world, unit(line))
        val x = axis[0]
        val z = axis[2]
        val across = z * q[1] - x * q[2]
        val n = q.size
        val variance = z * z * c[n + 1] - 2 * x * z * c[n + 2] + x * x * c[2 * n + 2]
        if (!(across * across > 9 * variance)) return null
        var turn = abs(x * q[1] + z * q[2])
        for (k in 0..1) {
            val i = 6 + 3 * k
            val body = mv(mm(world, layout.stations[k].r), q.copyOfRange(i, i + 3))
            // A moved centre can change the slope. Each body must agree better with the
            // observed slope than with the original level.
            val correction = z * body[0] - x * body[2]
            if (abs(across + correction) <= abs(correction)) return null
            turn = max(turn, abs(dot(body, axis)))
        }
        val lever = norm(cross(axis, sub(head, q.copyOfRange(3, 6)))) + .7
        return lever * turn
    }

    /**
     * Two places leave one turn free. Adjust only that turn, keeping both centres and both observed
     * bodies fixed. With three stations the places themselves can tell the tilt.
     */
    internal fun withGravity(layout: Layout): DoubleArray {
        val c = cov ?: return q
        if (layout.size != 2) return q
        val world = worldTurn(q)
        val line = layout.stations[1].p
        if (norm(line) < .5) return q
        val listed = unit(line)
        val axis = mv(world, listed)
        val x = axis[0]
        val z = axis[2]
        val along = q[1] * x + q[2] * z
        val across = q[1] * z - q[2] * x

        // Undo the loose tilt prior in this one direction to estimate the signal from
        // the pictures. Reweight just once. Starting at zero can trap a leaning room there.
        val n = q.size
        val v = x * x * c[n + 1] + 2 * x * z * c[n + 2] + z * z * c[2 * n + 2]
        val loose = TILT * TILT
        if (v >= loose) return q
        val measured = along / (1 - v / loose)

        // Both outlines can share a bias. Only the independent height difference may
        // weaken the original prior. Start at 0.15 degrees and give the loose fit its
        // original weight back by half a degree of evidence from the pictures.
        val level = .15 * RAD
        val noise = z * z * c[n + 1] - 2 * x * z * c[n + 2] + x * x * c[2 * n + 2]
        val slope = max(0.0, across * across - noise)
        val variance =
            min(loose, level * level + 2 * measured * measured) + min(RAD * RAD, 4 * slope)
        val weight = 1 / variance - 1 / loose
        if (weight == 0.0) return q
        val turn = -along * (v * weight) / (1 + v * weight)
        val r = mm(rot(mul(axis, turn)), world)

        // Split off the new vertical first, then the yaw. Counterturn each body in its own axes.
        val out = q.copyOf()
        val sine = hypot(r[1], r[7])
        val scale = if (sine < 1e-9) 1.0 else atan2(sine, r[4]) / sine
        out[1] = r[7] * scale
        out[2] = -r[1] * scale
        val yaw = mm(rot(-out[1], 0.0, -out[2]), r)
        out[0] = atan2(yaw[2], yaw[8])
        for (k in 0..1) {
            val at = 6 + 3 * k
            val local = tv(layout.stations[k].r, listed)
            turnOf(mm(rot(mul(local, -turn)), rot(q, at))).copyInto(out, at)
        }
        return out
    }

    /** Horizontal variance in m² at a point in the headset room, including translation and turn. */
    fun horizontalVariance(at: DoubleArray) = positionVariance(at, false)

    /**
     * RMS displacement from fit uncertainty alone, in m. Add the RMS turn at arm's length to that
     * at the head to cover any arm direction, including correlated errors.
     */
    internal fun handSpread(head: DoubleArray): Double? {
        val c = cov ?: return null
        val turn = c[0] + c[q.size + 1] + c[2 * q.size + 2]
        return handSpread(positionVariance(head, true), turn).takeIf { it.isFinite() }
    }

    /** Average over hand directions. A turn moves only the part perpendicular to its axis. */
    internal fun accuracy(layout: Layout, head: DoubleArray): Accuracy? {
        val c = cov ?: return null
        val places = layout.stations.indices.map { stationPlace(q, layout, it) }
        val station = places.sumOf { positionVariance(it, true) } / places.size
        val turn = c[0] + c[q.size + 1] + c[2 * q.size + 2]
        val hand = positionVariance(head, true) + (2.0 / 3) * HAND_DISTANCE * HAND_DISTANCE * turn

        // The fit allows for correlated outline samples. Use the observed residuals, but
        // keep at least 30% of the fit SD for the uncertain body turns and depth.
        val scale = (cost / (each.size * DOTS)).coerceIn(.09, 1.0)
        // Residual eye offset and scale affect the whole survey, even with many pictures.
        val range2 = places.sumOf { sub(it, head).let { d -> dot(d, d) } } / places.size
        val shared = .002 * .002 + .001 * .001 * range2
        fun radius(v: Double) = P80 * sqrt(shared + scale * v)
        return Accuracy(radius(station), radius(hand)).takeIf {
            it.stationError.isFinite() && it.handError.isFinite()
        }
    }

    private fun positionVariance(at: DoubleArray, vertical: Boolean): Double {
        val c = cov ?: return Double.POSITIVE_INFINITY
        val local = tv(worldTurn(q), sub(at, q.copyOfRange(3, 6)))
        val h = 1e-5
        val j =
            Array(6) { i ->
                val next = q.copyOf()
                next[i] += h
                val moved = add(next.copyOfRange(3, 6), mv(worldTurn(next), local))
                mul(sub(moved, at), 1 / h)
            }
        var variance = 0.0
        for (i in j.indices) for (k in j.indices) {
            val y = if (vertical) j[i][1] * j[k][1] else .0
            variance += (j[i][0] * j[k][0] + j[i][2] * j[k][2] + y) * c[i * q.size + k]
        }
        return variance
    }
}
