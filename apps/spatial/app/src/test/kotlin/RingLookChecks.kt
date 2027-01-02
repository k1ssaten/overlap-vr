package io.github.haor.overlap

import io.github.haor.overlap.core.Aim
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Pull
import io.github.haor.overlap.core.Reach
import io.github.haor.overlap.core.add
import io.github.haor.overlap.core.angle
import io.github.haor.overlap.core.facing
import io.github.haor.overlap.core.mm
import io.github.haor.overlap.core.mul
import io.github.haor.overlap.core.mv
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.rot
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.tv
import io.github.haor.overlap.core.vec
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/** Only the logic of the guide makes these. Another module needs the open form of the constructors. */
private fun aim(
    state: Aim.State,
    at: DoubleArray? = null,
    part: Double = .0,
    direction: DoubleArray? = null,
    pulls: List<Pair<DoubleArray, Double>> = emptyList(),
    care: Double = .0,
    reason: Aim.Reason = Aim.Reason.NONE,
): Aim {
    val pull = Pull::class.java.constructors.single { it.parameterCount == 2 }
    return Aim::class.java.constructors
        .single { it.parameterCount == 7 }
        .newInstance(state, at, part, direction, pulls.map { pull.newInstance(it.first, it.second) }, care, reason) as Aim
}

/** What the user would see of one picture: each point beside the middle of the ring, in pixels of the design. */
private class RingSight(val right: DoubleArray, val up: DoubleArray, val size: DoubleArray, val blue: DoubleArray) {
    val far = DoubleArray(right.size) { hypot(right[it], up[it]) }

    /** The mean size of the points that face this way, compared with the others. */
    fun lit(x: Double, y: Double): Double {
        val (front, rest) = far.indices.partition { (right[it] * x + up[it] * y) / far[it] > .7 }
        return front.map { size[it] }.average() / rest.map { size[it] }.average()
    }
}

private class RingShow(var head: Move = Move.NONE, val rate: Double = 90.0, val animate: Boolean = true) {
    val ring = Ring()
    var lock: Ring.Lock? = null
    var over = false
    var done = false
    var unseen = Double.NaN
    var card: Wander.Card? = null

    /** [each] before a picture, [after] when it is drawn. */
    fun run(aim: Aim?, seconds: Double, after: (Double) -> Unit = {}, each: (Double) -> Unit = {}): RingShow {
        val n = (seconds * rate).toInt()
        for (i in 1..n) {
            each(i / rate)
            ring.step(aim, head, Level(head), lock, over, done, unseen, card, 1 / rate, animate)
            after(i / rate)
        }
        return this
    }

    fun seen(line: Double = .0): RingSight {
        val n = Ring.COUNT
        val out = RingSight(DoubleArray(n), DoubleArray(n), DoubleArray(n), DoubleArray(n))
        val far = norm(sub(ring.face.p, head.p))
        ring.show(head.p, line) { i, at, px, lit ->
            // A mark turns its front to the user, so its -x is on the right.
            out.right[i] = -at[0] / (far + at[2]) / PX
            out.up[i] = at[1] / (far + at[2]) / PX
            out.size[i] = px
            out.blue[i] = lit
        }
        return RingSight(out.right, out.up, out.size, out.blue)
    }

    /** The middle of what can be seen: the points, not the place that the ring calculates with. */
    fun middle(): DoubleArray {
        val sum = DoubleArray(3)
        ring.show(head.p, .0) { _, at, _, _ ->
            val v = sub(ring.face.at(at), head.p)
            for (k in 0..2) sum[k] += v[k] / norm(v)
        }
        return mul(sum, 1 / norm(sum))
    }

    fun off(at: DoubleArray) = angle(ring.direction, sub(at, head.p))
}

/** So many degrees to the right and up of the middle where the ring begins, three metres away. */
private fun place(x: Double, y: Double) =
    mul(mv(rot(.0, -Math.toRadians(x), .0), mv(rot(Math.toRadians(7 + y), .0, .0), vec(.0, .0, -1.0))), 3.0)

private fun near(a: Double, b: Double, by: Double, what: String) = check(abs(a - b) <= by) { "$what: $a, not $b" }

private val told = StringBuilder()

private fun tell(text: String, vararg x: Any) {
    told.append(text.format(*x)).append("\n")
}

/** [numbers]: tells what was measured, also when all is well. */
internal fun ringLook(numbers: Boolean = false) {
    try {
        itLives()
        itSearches()
        itDecides()
        itHears()
        itLands()
        itIsBound()
        itDoesNotStep()
        itGlimmers()
        itBecomesTicks()
        itMakesRoomForTheName()
        inTheRoom()
    } catch (e: IllegalStateException) {
        println(told)
        throw e
    }
    if (numbers) println(told)
}

/** An empty ring breathes. One that turns would read as waiting: nothing runs around. */
private fun itLives() {
    val rest = RingShow().run(Aim.FREE, 2.0)
    val turned = DoubleArray(Ring.COUNT)
    val radii = ArrayList<Double>()
    val sizes = ArrayList<Double>()
    var last = rest.ring.direction
    rest.run(Aim.FREE, 60.0, {
        val s = rest.seen()
        val x = s.right.average()
        val y = s.up.average()
        for (i in s.far.indices) {
            val far = hypot(s.right[i] - x, s.up[i] - y)
            check(far < 1.5 * Manner.RADIUS) { "a point leaves the ring: $far" }
            check(s.blue[i] == .0) { "blue without a reason" }
        }
        // Where it stands still. On its way it stretches.
        if (angle(rest.ring.direction, last) < .008) {
            radii += s.right.indices.map { hypot(s.right[it] - x, s.up[it] - y) }.average()
            sizes += s.size.average()
            for (i in s.far.indices) {
                val a = atan2(s.right[i] - x, -(s.up[i] - y)) - 2 * PI * (i + .5) / Ring.COUNT
                turned[i] = maxOf(turned[i], abs(atan2(kotlin.math.sin(a), kotlin.math.cos(a))))
            }
        }
        last = rest.ring.direction
    })
    tell("it breathes: radius %.2f to %.2f, light x%.2f, turned %.2f, %d pictures at rest", radii.min() / Manner.RADIUS, radii.max() / Manner.RADIUS, sizes.max() / sizes.min(), turned.max(), radii.size)
    check(turned.all { it < .12 }) { "the points run around: ${turned.max()}" }
    near(radii.min() / Manner.RADIUS, Manner.SMALL, .03, "the breath, closed")
    // One side reaches out before it goes on. That adds a little.
    check(radii.max() / Manner.RADIUS in Manner.LARGE - .02..Manner.LARGE + .08) { "the breath, open" }
    check(sizes.max() / sizes.min() in 1.2..1.5) { "the light breathes too" }
    // Beside a station it is quiet: no breath, no drift.
    val at = place(5.0, .0)
    val quiet = RingShow().run(Aim.FREE, 1.0).run(aim(Aim.State.CHECKING, at, .9), 2.0)
    val before = quiet.seen()
    quiet.run(aim(Aim.State.CHECKING, at, .9), 5.0, {
        near(quiet.seen().far.average(), before.far.average(), .8, "it breathes beside a station")
        check(angle(quiet.middle(), at) < .3) { "it drifts beside a station" }
    })
}

/** Nobody helps. It stops, thinks, goes on, and stays where the user can see it. */
private fun itSearches() {
    class Way(val stops: List<DoubleArray>, val far: Double, val moving: Double)
    fun search(seconds: Double, unseen: Double = Double.NaN, pulls: List<Pair<DoubleArray, Double>> = emptyList()): Way {
        val show = RingShow()
        show.unseen = unseen
        val now = aim(Aim.State.FREE, pulls = pulls)
        show.run(now, 1.0)
        val stops = ArrayList<DoubleArray>()
        var last = show.ring.direction
        var still = .0
        var far = .0
        var moving = 0
        var all = 0
        show.run(now, seconds, {
            val here = show.ring.direction
            val speed = angle(here, last) * 90
            still = if (speed < 1.2) still + 1 / 90.0 else .0
            if (speed > 3) moving++
            all++
            if (still > .25 && (stops.isEmpty() || angle(stops.last(), here) > 2.5)) stops += here
            far = maxOf(far, angle(here, place(.0, .0)))
            check(speed < 75) { "it leaps: $speed degrees a second" }
            last = here
        })
        return Way(stops, far, moving / all.toDouble())
    }
    fun side(d: DoubleArray) = Math.toDegrees(atan2(d[0], -d[2]))
    val alone = search(60.0)
    tell("it searches: %d stops in a minute, at most %.1f degrees away, moving %.0f %% of the time", alone.stops.size, alone.far, 100 * alone.moving)
    // It is not nervous.
    check(alone.stops.size in 18..30 && alone.far in 8.0..15.5 && alone.moving in .2..(.42))
    check(alone.stops.any { side(it) < -5 } && alone.stops.any { side(it) > 5 }) { "it looks to both sides" }
    // It prefers what nobody has seen, and does not only go there.
    val left = search(60.0, 1.2).stops
    tell("light on the left: %d of %d stops are on the left", left.count { side(it) < -2 }, left.size)
    check(left.count { side(it) < -2 } > .55 * left.size && left.any { side(it) > 0 })
    // A thing that is not good enough: it looks at it from beside, not around it.
    val lamp = place(9.0, 3.0)
    val beside = search(60.0, pulls = listOf(lamp to .35)).stops
    val visits = beside.count { angle(it, lamp) in 4.2..7.5 }
    tell("a weak thing: %d of %d stops are beside it", visits, beside.size)
    check(visits >= .2 * beside.size && beside.count { angle(it, lamp) < 3.5 } <= 2) { "it stands around it" }
    // The large card stands below a station that is done. The ring never stands in front of it.
    val pose = facing(mul(place(-3.0, -5.0), 1.25 / 3), Move.NONE.p)
    val reads = RingShow().run(Aim.FREE, 1.0)
    reads.card = Wander.Card(pose, 174 * PX * 1.25, 150 * PX * 1.25)
    var over = 0
    reads.run(Aim.FREE, 60.0, {
        val v = tv(pose.r, sub(mul(reads.ring.direction, 1.25), pose.p))
        if (it > 1.5 && abs(v[0]) < 1.25 * PX * (174 + Manner.RADIUS) && abs(v[1]) < 1.25 * PX * (150 + Manner.RADIUS)) over++
    })
    tell("in front of the card: %.1f %% of the time", over / 54.0)
    check(over / 5400.0 < .06) { "it is in the way of the card" }
    // Before it goes, one side reaches to the next place.
    val show = RingShow().run(Aim.FREE, 1.0)
    var leans = 0
    var right = 0
    val recent = ArrayDeque<Pair<DoubleArray, DoubleArray>>()
    show.run(Aim.FREE, 60.0, {
        val s = show.seen()
        val k = s.far.indices.maxBy { s.far[it] * s.size[it] }
        recent += show.ring.direction to vec(s.right[k], s.up[k], .0)
        if (recent.size > 40) {
            val (from, reach) = recent.removeFirst()
            val to = sub(show.ring.direction, from)
            val wasStill = angle(recent[2].first, from) < .01
            if (wasStill && Math.toDegrees(norm(to)) > 3 && hypot(reach[0], reach[1]) > 1.13 * Manner.RADIUS) {
                leans++
                if (to[0] * reach[0] + to[1] * reach[1] > 0) right++
            }
        }
    })
    tell("it leans before it goes: %d of %d times to where it goes then", right, leans)
    check(leans > 12 && right > .9 * leans)
}

private fun arrive(show: RingShow, aim: Aim, at: DoubleArray, seconds: Double = 2.5): Double {
    var there = .0
    show.run(aim, seconds, { if (angle(show.middle(), at) > 1.2) there = it })
    return there
}

private fun itDecides() {
    // From a place where it stands, near or far: about the same time. A clear winner is taken quickly.
    fun time(x: Double, y: Double, belief: Double, rival: Double?, reason: Aim.Reason = Aim.Reason.FINDER, rate: Double = 90.0): Double {
        val show = RingShow(rate = rate).run(aim(Aim.State.READ), 2.0)
        val at = place(x, y)
        val pulls = listOf(at to belief) + listOfNotNull(rival?.let { place(-x, y) to it })
        val first = aim(Aim.State.HOLDING, at, belief, pulls = pulls, reason = reason)
        show.run(first, .1)
        return .1 + arrive(show, aim(Aim.State.HOLDING, at, belief, pulls = pulls), at)
    }
    val sure = listOf(time(6.0, 2.0, .8, null), time(11.0, .0, .8, .3), time(-16.0, 3.0, .8, null), time(11.0, .0, .8, null, rate = 30.0))
    val doubts = listOf(time(6.0, 2.0, .6, .57), time(11.0, .0, .6, .57), time(-16.0, 3.0, .6, .57))
    val hears = listOf(time(6.0, 2.0, .6, .57, Aim.Reason.EYES), time(11.0, .0, .6, .57, Aim.Reason.EYES), time(-16.0, 3.0, .6, .57, Aim.Reason.EYES))
    tell("sure %s, doubts %s, the user looks %s", *listOf(sure, doubts, hears).map { l -> l.joinToString(" ") { "%.2f".format(it) } }.toTypedArray())
    check(sure.all { it in .4..(.8) } && doubts.all { it in .55..(1.05) } && hears.all { it in .25..(.6) }) { "how long it takes" }
    for (k in 0..2) check(hears[k] < sure[k] - .05 && sure[k] < doubts[k] - .05) { "the order" }

    // The votes can be seen. The ring waits at the edge of the view for a thing outside, and one side tells how sure it is.
    fun toward(belief: Double, care: Double = .0): Double {
        val out = place(48.0, -7.0)
        val show = RingShow().run(aim(Aim.State.HOLDING, out, belief, pulls = listOf(out to belief), care = care), 3.0)
        val gap = angle(show.ring.direction, place(.0, .0))
        check(gap in 29.0..33.0) { "it leaves the view: $gap" }
        return show.seen().lit(1.0, .0)
    }
    val lit = listOf(.2, .4, .6, .8).map { toward(it) }
    tell("light towards the thing at .2 .4 .6 .8: %s; after a mistake at .5: %.2f, not %.2f", lit.joinToString(" ") { "%.2f".format(it) }, toward(.5, 1.0), toward(.5))
    check(lit.zipWithNext().all { (a, b) -> b > a } && lit.last() > 1.2 && toward(.5, 1.0) < toward(.5))
    // Two that are nearly as good, one on each side: both sides reach out, no point leaves the ring.
    val left = place(-14.0, .0)
    val right = place(14.0, .0)
    val split = RingShow()
    var seen = 0
    var wide = .0
    split.run(aim(Aim.State.FREE, pulls = listOf(left to .55, right to .53)), 40.0, {
        val s = split.seen()
        val x = s.right.average()
        val y = s.up.average()
        for (i in s.far.indices) check(hypot(s.right[i] - x, s.up[i] - y) < 1.55 * Manner.RADIUS) { "a point leaves the ring" }
        if (angle(split.ring.direction, place(.0, .0)) < 4) {
            seen++
            wide += (s.right.max() - s.right.min()) / (s.up.max() - s.up.min())
        }
    })
    tell("between two things it is %.2f times as wide as high, in %d pictures", wide / seen, seen)
    check(seen > 60 && wide / seen > 1.15)
}

/** The user looks at another thing while the ring is on its way. It has to be seen that it has heard. */
private fun itHears() {
    val lamp = place(12.0, -1.0)
    val station = place(-11.0, 4.0)
    for (rate in listOf(90.0, 30.0)) for (when0 in listOf(.15, .3, .45)) {
        val show = RingShow(rate = rate).run(aim(Aim.State.READ), 2.0)
        val pulls = listOf(lamp to .62, station to .55)
        show.run(aim(Aim.State.HOLDING, lamp, .62, pulls = pulls, reason = Aim.Reason.FINDER), when0)
        val turned = listOf(station to .9, lamp to .6)
        var last = show.middle()
        var speed: DoubleArray? = null
        var jolt = .0
        var fast = .0
        var bright = .0
        var there = .0
        val change = aim(Aim.State.HOLDING, station, .9, pulls = turned, reason = Aim.Reason.EYES)
        show.run(change, 1.6, {
            val here = show.middle()
            val now = mul(sub(here, last), Math.toDegrees(1.0) * rate)
            speed?.let { jolt = maxOf(jolt, norm(sub(now, it))) }
            speed = now
            last = here
            fast = maxOf(fast, norm(now))
            bright = maxOf(bright, show.seen().size.average())
            if (angle(here, station) > 1.2) there = it
        })
        tell("it changes its mind after %.2f s, %.0f pictures: there after %.2f s, %.0f degrees a second at most, from one picture to the next %.0f", when0, rate, there, fast, jolt)
        check(there <= .65) { "it does not hear at once" }
        // No picture takes away or adds more than a part of its speed.
        val most = if (rate > 60) .22 else .55
        check(jolt <= most * fast) { "a jolt" }
    }
}

/**
 * The guide looks closely .2 s after it has chosen, long before the ring is there. Until then it is on its
 * way: wide, without blue, and as sure as the scores are. The first network sees up to 28 degrees to the side.
 */
private fun itLands() {
    fun fly(show: RingShow, at: DoubleArray, belief: Double, rival: Double, reason: Aim.Reason, what: String): Double {
        val pulls = listOf(at to belief, place(.0, 14.0) to rival)
        var there = Double.NaN
        var closed = Double.NaN
        var last = show.middle()
        var leap = .0
        fun look(t: Double) {
            val here = show.middle()
            leap = maxOf(leap, angle(here, last))
            last = here
            val off = angle(here, at)
            val s = show.seen()
            if (off > 4) check(s.blue.max() < .12) { "$what: it is blue $off degrees before the thing" }
            if (there.isNaN() && off < 1.5) there = t
            if (closed.isNaN() && s.blue.min() > .8 * Manner.BLUE) closed = t
        }
        show.run(aim(Aim.State.HOLDING, at, belief, pulls = pulls, reason = reason), .1, ::look)
        show.run(aim(Aim.State.HOLDING, at, belief, pulls = pulls), .1, { look(.1 + it) })
        show.run(aim(Aim.State.CHECKING, at, belief, pulls = pulls), 1.8, { look(.2 + it) })
        tell("%s: there after %.2f s, closed and blue after %.2f s, at most %.1f degrees from one picture to the next", what, there, closed, leap)
        check(show.off(at) < .5) { "$what: it waits ${show.off(at)} degrees beside the thing" }
        check(there < 1.05 && closed - there < .45) { "$what: too late" }
        check(leap < 2.4) { "$what: a leap" }
        return there
    }
    fun fresh() = RingShow().run(aim(Aim.State.READ), 2.0)
    val sure = fly(fresh(), place(-20.0, .0), .9, .2, Aim.Reason.FINDER, "20 degrees to the side")
    val doubts = fly(fresh(), place(-20.0, .0), .7, .68, Aim.Reason.FINDER, "the same with a rival")
    val hears = fly(fresh(), place(27.0, .0), .7, .68, Aim.Reason.EYES, "27 degrees, and the user looks")
    check(hears < sure && sure < doubts - .05)
    // A station at the side is done, and the next thing is known: it goes there from the station.
    val station = place(-20.0, .0)
    val show = RingShow().run(Aim.FREE, 1.0).run(aim(Aim.State.CHECKING, station, .9), 2.0)
    show.lock = Ring.Lock(facing(station, Move.NONE.p), 70 * PX, 1.0)
    show.over = true
    show.run(Aim.accepted(station), 1.0)
    check(!show.ring.drawn)
    show.done = true
    show.run(Aim.accepted(station), .3)
    show.done = false
    show.over = false
    show.lock = null
    val next = place(8.0, .0)
    show.run(aim(Aim.State.HOLDING, next, .7, reason = Aim.Reason.FINDER), .03)
    check(angle(show.middle(), station) < 4) { "it does not come from the station, but ${angle(show.middle(), station)} degrees beside it" }
    fly(show, next, .74, .66, Aim.Reason.NONE, "from a finished station to the next thing")
    // The same without a next thing: into the room, and not in one leap.
    val free = RingShow().run(Aim.FREE, 1.0).run(aim(Aim.State.CHECKING, station, .9), 2.0)
    var last = free.middle()
    var leap = .0
    free.run(aim(Aim.State.FREE, reason = Aim.Reason.LOST), 1.5, {
        leap = maxOf(leap, angle(free.middle(), last))
        last = free.middle()
    })
    tell("away from a thing at the side: at most %.1f degrees from one picture to the next", leap)
    check(leap < 1.5 && angle(free.middle(), station) > 5)
}

private fun itIsBound() {
    val free = Aim.FREE
    val at0 = place(-9.0, .0)
    // Blue only while it looks closely.
    val looks = RingShow().run(free, 1.0).run(aim(Aim.State.CHECKING, at0, .9), 1.5)
    check(looks.seen().blue.all { it > .9 * Manner.BLUE } && looks.seen().far.max() < 80) { "it looks closely" }
    // A step aside does not shake it off.
    looks.run(aim(Aim.State.CHECKING, at0, .9), 3.0, { check(looks.off(at0) < .5) { "the ring lags behind the station by ${looks.off(at0)}" } }) {
        looks.head = Move(Move.NONE.r, vec(.18 * kotlin.math.sin(1.6 * it), .0, .0))
    }
    // No station: it shakes a little, goes away by itself, and keeps away.
    for (lamp in listOf(place(9.0, .0), place(.0, .0), place(-14.0, 4.0))) {
        val no = RingShow().run(free, 1.0).run(aim(Aim.State.CHECKING, lamp, .9), 2.0)
        no.run(aim(Aim.State.LET_GO, lamp, reason = Aim.Reason.REFUSED), .1)
        var shakes = .0
        no.run(free, .4, { shakes = maxOf(shakes, angle(no.middle(), lamp)) })
        var left = Double.NaN
        no.run(free, 1.6, { if (left.isNaN() && angle(no.middle(), lamp) > 6) left = it + .5 })
        var back = 90.0
        no.run(free, 5.0, { back = minOf(back, angle(no.middle(), lamp)) })
        tell("no station: shakes %.2f degrees, is 6 degrees away after %.2f s, comes back to %.1f", shakes, left, back)
        check(shakes in .1..(.6) && left < 1.5 && back > 4) { "it has to leave" }
    }
    // The ring closes to where the ticks are, and gives its place to them.
    val at = place(-4.0, 2.0)
    val dial = 70 * PX
    val eye = Move.NONE.p
    fun locked(show: RingShow): Ring.Lock {
        val f = facing(at, eye)
        return Ring.Lock(Move(mm(f.r, Level(show.head).facing(f)), at), dial, 1.0)
    }
    val bound = RingShow().run(free, 1.0).run(aim(Aim.State.CHECKING, at, .9), 1.5)
    bound.lock = locked(bound)
    bound.run(Aim.accepted(at), .6)
    bound.seen(1.0).let { s ->
        for (i in s.far.indices) {
            near(s.far[i], 70 * (1 + Ticks.LONG / 2), .6, "a point is not where its tick will be")
            near(atan2(s.right[i], -s.up[i]).mod(2 * PI), 2 * PI * (i + .5) / Ring.COUNT, .01, "turn of a point")
        }
        check(s.blue.all { it >= Manner.DRAWN - .01 })
    }
    bound.over = true
    check(!bound.run(Aim.accepted(at), .4).ring.drawn) { "the ticks have taken over" }
    // A station that is done: the ring leaves it at once and searches on.
    bound.done = true
    bound.run(Aim.accepted(at), .5)
    bound.done = false
    bound.over = false
    bound.lock = null
    bound.run(aim(Aim.State.FREE, reason = Aim.Reason.DONE), .1)
    check(bound.ring.drawn && angle(bound.ring.direction, at) < 5) { "it comes out of the station" }
    var away = Double.NaN
    bound.run(free, 1.5, { if (away.isNaN() && angle(bound.middle(), at) > 6) away = it + .1 })
    tell("done: 6 degrees away after %.2f s", away)
    check(away < 1.0) { "it stays at a station that is done" }
    // The user has turned away before: then it comes into the view, not where the station was.
    bound.run(aim(Aim.State.CHECKING, at, .9), 1.0)
    bound.run(null, 1.0)
    bound.head = Move(rot(.0, -.9, .0), eye)
    bound.run(free, .2)
    check(bound.ring.drawn && angle(bound.ring.direction, Aim.axis(bound.head)) < 8) { "the new ring comes where the last station was" }

    // A station is taken away: its light comes back into the ring.
    val taken = RingShow().run(null, .5)
    val face = facing(at, eye)
    taken.ring.scatter(eye) { u -> face.at(vec(.05 * kotlin.math.cos(2 * PI * u), .05 * kotlin.math.sin(2 * PI * u), .0)) }
    taken.run(free, .05)
    near(taken.off(place(.0, .0)), .0, 1.5, "the ring is wanted in the view")
    check(taken.seen().let { s -> s.right.average() < -40 && s.far.max() < 130 }) {
        "the points begin at the outline: ${taken.seen().right.average()}, ${taken.seen().far.max()}"
    }
    taken.run(free, 1.6)
    for (r in taken.seen().far) near(r, Manner.RADIUS, 26.0, "a point has not come back")

    // The system tells the Stage anew again and again. The user must not see that. A recentering is another thing.
    val again = RingShow().run(free, 1.0)
    repeat(30) { again.ring.moved(Move(rot(.0, .002, .0), vec(.002, .0, .001))) }
    check(again.ring.seen > .9) { "the ring begins anew with each Stage" }
    again.ring.moved(Move(rot(.0, 1.2, .0), eye))
    check(again.ring.seen == .0)
    // Without the animations of the system everything is in its place at once, and nothing moves.
    val still = RingShow(animate = false).run(free, .02)
    for (r in still.seen().far) near(r, Manner.RADIUS, .01, "in its place at once")
    val right = place(9.0, .0)
    near(still.run(aim(Aim.State.HOLDING, right, .5, pulls = listOf(right to .5)), .02).off(right), .0, .01, "there at once")
    check(!still.run(null, .02).ring.drawn)
    val calm = RingShow(animate = false).run(free, .02).seen()
    val later = RingShow(animate = false).run(free, 2.0).seen()
    check(calm.right.contentEquals(later.right) && calm.size.contentEquals(later.size)) { "it moves although the animations are off" }
}

/**
 * Each picture puts the thing a little elsewhere, about ten times a second. The ring must not show that, nor
 * jump when the outline tells a better middle and another size.
 */
private fun itDoesNotStep() {
    val random = java.util.Random(4)
    val at = place(5.0, 1.0)
    val show = RingShow().run(Aim.FREE, 1.0).run(aim(Aim.State.CHECKING, at, .9), 2.0)
    fun measured() = DoubleArray(3) { at[it] + .03 * (random.nextDouble() - .5) }
    var now = aim(Aim.State.CHECKING, measured(), .9)
    var last = show.middle()
    var before: DoubleArray? = null
    var jolt = .0
    var size = show.seen().far.average()
    var closes: Double? = null
    var pinch = .0
    fun look(@Suppress("UNUSED_PARAMETER") t: Double) {
        val here = show.middle()
        val speed = mul(sub(here, last), Math.toDegrees(1.0) * 90)
        before?.let { jolt = maxOf(jolt, norm(sub(speed, it))) }
        before = speed
        last = here
        val far = show.seen().far.average()
        val way = (far - size) * 90
        closes?.let { pinch = maxOf(pinch, abs(way - it)) }
        closes = way
        size = far
    }
    repeat(30) {
        show.run(now, .1, ::look)
        now = aim(Aim.State.CHECKING, measured(), .9)
    }
    val rests = jolt
    tell("pictures that differ by .3 degrees: the speed of the ring changes by %.2f degrees a second at most", rests)
    check(rests < 1.6) { "the ring jumps with the pictures: $rests" }
    // The outline: its middle is half a degree beside the box, and the ring gets smaller.
    val better = add(at, vec(.026, .0, .0))
    val f = facing(better, Move.NONE.p)
    show.lock = Ring.Lock(Move(mm(f.r, Level(show.head).facing(f)), better), 40 * PX, .0)
    jolt = .0
    pinch = .0
    show.run(Aim.accepted(at), 1.0, ::look)
    tell("the outline: the speed changes by %.2f degrees and %.0f pixels a second at most", jolt, pinch)
    check(jolt < 1.6 && pinch < 90) { "the ring jumps to the outline: $jolt, $pinch" }
    check(show.off(better) < .1) { "it is beside the outline" }

    // The way that the head has gone lights up as evenly as the head goes, not picture by picture. The first visit
    // asks for a way twice as long.
    for (need in listOf(.3, .6)) {
        val ticks = Ticks()
        ticks.begin(.0, .1, .0)
        val left = vec(-1.0, .0, .0)
        val steps = ArrayList<Double>()
        var before = .0
        for (i in 1..210) {
            val t = i / 90.0
            // A picture has the place where the head was then.
            val way = PACE * (kotlin.math.floor(t * 10) / 10)
            ticks.aim(.1, Reach(left, .0, .0, way, need), vec(-PACE * t, .0, .0))
            check(ticks.step(t, 1 / 90.0, true))
            val now = ticks.lit.endInclusive
            if (t > .7) steps += now - before
            before = now
        }
        val even = PACE / need / 90
        tell("a way of %.0f cm lights up at %.2f to %.2f of the pace of the head", 100 * need, steps.min() / even, steps.max() / even)
        check(steps.min() > .8 * even && steps.max() < 1.2 * even) { "the way lights up in steps" }
    }
}

/** A head that goes sideways, m/s. */
private const val PACE = .12

/** While the networks look closely a soft light goes to and fro. It never runs around the ring. */
private fun itGlimmers() {
    for (rate in listOf(90.0, 30.0)) {
        val at = place(4.0, .0)
        val show = RingShow(rate = rate).run(Aim.FREE, 1.0).run(aim(Aim.State.CHECKING, at, .9), .6)
        while (show.seen().blue.min() < .9 * Manner.BLUE) show.run(aim(Aim.State.CHECKING, at, .9), 1.5 / rate)
        val places = ArrayList<Double>()
        var least = 9.0
        var most = .0
        show.run(aim(Aim.State.CHECKING, at, .9), 3.2, {
            val s = show.seen()
            val low = s.size.min()
            check(s.size.max() > 1.12 * low) { "nothing moves while the networks look" }
            val lit = s.size.map { it - low }
            places += s.right.indices.sumOf { s.right[it] * lit[it] } / lit.sum() / s.far.average()
            // As bright above as below: a light that runs around would be on one side.
            val high = s.up.indices.sumOf { s.up[it] * lit[it] } / lit.sum() / s.far.average()
            check(abs(high) < .16) { "the light runs around the ring: $high" }
            least = minOf(least, s.size.average())
            most = maxOf(most, s.size.average())
        })
        val turns = (1 until places.size - 1).count { (places[it] - places[it - 1]) * (places[it + 1] - places[it]) < 0 && abs(places[it]) > .4 }
        tell("a closer look at %.0f pictures: the light goes from %.2f to %.2f, turns %d times in 3.2 s; all points %.2f to %.2f px", rate, places.min(), places.max(), turns, least, most)
        check(places.min() < -.5 && places.max() > .5 && turns in 2..5) { "the light does not go to and fro" }
        // It begins on the left, as the line of the outline does.
        val fresh = RingShow(rate = rate).run(Aim.FREE, 1.0)
        var first = Double.NaN
        fresh.run(aim(Aim.State.CHECKING, at, .9), 1.6, {
            val s = fresh.seen()
            if (first.isNaN() && s.blue.min() > .8 * Manner.BLUE && s.size.max() > 1.25 * s.size.min()) first = s.right[s.size.indices.maxBy { i -> s.size[i] }]
        })
        check(first < 0) { "the light begins on the right: $first" }
    }
    val still = RingShow(animate = false).run(aim(Aim.State.CHECKING, place(4.0, .0), .9), .05)
    val before = still.seen().size
    check(before.contentEquals(still.run(aim(Aim.State.CHECKING, place(4.0, .0), .9), .5).seen().size)) { "it moves although the animations are off" }
}

private const val RADIUS = 70.0
private val curves = System.getenv("CURVES") != null

/** What a camera would see of the ring and of the ticks: how large it is, and how much brighter than a grey wall. */
private fun light(s: RingSight?, ticks: Ticks): Double {
    var all = .0
    if (s != null) for (i in s.size.indices) all += PI * s.size[i] * s.size[i] * (1 + s.blue[i] * 3.4 * 3.4 / 6)
    val area = RADIUS * RADIUS
    for (i in 0 until Ticks.COUNT) {
        // What a point covers is counted already.
        val point = if (s != null && i % 3 == 1) 2 * s.size[i / 3] / RADIUS else .0
        val hidden = minOf(point, ticks.wide[i]) * minOf(point, ticks.long[i])
        all += area * maxOf(ticks.long[i] * ticks.wide[i] - hidden, ticks.rest * Ticks.LONG * Ticks.WIDE)
    }
    for (r in ticks.glow) all += area * r * r * PI / 6 * ticks.blue
    return all
}

/** The outline is complete: the 24 points become ticks, and no light goes out on the way. */
private fun itBecomesTicks() {
    val at = place(-4.0, 2.0)
    val eye = Move.NONE.p
    val left = vec(-1.0, .0, .0)
    /** A user who begins to step aside [starts] seconds after the ticks have come. */
    fun reach(m: Double, starts: Double): Reach {
        val way = ((m - starts) * .3).coerceIn(.0, 1.0)
        return Reach(left, .0, -way * .25, .0, .25)
    }
    fun play(dot: Double, starts: Double = 9.0, each: (Double, Ticks) -> Unit = { _, _ -> }): List<Pair<Double, Double>> {
        val show = RingShow().run(Aim.FREE, 1.0).run(aim(Aim.State.CHECKING, at, .9), 1.5)
        val f = facing(at, eye)
        show.lock = Ring.Lock(Move(mm(f.r, Level(show.head).facing(f)), at), RADIUS * PX, 1.0)
        show.run(Aim.accepted(at), 1.0)
        check(show.ring.stands)
        val ticks = Ticks()
        val out = ArrayList<Pair<Double, Double>>()
        fun line() = light(if (show.ring.drawn) show.seen(1.0) else null, ticks)
        show.run(Aim.accepted(at), .2, { out += it - .2 to line() })
        show.over = true
        ticks.begin(.0, .2, dot)
        show.run(Aim.accepted(at), 1.6, {
            val m = it - 1 / show.rate
            ticks.aim(.2, reach(m, starts), vec(.0, .0, .0))
            check(ticks.step(m, 1 / show.rate, true))
            each(m, ticks)
            out += it to line()
        })
        return out
    }
    /** The largest part of the light of the points that goes within .2 s. */
    fun drop(l: List<Pair<Double, Double>>): Double {
        val full = l.first().second
        return l.maxOf { (t, x) -> l.filter { it.first in t..t + .2 }.maxOf { x - it.second } } / full
    }
    val dot = Ring.SQUARE / RADIUS
    val curve = play(dot)
    val now = drop(curve)
    if (curves) println(curve.filterIndexed { i, _ -> i % 6 == 0 }.joinToString(" ") { "%.2f:%.0f".format(it.first, 100 * it.second / curve[0].second) })
    val without = drop(play(.0))
    tell("from points to ticks: at most %.0f %% of the light goes within .2 s, without the handover %.0f %%", 100 * now, 100 * without)
    check(now < .3) { "the light goes out between the points and the ticks: $now" }
    check(without > .45) { "this check sees nothing" }
    // The picture in which the ticks come can take long. The points are there all the same.
    for (rate in listOf(90.0, 30.0, 10.0)) for (away in listOf(false, true)) {
        val show = RingShow(rate = rate).run(Aim.FREE, 1.0)
        if (!away) show.run(aim(Aim.State.CHECKING, at, .9), 2.0).run(Aim.accepted(at), 1.0)
        val f = facing(at, eye)
        show.lock = Ring.Lock(Move(mm(f.r, Level(show.head).facing(f)), at), RADIUS * PX, 1.0)
        show.over = true
        show.run(Aim.accepted(at), 1.01 / rate)
        check(show.ring.stands != away) { "the ticks take ${if (away) "points that are somewhere else" else "no points"} at $rate pictures a second" }
    }
    // One tick grows out of each point. The other two come from beside it, and are where they belong soon.
    var first = true
    var opened = Double.NaN
    val dark = DoubleArray(2) { Double.NaN }
    play(dot, each = { m, t ->
        if (first) {
            first = false
            for (i in 0 until Ticks.COUNT) if (i % 3 == 1) near(t.long[i], dot, .01, "a tick does not begin as a point") else check(t.wide[i] < .001)
            near(t.fan, 1.0 / Ticks.COUNT, 1e-9, "the ticks are not together")
        }
        if (opened.isNaN() && t.fan == .0) opened = m
        if (m > .9) check(t.wide[0] > .7 * Ticks.WIDE && t.wide[Ticks.COUNT - 1] > .7 * Ticks.WIDE) { "no light is left where the user begins" }
        // One at the top, and one near the bottom, beside the mark of where the user is.
        for ((k, i) in listOf(Ticks.COUNT / 2 + 1, 7).withIndex()) if (dark[k].isNaN() && m > .1 && t.wide[i] < .5 * Ticks.WIDE) dark[k] = m
    })
    tell("the ticks are open after %.2f s, dark above after %.2f s, below after %.2f s", opened, dark[0], dark[1])
    check(opened in .25..(.35) && dark[0] in .25..(.45) && dark[1] in .55..(.8) && dark[1] > dark[0] + .2) { "the light goes from the top down" }
    // Who sets off at once sees the way behind them all the time.
    play(dot, starts = .05, each = { m, t ->
        val gone = (m - .05) * .3
        for (i in 0 until Ticks.COUNT) {
            val u = 1 - (i + .5) / Ticks.COUNT
            // The light follows the head a moment later.
            if (m > OPEN && u < gone - .3 * .2) check(t.wide[i] > .9 * Ticks.WIDE) { "tick $i is dark although the user was there, $m" }
        }
    })
    // Without the animations of the system the ticks are there at once, as they stay.
    val still = Ticks().apply { begin(.0, .2, dot) }
    val shown = List(2) {
        still.aim(.2, reach(.0, 9.0), vec(.0, .0, .0))
        still.step(.02 + it, .02, false)
        still.long.copyOf() to still.wide.copyOf()
    }
    check(still.fan == .0 && still.light == 1.0 && shown[0].first.contentEquals(shown[1].first) && shown[0].second.contentEquals(shown[1].second)) { "it moves although the animations are off" }
}

private const val OPEN = .32

/** The ring closes, and the name of the station takes its place before it has gone. */
private fun itMakesRoomForTheName() {
    fun ticks() = Ticks().apply {
        begin(.0, .2, Ring.SQUARE / RADIUS)
        for (i in 0..180) {
            aim(.2, Reach(vec(-1.0, .0, .0), .0, -.25, .0, .25), vec(.0, .0, .0))
            step(i / 90.0, 1 / 90.0, true)
        }
    }
    val t = ticks()
    val full = t.light
    check(t.lead == .0 && t.name == .0) { "the name stands in the ring" }
    t.end(181 / 90.0)
    var last = .0
    var line = Double.NaN
    var words = Double.NaN
    var gone = Double.NaN
    for (i in 0..90) {
        val m = i / 90.0
        val there = t.step(181 / 90.0 + m, 1 / 90.0, true)
        val ring = if (there) t.light / full else .0
        if (i == 0) check(ring > .95) { "the ring goes dark when it begins to close: $ring" }
        check(maxOf(ring, t.name) > .4) { "neither the ring nor the name can be seen after $m s: $ring ${t.name}" }
        check(t.name >= last - 1e-9 && t.lead >= t.name) { "the name goes back, or comes before its line" }
        last = t.name
        if (line.isNaN() && t.lead > .02) line = m
        if (words.isNaN() && t.name > .02) words = m
        if (gone.isNaN() && !there) gone = m
    }
    tell("the name: its line grows from %.2f s, the words come from %.2f s, the ring has gone after %.2f s", line, words, gone)
    check(line in .2..(.4) && words in line..(.42) && last == 1.0 && gone in .5..(.7))
    val still = ticks()
    still.end(181 / 90.0)
    check(!still.step(181 / 90.0, 1 / 90.0, false) && still.name == 1.0 && still.lead == 1.0) { "without animations the name is there at once" }
}

/** It stands in the room, and does not hang on the head. */
private fun inTheRoom() {
    val free = Aim.FREE
    val eye = Move.NONE.p
    fun yaw(a: Double) = Move(rot(.0, a, .0), eye)
    fun signed(a: DoubleArray, b: DoubleArray) = Math.toDegrees(atan2(a[0] * b[2] - a[2] * b[0], a[0] * b[0] + a[2] * b[2]))
    // 40 degrees in .3 s. The ring stays behind, and is there soon after the head has stopped.
    for (rate in listOf(90.0, 72.0, 30.0)) for (soft in listOf(false, true)) {
        val show = RingShow(rate = rate).run(aim(Aim.State.READ), 1.5).run(free, .1)
        var behind = .0
        var before = show.middle()
        show.run(free, .3, {
            behind = maxOf(behind, angle(show.middle(), Aim.axis(show.head)))
            before = show.middle()
        }) {
            val u = (it / .3).coerceIn(.0, 1.0)
            show.head = yaw(-Math.toRadians(40.0) * if (soft) u * u * (3 - 2 * u) else u)
        }
        val end = Aim.axis(show.head)
        var there = .0
        var over = .0
        show.run(free, .75, {
            val off = signed(show.middle(), end)
            if (angle(show.middle(), end) > 1.5) there = it
            over = maxOf(over, -off * kotlin.math.sign(signed(before, end)))
        })
        tell("a quick turn, %s, %.0f pictures: behind %.1f, there after %.2f s, %.1f too far", if (soft) "soft" else "even", rate, behind, there, over)
        check(behind in 10.0..18.0 && there <= .6 && over <= 1.0)
    }
    // However far and fast the head turns: never out of the view, and never a leap.
    for (speed in listOf(120.0, 300.0, 700.0)) {
        val show = RingShow().run(free, 1.0)
        var last = show.middle()
        var most = .0
        show.run(free, 1.0, {
            val now = show.middle()
            most = maxOf(most, angle(now, Aim.axis(show.head)))
            check(angle(now, last) < 1.6 * speed / 90 + 2.5) { "a leap of ${angle(now, last)} at $speed degrees a second" }
            last = now
        }) { show.head = yaw(Math.toRadians(speed * it.coerceAtMost(.5))) }
        tell("%.0f degrees a second: behind %.1f", speed, most)
        check(most < 22) { "lost" }
    }
    // A slow turn: it searches on, in what the user sees now.
    val slow = RingShow().run(free, 1.0)
    var far = .0
    slow.run(free, 12.0, { far = maxOf(far, angle(slow.middle(), Aim.axis(slow.head))) }) { slow.head = yaw(Math.toRadians(20 * it)) }
    tell("a slow turn: at most %.1f degrees from the middle", far)
    check(far < 18)
}
