package io.github.haor.overlap.core

import kotlin.math.abs
import kotlin.math.exp

/** An optional, instantaneous ray in the frame of the guide. Never part of a measurement. */
class Gaze(val ray: DoubleArray, val card: Panel? = null) {
    /** The plane covers both the text and the buttons, in metres. */
    class Panel(val pose: Move, val halfWidth: Double, val halfHeight: Double) {
        internal fun covers(eye: DoubleArray, ray: DoubleArray): Boolean {
            val here = pose.back()
            val o = here.at(eye)
            val d = mv(here.r, ray)
            if (abs(d[2]) < .01) return false
            val t = -o[2] / d[2]
            return t > 0 && abs(o[0] + t * d[0]) <= halfWidth && abs(o[1] + t * d[1]) <= halfHeight
        }
    }
}

/** A glance must end before it can steer the ring. Keep only the current fixation in memory. */
internal class Attention {
    private var anchor: DoubleArray? = null
    private var since = .0
    private var last = Double.NEGATIVE_INFINITY
    private var eyes = false

    fun clear() {
        anchor = null
    }

    fun rest(now: Double, axis: DoubleArray, eye: Boolean): Double {
        val old = anchor
        if (old == null || eye != eyes || now - last > .35 || angle(old, axis) > 3) {
            anchor = axis
            since = now
            eyes = eye
        }
        last = now
        return now - since
    }

    /** Only the direction of a detection can attract the ring. */
    fun bonus(degrees: Double, eyes: Boolean, rest: Double): Double {
        val width = if (eyes) 4.0 else 11.0
        if (degrees > 2 * width) return .0
        val strength = if (eyes) 1.2 else .80
        val settled = ((rest - .12) / .16).coerceIn(.0, 1.0)
        return strength * settled * exp(-.5 * degrees * degrees / (width * width))
    }
}

/** A listing can be stale. Even a poor distance match costs only a small part of a vote. */
internal fun Spotted.support(
    places: List<Spotted>,
    layout: Layout?,
    remembered: List<DoubleArray>,
): Double {
    val base = score
    if (body != null || remembered.any { norm(sub(at, it)) < .25 }) return 1.1 * base
    if (layout == null || layout.size < 2) return base
    val reference = places.firstOrNull { it.body != null } ?: return base
    val range = norm(sub(reference.at, at))
    val stations = layout.stations
    for (i in stations.indices) for (j in 0 until i) {
        val expected = norm(sub(stations[i].p, stations[j].p))
        if (abs(expected - range) < .5 + .2 * expected) return base
    }
    return .85 * base
}
