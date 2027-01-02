package io.github.haor.overlap

import io.github.haor.overlap.core.Reach
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * How the ring of ticks looks at each moment. Nothing here knows the scene, see the dial in the app. Lengths are parts
 * of the radius, places on the ring are turns from the bottom to the right.
 *
 * It takes over from the 24 points of the [Ring]: each stands where the middle one of three ticks will be.
 * The point gets long and thin, and the other two open out from beside it. The light of the points stays, and
 * goes down from the top to the bottom, where the user begins.
 */
class Ticks {
    val long = DoubleArray(COUNT)
    val wide = DoubleArray(COUNT)
    /** The radius of the blue light. */
    val glow = DoubleArray(GLOWS)
    /** m. */
    var size = .0
        private set
    /** How bright the whole ring is, the blue light, and the ticks at rest. */
    var light = .0
        private set
    val blue
        get() = BLUE * light
    var rest = .0
        private set
    /** So far the outer ticks of each three still have to go, turns. */
    var fan = .0
        private set

    private var radius = .0
    /** The ends of the lit way, and the place of the head. */
    private val from = Follow(LATE)
    private val to = Follow(LATE)
    private var head = .0
    private var since = .0
    private var ended = Double.NaN
    private var closing = .0
    private var shown = .0
    /** How large the points are that become ticks. 0: there are none, and the ring comes up by itself. */
    private var dot = .0

    private var asked = false
    private var goal = .0
    private var low = .0
    private var high = .0
    private var place = .0

    /** The ends of the lit way. */
    val lit
        get() = from.at..to.at

    val there
        get() = shown > .05
    val ends
        get() = !ended.isNaN()
    val rests
        get() = shown < .01

    /** While the ring goes, the line to the name grows out of the station, and then the name comes. 0 to 1. */
    val lead
        get() = if (!there) 1.0 else if (ends) smooth(.46, .76, closing) else .0
    val name
        get() = if (!there) 1.0 else if (ends) smooth(.5, 1.0, closing) else .0

    fun begin(t: Double, size: Double, dot: Double) {
        radius = size
        from.set(.0)
        to.set(.0)
        head = .0
        shown = .0
        since = t
        ended = Double.NaN
        closing = .0
        this.dot = dot
    }

    fun aim(size: Double, reach: Reach?, eye: DoubleArray) {
        asked = true
        goal = size
        if (reach == null) return
        low = max(-1.0, reach.covered.start)
        high = min(1.0, reach.covered.endInclusive)
        // At the end of the way the ring is closed, and the light stays there.
        place = reach.at(eye).coerceIn(min(low, high - 1), max(high, low + 1))
    }

    fun end(t: Double) {
        if (!ends) ended = t
    }

    /** False: nothing of it is left. */
    fun step(t: Double, dt: Double, animate: Boolean): Boolean {
        closing = if (!ends) .0 else if (animate) ((t - ended) / CLOSES).coerceIn(.0, 1.0) else 1.0
        val want = if (asked || ends && closing < 1) 1.0 else .0
        asked = false
        if (want == .0 && shown == .0) return false
        if (!animate) dot = .0
        val quick = if (animate) soft(dt, .06) else 1.0
        // The points were bright already. Their light must not go out for a moment.
        if (dot > 0 && want > 0) shown = 1.0
        else shown += (want - shown) * if (want > 0 && animate) quick * .7 else quick
        if (want == .0 && shown < .01 || closing >= 1) {
            shown = .0
            light = .0
            return false
        }
        radius += (goal - radius) * quick
        if (ends) {
            // What was missing by a hair closes too.
            val rest = max(.0, 1.02 - (high - low))
            low -= rest / 2
            high += rest / 2
        }
        // The pictures make the way longer in steps. The light must not show them.
        if (animate) {
            from.to(low, dt)
            to.to(high, dt)
        } else {
            from.set(low)
            to.set(high)
        }
        head += (place - head) * quick
        size = radius * (1 - .36 * smooth(.25, 1.0, closing))
        light = shown * (1 - smooth(.4, 1.0, closing))
        look(t - since, if (animate) t - since else -1.0)
        return true
    }

    /** m: since the ticks have come, s. runs: the same for the light that runs, or less than 0 without one. */
    private fun look(m: Double, runs: Double) {
        val morph = dot > 0 && m < FADES
        val opens = if (morph) smooth(.02, OPENS, m) else 1.0
        val thin = if (morph) smooth(.0, .24, m) else 1.0
        // What the ring tells about the way comes when the points have become ticks.
        val fresh = if (morph) smooth(OPENS, .7, m) else 1.0
        val halo = if (morph) smooth(.0, .2, m) else .0
        fan = (1 - opens) / COUNT
        rest = REST * light * opens
        val from = from.at
        val to = to.at
        val open = 1 - (to - from).coerceIn(.0, 1.0)
        // Before the first step light runs to both sides: either will do.
        val run = if (runs >= 0 && !ends) runs % RUNS / RUNS * (open / 2 + .1) else -1.0
        val moving = (1 - smooth(.0, .3, closing)) * fresh
        val flash = if (closing > 0) exp(-((closing - .18) / .13).let { it * it }) else .0
        fun lit(u: Double): Double {
            var on = .0
            for (k in -1..0) on = max(on, smooth(-.5 / COUNT, .5 / COUNT, min(u + k - from, to - u - k)))
            return on
        }
        fun near(u: Double) = bump((u - head + .5).mod(1.0) - .5, .028) * moving
        fun wave(u: Double) =
            if (run < 0) .0
            else max(bump((u - to).mod(1.0) - run, .045), bump((from - u).mod(1.0) - run, .045)) * moving
        fun kept(u: Double): Double {
            if (!morph) return .0
            // The same number of ticks goes out in each moment: from the top down both sides.
            val begins = .1 + .54 * abs(1 - 2 * u)
            return 1 - smooth(begins, begins + .28, m)
        }
        for (i in 0 until COUNT) {
            val u = (i + .5) / COUNT
            // Where the user has gone already it stays bright, whatever the light of the points does.
            val on = lit(u)
            val close = near(u)
            val hint = wave(u) * (1 - on)
            var l = LONG + .045 * on + .15 * close + .045 * hint + .075 * flash
            var w = WIDE + .013 * close
            if (morph && m < OPENS)
                if (i % 3 == 1) {
                    l = dot + (l - dot) * thin + .63 * dot * sin(PI * min(1.0, m / .26))
                    w = dot + (w - dot) * thin
                } else {
                    l = dot / 2 + (l - dot / 2) * opens
                    w *= opens
                }
            long[i] = l
            wide[i] = w * min(1.0, max(on + 1.3 * close + .75 * hint, kept(u))) * light
        }
        for (i in 0 until GLOWS) {
            val u = (i + .5) / GLOWS
            val on = lit(u)
            glow[i] =
                .34 *
                    sqrt(
                        // The light around a point is wider than that behind a tick. It must not shrink all at once.
                        min(1.0, max(.55 * on, GLOWN * kept(u) * halo) + .8 * near(u) + .35 * wave(u) * (1 - on) + .3 * flash)
                    )
        }
    }

    private fun bump(x: Double, wide: Double) = exp(-(x / wide) * (x / wide))

    companion object {
        const val COUNT = 72
        const val GLOWS = 24
        /** How far the lit way is behind the pictures, half of that, s. */
        private const val LATE = .07
        /** A tick at rest. */
        const val LONG = .106
        const val WIDE = .03
        /** How bright the ticks at rest are, and the blue light. */
        private const val REST = .4
        private const val BLUE = .55
        private const val GLOWN = .6
        /** The points have become ticks, and their light has gone down to the bottom, s. */
        private const val OPENS = .3
        private const val FADES = .92
        /** The ring closes around the station and goes away, s. */
        private const val CLOSES = .6
        private const val RUNS = 1.7
    }
}
