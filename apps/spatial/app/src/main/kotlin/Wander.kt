package io.github.haor.overlap

import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.dot
import io.github.haor.overlap.core.mv
import io.github.haor.overlap.core.norm
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Where an empty ring looks next. It stops, thinks, and goes on, as somebody does who searches a wall:
 * to a side that nobody has seen, beside a thing that could be a station, or somewhere else. It never
 * asks where the eyes of the user are.
 */
internal class Wander {
    /** A thing that could be a station: its direction, and how much speaks for it. */
    class Thing(val to: DoubleArray, val belief: Double)

    /** The card of the user: its place in the Stage and half its size, m. The ring does not go in front of it. */
    class Card(at: Move, private val halfWidth: Double, private val halfHeight: Double) {
        private val here = at.back()

        fun covers(eye: DoubleArray, to: DoubleArray): Boolean {
            val o = here.at(eye)
            val d = mv(here.r, to)
            if (abs(d[2]) < .01) return false
            val t = -o[2] / d[2]
            val more = 1.15 * Manner.RADIUS * PX * t
            return t > 0 && abs(o[0] + t * d[0]) < halfWidth + more && abs(o[1] + t * d[1]) < halfHeight + more
        }
    }

    /** The place where it stands, or to which it goes. A direction in the Stage. */
    val place = doubleArrayOf(.0, .0, -1.0)
    /** How much it already leans to the next place, 0 to 1, and that place. */
    var thinks = .0
        private set
    val next = doubleArrayOf(.0, .0, -1.0)
    /** The head turns fast. Then there is nothing to look at, and the ring only comes along. */
    var turning = false
        private set

    private var card: Card? = null
    private val eye = DoubleArray(3)
    private var hops = 0
    /** Until it leaves this place, s. */
    private var stays = .0
    private var chosen = false
    private var old: DoubleArray? = null
    private var quick = .0
    /** What was no station, and how long it keeps away from it, s. */
    private var wrong: DoubleArray? = null
    private var avoids = .0

    /** It begins here, and goes on after this time, s. */
    fun begin(at: DoubleArray, after: Double = .0) {
        unit(at).copyInto(place)
        stays = after
        chosen = false
        thinks = .0
    }

    fun refuse(at: DoubleArray) {
        wrong = unit(at)
        avoids = AVOIDS
    }

    /** The guide has taken over. The next search begins [at] the place where the ring is then, and goes on at once. */
    fun rest(at: DoubleArray, head: DoubleArray, dt: Double) {
        turns(head, dt)
        avoids -= dt
        begin(at)
    }

    fun step(head: Move, view: DoubleArray, axes: DoubleArray, unseen: Double, things: List<Thing>, card: Card?, dt: Double) {
        avoids -= dt
        turns(head.r, dt)
        head.p.copyInto(eye)
        this.card = card
        if (turning) {
            view.copyInto(place)
            stays = SETTLES
            chosen = false
            thinks -= thinks * soft(dt, .08)
            return
        }
        stays -= dt
        // The user has turned slowly and this place is about to leave the view, or the card has come here.
        if (apart(place, view) > Math.toRadians(REACH + 1.5) || card?.covers(eye, place) == true) stays = .0
        if (!chosen && stays < THINKS) {
            choose(view, axes, unseen, things)
            chosen = true
        }
        if (stays <= 0) {
            next.copyInto(place)
            hops++
            chosen = false
            // Its way there, and then a while to look.
            stays = FLIES + .9 + 1.1 * (hops * .7549).mod(1.0)
        }
        val leans = if (chosen) 1.0 else .0
        thinks += (leans - thinks) * soft(dt, if (chosen) .16 else .22)
    }

    private fun turns(head: DoubleArray, dt: Double) {
        val before = old
        if (before != null && dt > 0) {
            // The angle between two poses, from the trace of the turn between them.
            var trace = .0
            for (k in 0..8) trace += head[k] * before[k]
            val by = acos(((trace - 1) / 2).coerceIn(-1.0, 1.0))
            quick += (by / dt - quick) * soft(dt, .04)
            turning = Math.toDegrees(quick) > if (turning) CALM else FAST
        }
        old = head.copyOf()
    }

    /** Right and up of the middle of the view, degrees. */
    private fun at(view: DoubleArray, axes: DoubleArray, x: Double, y: Double, to: DoubleArray) {
        val far = Math.toRadians(hypot(x, y))
        val side = Math.toDegrees(far).let { if (it < 1e-6) .0 else sin(far) / it }
        for (k in 0..2) to[k] = view[k] * cos(far) + (axes[3 * k] * x + axes[3 * k + 1] * y) * side
        unit(to).copyInto(to)
    }

    /**
     * Far enough from here, in the view, and not around a thing: that would say that it has found something.
     * The way there does not cross the card, or what was no station, unless it stands there already.
     */
    private fun good(view: DoubleArray, things: List<Thing>): Boolean {
        if (apart(next, place) < Math.toRadians(4.5) || apart(next, view) > Math.toRadians(REACH + .5)) return false
        if (things.any { apart(next, it.to) < 1.25 * Manner.RADIUS * PX }) return false
        val sheet = card
        if (sheet != null) {
            if (sheet.covers(eye, next)) return false
            if (!sheet.covers(eye, place) && (1..STEPS).any { sheet.covers(eye, between(it)) }) return false
        }
        val bad = wrong?.takeIf { avoids > 0 } ?: return true
        if (apart(next, bad) < Math.toRadians(KEEPS)) return false
        val clear = min(apart(place, bad), Math.toRadians(5.0)) - 1e-6
        return (1..STEPS).all { apart(between(it), bad) > clear }
    }

    /** A place on the way from here to the next one. */
    private fun between(k: Int) = DoubleArray(3) { place[it] + (next[it] - place[it]) * k / (STEPS + 1) }

    private fun choose(view: DoubleArray, axes: DoubleArray, unseen: Double, things: List<Thing>) {
        // In turn: the wall, a thing, anywhere. What is not there now is left out.
        for (k in 0..1) when ((hops + k) % 3) {
            0 -> {
                if (unseen.isNaN()) continue
                // The light hangs high on the wall. Straight above, both sides are as good.
                val left = Math.toDegrees(unseen).coerceIn(-REACH + 2, REACH - 2)
                val high = (Field.HIGH - Math.toDegrees(asin(view[1].coerceIn(-1.0, 1.0)))).coerceIn(-2.0, 6.0)
                at(view, axes, if (abs(left) < 3) (if (hops % 2 == 0) 8.0 else -8.0) else -left, high, next)
                if (good(view, things)) return
            }
            1 -> {
                val thing = things.filter { avoids <= 0 || wrong?.let { w -> apart(w, it.to) > .06 } != false }.maxByOrNull { it.belief } ?: continue
                beside(thing.to)
                if (good(view, things)) return
            }
        }
        for (k in 0..15) {
            val n = hops + 1 + 5 * k
            at(view, axes, (REACH - 1) * (2 * (n * .618).mod(1.0) - 1), LOW + (HIGH - LOW) * (n * .3247).mod(1.0), next)
            if (good(view, things)) return
        }
        // Everything near is taken. It stays a while longer, unless this place leaves the view.
        (if (apart(place, view) < Math.toRadians(REACH)) place else view).copyInto(next)
    }

    /** It stands beside the thing, on the side from which it comes, so that the thing can be seen. */
    private fun beside(thing: DoubleArray) {
        val along = dot(place, thing)
        val across = DoubleArray(3) { place[it] - along * thing[it] }
        val wide = norm(across)
        if (wide < 1e-6) {
            place.copyInto(next)
            return
        }
        val far = 1.35 * Manner.RADIUS * PX
        for (k in 0..2) next[k] = thing[k] * cos(far) + across[k] / wide * sin(far)
    }

    companion object {
        /** So far from the middle of the view it goes by itself, and so far down and up, degrees. The card is below. */
        const val REACH = 13.0
        private const val LOW = -3.0
        private const val HIGH = 7.0
        /** It leans to the next place for so long before it goes, s. */
        private const val THINKS = .4
        private const val FLIES = .75
        /** After a quick turn of the head it stands still for so long, s. */
        private const val SETTLES = .8
        /** A quick turn, and the end of it, degrees a second. */
        private const val FAST = 45.0
        private const val CALM = 18.0
        /** So long, s, and so far, degrees, it keeps away from what was no station. */
        private const val AVOIDS = 9.0
        private const val KEEPS = 8.0
        private const val STEPS = 5

        fun unit(v: DoubleArray): DoubleArray {
            val long = max(1e-9, sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]))
            return doubleArrayOf(v[0] / long, v[1] / long, v[2] / long)
        }

        fun apart(a: DoubleArray, b: DoubleArray) = acos((dot(a, b) / (norm(a) * norm(b))).coerceIn(-1.0, 1.0))
    }
}
