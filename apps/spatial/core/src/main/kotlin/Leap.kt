package io.github.haor.overlap.core

import kotlin.math.PI
import kotlin.math.min

private const val DEG = PI / 180

/**
 * Notices when the headset has corrected its own place in the room: the head poses jump, but the
 * head itself goes on smoothly before and after. Real poses come 200 times in a second, and in 19
 * minutes of them no step was more than 1.4 mm or .09 degrees away from a smooth motion.
 */
class Leap {
    private class At(val t: Double, val m: Move, previous: At?) {
        // The same interval supplies the speed after one test and before the next tests.
        val speed = previous?.let { Speed(it, this) }
    }

    /** Speeds between two poses: turn in the axes of the room and shift. */
    private class Speed(a: At, b: At) {
        val t = b.t - a.t
        val w = mul(turnOf(mm(b.m.r, transpose(a.m.r))), 1 / t)
        val v = mul(sub(b.m.p, a.m.p), 1 / t)
    }

    /**
     * by: carries the old world into the new one; null: it cannot be told. from: time of the last
     * pose in the old world.
     */
    class Jump(val by: Move?, val from: Double)

    private val last = ArrayList<At>()
    /** The last pose before the leap, with the speed there. */
    private var start: At? = null
    private var calm = 0

    /** Something else than null some poses after a leap. */
    fun add(t: Double, m: Move): Jump? {
        val dt = if (last.isEmpty()) 0.0 else t - last.last().t
        if (last.isNotEmpty() && dt < .001) return null
        val lost = start
        if (dt > GAP) {
            // Nobody knows how the head has moved meanwhile.
            last.clear()
            start = null
        }
        last += At(t, m, last.lastOrNull())
        if (last.size < 5) return if (lost != null && start == null) Jump(null, lost.t) else null
        if (last.size > 5) last.removeAt(0)
        val (_, a, b, c, d) = last
        val before = b.speed!!
        val after = d.speed!!
        // The longer the way between two poses, the more a quick head can do in it.
        val rare = maxOf(before.t, after.t, c.t - b.t)
        if (jump(b, before, c, after, rare * rare) != null) {
            // When the world glides, the step before can be a part of it already.
            if (start == null) start = a
            calm = 0
        } else calm++
        val from = start ?: return null
        val speed = from.speed!!
        val long = c.t - from.t
        if (long > PATIENCE) {
            start = null
            return Jump(null, from.t)
        }
        // A world that glides to its new place looks calm on the way, but too quick for a head.
        if (
            calm < CALM ||
                norm(sub(after.v, speed.v)) > min(.4 + 8 * long, 1.0) ||
                norm(sub(after.w, speed.w)) > min(1 + 30 * long, 4.0)
        )
            return null
        start = null
        if (long > SHORT) return Jump(null, from.t)
        // One bad pose can return to the original path.
        return jump(from, speed, c, after, rare * rare)?.let { Jump(it, from.t) }
    }

    /** What is left between two poses when the head goes on smoothly: a turn and a shift. */
    private fun jump(b: At, before: Speed, c: At, after: Speed, time2: Double): Move? {
        val h = (c.t - b.t) / 2
        val from = Move(mm(rot(mul(before.w, h)), b.m.r), add(b.m.p, before.v, h))
        val to = Move(mm(rot(mul(after.w, -h)), c.m.r), add(c.m.p, after.v, -h))
        val r = rot(0.0, turnOf(mm(to.r, transpose(from.r)))[1], 0.0)
        val by = Move(r, sub(to.p, mv(r, from.p)))
        val close =
            norm(sub(by.back().at(to.p), to.p)) < LEAST_P + QUICK_P * time2 &&
                norm(turnOf(by.r)) < LEAST_R + QUICK_R * time2
        return if (close) null else by
    }

    private companion object {
        const val GAP = .025
        const val LEAST_P = .004
        const val LEAST_R = .25 * DEG
        /** What a head can add in a quick game, m/s2 and rad/s2. */
        const val QUICK_P = 15.0
        const val QUICK_R = 60.0
        const val CALM = 5
        const val PATIENCE = .3
        /** Over a longer time a head can do too much of its own. */
        const val SHORT = .065
    }
}
