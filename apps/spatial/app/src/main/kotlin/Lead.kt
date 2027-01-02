package io.github.haor.overlap

import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.mv
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.vec
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin

/**
 * The way from the middle of the view to a station that is outside it. It goes as a head turns: around
 * the user and up or down. The shortest way to a high station behind the user leads over the ceiling,
 * and nobody turns like that.
 */
internal class Lead {
    /** To which side it goes for a station behind the user, so that a small sway does not change it. */
    private var side = .0

    /** [end]: how far the way goes in the view, rad. The rest of it is outside. */
    class Path(
        private val yaw: Double,
        private val pitch: Double,
        private val x: Double,
        private val y: Double,
        val whole: Double,
        val end: Double,
    ) {
        /** A direction on the way, so far from the middle of the view. */
        fun at(angle: Double): DoubleArray {
            val u = yaw + x * angle / whole
            val v = pitch + y * angle / whole
            return vec(sin(u) * cos(v), sin(v), -cos(u) * cos(v))
        }
    }

    fun path(head: Move, station: DoubleArray): Path? {
        val front = mv(head.r, vec(.0, .0, -1.0))
        val to = sub(station, head.p)
        val flat = hypot(to[0], to[2])
        if (flat < 1e-6 && abs(to[1]) < 1e-6) return null
        val yaw = atan2(front[0], -front[2])
        val pitch = asin(front[1].coerceIn(-1.0, 1.0))
        var x = atan2(to[0], -to[2]) - yaw
        x = atan2(sin(x), cos(x))
        if (abs(x) > BEHIND && side != .0 && sign(x) != side) x += side * 2 * PI else side = sign(x)
        val y = atan2(to[1], flat) - pitch
        // A turn moves the middle of the view less when the user looks up or down.
        val wide = x * cos(pitch).coerceAtLeast(.3)
        val whole = hypot(wide, y)
        if (whole < 1e-6) return null
        val end = min(WIDE / abs(wide / whole).coerceAtLeast(1e-6), HIGH / abs(y / whole).coerceAtLeast(1e-6))
        return Path(yaw, pitch, x, y, whole, min(end, whole))
    }

    companion object {
        /** The end stays where the user sees it well. A station counts as in view 4 degrees farther out. */
        val WIDE = Math.toRadians(24.0)
        val HIGH = Math.toRadians(18.0)
        private val BEHIND = Math.toRadians(150.0)
    }
}
