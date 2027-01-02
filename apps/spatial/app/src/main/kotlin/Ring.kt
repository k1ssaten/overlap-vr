package io.github.haor.overlap

import io.github.haor.overlap.core.Aim
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.dot
import io.github.haor.overlap.core.facing
import io.github.haor.overlap.core.mm
import io.github.haor.overlap.core.mul
import io.github.haor.overlap.core.mv
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.turnOf
import io.github.haor.overlap.core.tv
import io.github.haor.overlap.core.vec
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** How the ring lives. All that may still be changed about its look stands here. */
internal object Manner {
    /** The free ring, in pixels of the design, see [PX]: four degrees around its middle. */
    const val RADIUS = 92.0
    const val POINT = 3.3
    /** The light of a point that wants nothing while the ring is at work. 1 is one that wants to go. */
    const val DIM = .47
    /** How much the points float by themselves in an empty ring, and in one at work. 0: they stand still. */
    const val FLOATS = .8
    const val AT_WORK = .5
    /** An empty ring breathes: how long that takes, s, and its radius and light when it is small and large. */
    const val BREATH = 4.8
    const val SMALL = .965
    const val LARGE = 1.05
    const val LOW = .42
    const val HIGH = .72
    /** So much more light a single point has now and then. */
    const val TWINKLE = .12
    /** How far the middle of an empty ring drifts, as a part of the radius. */
    const val DRIFT = .05
    /** Before it goes on, one side reaches to the next place, as a part of the radius. */
    const val PEEK = .24
    /** So far a point comes out towards the thing for which it votes, as a part of the radius. */
    const val BULGE = .2
    /** How far the ring shakes when a thing is no station, in pixels. */
    const val SHAKES = 6.0
    // How it goes to a place, 1/s: it is there after about 4.2 divided by this, near or far.
    /** From one place to the next while it searches. */
    const val STROLL = 4.7
    /** To a thing that has won. When another is nearly as good, and nobody looks at one of them, it hesitates. */
    const val DOUBTS = 4.6
    const val SURE = 6.6
    /** The user looks at a thing: there at once. */
    const val HEARS = 9.5
    /** 1: it stops without swinging. Less: a little weight. */
    const val WEIGHT = .78
    /** It sets off and changes its mind softly, s. */
    const val SOFTLY = .07
    /** In a quick turn of the head it only comes along, 1/s. */
    const val HEAD = 9.5
    /** So far it may stay behind the middle of the view then. From SLACK on it is dragged along, softly, degrees. */
    const val SLACK = 9.0
    const val EDGE = 17.0
    /**
     * So far from the middle of the view it goes to a thing that has won, degrees. The first network finds
     * things up to 28 degrees to the side: a ring that waits beside one looks as if it had missed.
     */
    const val SIGHT = 32.0
    /** How soft that is, s. */
    const val DRAG = .045
    /** So much of its way all points go together. The rest makes the ring stretch, 0 to 1. */
    const val TOGETHER = .4
    /** The blue light of the points while the ring looks closely. */
    const val BLUE = .5
    /**
     * A soft light goes over it then, from the left to the right and back: how bright, how wide as a part of the
     * radius, and how long one way takes, s. Not around the ring: that reads as a bar that counts.
     */
    const val GLIMMER = .85
    const val GLIMMER_WIDE = .42
    const val GLIMMER_WAY = .8
    /** And beside the line, where the outline is being drawn. */
    const val DRAWN = .8
}

/**
 * The ring of light. It is what the first network does: it searches by itself, goes to what looks like a
 * station, and listens to the user when they look at one. It has 24 points, and each has its own
 * courage and its own vote: a bold one shows early for which thing it is, a careful one waits until much
 * speaks for it. They show it with their light and stay in the ring.
 *
 * This is only a drawing. Which thing is meant, and whether it is a station, comes from [Aim.state].
 *
 * All places are directions from the eye, in the axes of the Stage. So the ring looks the same from
 * any distance, a step of the user does not leave it behind, and a turn of the head does not take it along.
 */
class Ring {
    /** The marks of the station inside: its face, the radius of the ticks as an angle, and how much of the outline is drawn. */
    class Lock(val face: Move, val radius: Double, val drawn: Double)

    private class Point(val i: Int) {
        /** In turns from the bottom to the right, as the ticks of the [Dial]: each is where a tick will be. */
        val turn = (i + .5) / COUNT
        val bold = COURAGE[i * 7 % 12] + i % 2 * .035
        /** Its way around the outline, which is drawn from the left to both sides. */
        val along = (.75 - turn).mod(1.0).let { 2 * min(it, 1 - it) }
        var x = .0
        var y = .0
        var z = -1.0
        var vx = .0
        var vy = .0
        var vz = .0
        /** The middle of the ring as this point knows it. */
        var cx = .0
        var cy = .0
        var cz = -1.0
        /** One over its distance. */
        var near = 1 / BAND_DISTANCE
        var bright = .0
        /** Its light while it wants nothing. */
        var rest = Manner.DIM
        /** Until it sets out from an outline, s, and how long it is on its way then. */
        var waits = .0
        var flies = .0
    }

    private val points = List(COUNT, ::Point)
    private val middle = vec(.0, .0, -1.0)
    private val speed = vec(.0, .0, .0)
    private var near = 1 / BAND_DISTANCE
    private var radius = Manner.RADIUS * PX
    private var lively = 1.0
    /** How empty the ring is. Only then it breathes: beside a station it is quiet. */
    private var idle = 1.0
    private var breathing = .0
    private val wander = Wander()
    /** How far one side reaches to the next place now: how much, to the right and up. */
    private var lean = .0
    private var leanX = .0
    private var leanY = .0
    private var light = .75
    private var blue = .0
    /** 1: it hangs on the head. 0: it stands in the room. */
    private var hangs = 1.0
    private var time = .0

    /** The goal, a moment late: it sets off softly, and turns around without a jolt. */
    private val aimed = vec(.0, .0, -1.0)
    /** Since the user has made it change its mind, s. */
    private var heard = Double.POSITIVE_INFINITY
    private var decided = false
    /** It has come to the thing and is around it. The guide looks closely while the ring is still on its way. */
    private var bound = false
    /** For how long it has been closed around the thing, and the networks look, s. */
    private var looking = .0
    /** It has been somewhere. When it comes back it begins there, if that can be seen. */
    private var known = false

    private var head: DoubleArray? = null
    private var target: DoubleArray? = null
    private var last: Aim? = null
    /**
     * Where the thing is, without the steps of the pictures: each one puts it a little elsewhere. The ring is
     * bound to this place, or it would jump about ten times a second.
     */
    private val steady = FollowPlace(STEADY)
    private var shaken = Double.POSITIVE_INFINITY
    /** The points vote: it is not bound to a thing yet. */
    private var votes = true

    /** How much of it is there, from 0 to 1. */
    var seen = .0
        private set
    /** How much of it the ticks have taken over. */
    private var gone = .0
    /** The front of the ring is -z, as with every mark: this is where its points are drawn. */
    var face = Move.NONE
        private set

    val drawn
        get() = seen > 0 && gone < 1

    /** It stood around its station when the ticks came: its points can become them. */
    var stands = false
        private set

    /** Where it is, as a direction from the eye. */
    val direction
        get() = mul(middle, 1 / norm(middle))

    /**
     * The Stage is told anew all the time, and is hardly another one. After a recentering nothing may fly
     * from an old place to a new one: the ring comes anew.
     */
    fun moved(change: Move) {
        if (norm(change.p) < .3 && norm(turnOf(change.r)) < .1) return
        seen = .0
        head = null
        known = false
        steady.forget()
    }

    /**
     * An outline goes: its light comes back into the view. from: a place on it in the Stage, u goes from
     * the left over the top.
     */
    fun scatter(eye: DoubleArray, from: (Double) -> DoubleArray) {
        seen = 1.0
        gone = .0
        blue = .0
        radius = Manner.RADIUS * PX
        lively = .0
        light = 1.0
        speed.fill(.0)
        fresh = true
        known = false
        for (p in points) {
            val v = sub(from((.75 - p.turn).mod(1.0)), eye)
            val far = max(.1, norm(v))
            p.x = v[0] / far
            p.y = v[1] / far
            p.z = v[2] / far
            p.vx = .0
            p.vy = .0
            p.vz = .0
            p.near = 1 / far
            p.bright = 1.0
            p.waits = .1 + p.i % 6 * .02
            p.flies = FLIGHT
        }
    }

    /** The middle of the ring goes to its place at once with the next picture. */
    private var fresh = true

    /**
     * One picture. [lock]: the station that the ring has bound. [over]: other marks have taken its place.
     * [done]: there is nothing left to measure at the place that the user looks at.
     */
    fun step(
        aim: Aim?,
        eye: Move,
        level: Level,
        lock: Lock?,
        over: Boolean,
        done: Boolean,
        /** Where nobody has looked yet, in radians to the left of the view. */
        unseen: Double,
        /** The card stays free of it. */
        card: Wander.Card?,
        dt: Double,
        animate: Boolean,
    ) {
        time += dt
        val at = aim?.at
        val now = aim?.state
        val held = at != null && now != Aim.State.LET_GO
        val holding = held && now == Aim.State.HOLDING
        val locked = held && !holding && (now == Aim.State.ACCEPTED || aim?.part == 1.0)
        val axis = Aim.axis(eye)
        val goal = at?.let { sub(steady(lock?.face?.p?.takeIf { locked } ?: it, eye.p, dt, animate), eye.p) }
        if (at == null) steady.forget()
        val far = goal?.let { max(.1, norm(it)) } ?: BAND_DISTANCE
        goal?.let { for (k in 0..2) it[k] /= far }
        // Both last for one moment of the guide. The ring needs longer to say no, and to show that it has heard.
        shaken += dt
        heard += dt
        if (aim != null && aim !== last) {
            if (now == Aim.State.LET_GO) {
                shaken = .0
                goal?.let(wander::refuse)
            }
            if (held && !locked && aim.reason != Aim.Reason.NONE) {
                bound = false
                decided = aim.reason != Aim.Reason.FINDER
                if (decided) heard = .0
            }
        }
        last = aim
        if (!held) decided = false
        val refuses = animate && !held && shaken < REFUSES
        val reads = !held && !refuses && now == Aim.State.READ

        // The known room can come back while the user looks somewhere else. The ring stays with them.
        val there = aim != null && !done && !(locked && goal != null && dot(goal, axis) < OUT)
        if (!there && seen == .0) {
            head = null
            return
        }
        // Asked before the first point goes. That picture can be a long one.
        if (gone == .0) stands = bound && seen > .9 && goal != null && apart(middle, goal) < 2 * LANDS
        if (locked && over) gone = if (animate) min(1.0, gone + dt / HANDS) else 1.0
        // They have gone again: the ring comes anew.
        else if (gone >= 1) seen = .0 else gone = max(.0, gone - dt / HANDS)

        val pulls = aim?.pulls.orEmpty()
        val belief = if (at == null) .0 else pulls.firstOrNull { distance2(it.at, at) < .06 }?.belief ?: aim?.part ?: .0
        val rival = pulls.firstOrNull { at == null || distance2(it.at, at) >= .06 }?.belief ?: .0
        val care = aim?.care ?: .0

        val begins = seen == .0
        if (goal == null || !held || begins && animate) bound = false
        else if (!animate || apart(middle, goal) < LANDS && norm(speed) < SLOWS) bound = true
        // It closes and turns blue around the thing, not on the way to it.
        val goes = holding || held && !locked && !bound
        votes = !refuses && !reads && (goes || !held)
        looking = if (animate && held && !goes && !locked) looking + dt else .0

        // From the last station it sets off to the next one, or into the room. Anywhere else it comes into the view.
        val start = if (known && apart(middle, axis) < Math.toRadians(Manner.SIGHT)) unit(middle) else axis
        if (begins) wander.begin(start)
        // Points come back from an outline: first they become a ring again.
        else if (fresh) wander.begin(axis, 1.9)
        val to: DoubleArray
        val pace: Double
        var weight = Manner.WEIGHT
        var softly = Manner.SOFTLY
        when {
            held && goal != null -> {
                // It does not leave the view: at its edge it waits for the user to turn.
                to = if (locked) goal else within(goal, axis, Math.toRadians(Manner.SIGHT))
                pace =
                    if (locked) 9.0
                    else if (!goes || decided) Manner.HEARS
                    else Manner.DOUBTS + (Manner.SURE - Manner.DOUBTS) * ((belief - rival) / .25).coerceIn(.0, 1.0)
                if (locked) weight = 1.0
                if (locked || decided) softly = .02
            }
            refuses -> {
                to = middle.copyOf()
                pace = 6.0
            }
            reads -> {
                // The user reads: the ring goes a little out of the way.
                val up = 16 * PX
                to = vec(axis[0] + up * level.axes[1], axis[1] + up * level.axes[4], axis[2] + up * level.axes[7])
                pace = 2.1
                weight = 1.0
            }
            animate -> {
                wander.step(eye, axis, level.axes, unseen, pulls.map { Wander.Thing(unit(sub(it.at, eye.p)), it.belief) }, card, dt)
                to = wander.place
                pace = if (wander.turning) Manner.HEAD else Manner.STROLL
                if (wander.turning) {
                    weight = 1.0
                    softly = .0
                }
            }
            else -> {
                to = axis
                pace = Manner.HEAD
            }
        }
        val hang = if (reads) .9 else .0
        if (held || refuses || reads) wander.rest(middle, eye.r, dt)
        val loose = !locked && !reads
        // Until the outline tells the size, room for a station that is near.
        val wide = 1.45 * max(.03, .068 / far + .006)
        val r =
            when {
                locked -> (lock?.radius ?: max(64 * PX, wide)) * TICK
                goes -> max(84 * PX, wide)
                held -> max(71 * PX, wide)
                refuses -> 1.08 * Manner.RADIUS * PX
                reads -> .87 * Manner.RADIUS * PX
                else -> Manner.RADIUS * PX
            }
        val alive =
            when {
                locked -> .0
                goes -> .6
                held -> .06
                refuses -> .9
                reads -> .6
                else -> 1.0
            }
        val empty = if (!animate || refuses || reads || held && !goes) .0 else if (goes) .35 else 1.0
        val lit = if (refuses) .6 else if (reads) .55 else 1.0
        val close = if (held && !goes) Manner.BLUE else .0
        // One place or the other: between them the eyes would see it double.
        val depth = if (held) 1 / far else 1 / BAND_DISTANCE
        val quick = if (animate) 1 - exp(-dt / .13) else 1.0
        if (begins || fresh || !animate) {
            val from = if (begins && animate && !locked) start else to
            for (k in 0..2) {
                middle[k] = from[k]
                aimed[k] = from[k]
            }
            speed.fill(.0)
            near = depth
            hangs = hang
            if (begins) {
                blue = close
                lively = alive
                idle = empty
                light = lit
                radius = .6 * r
                gone = .0
            }
            target = goal?.copyOf()
            fresh = false
        }
        if (there) seen += (1 - seen) * (if (animate) soft(dt, .12) else 1.0)
        else {
            seen -= seen * (if (animate) soft(dt, .09) else 1.0)
            if (seen < .02) {
                seen = .0
                return
            }
        }
        radius += (r - radius) * quick
        lively += (alive - lively) * quick
        idle += (empty - idle) * if (animate) soft(dt, .2) else 1.0
        breathing += dt * idle
        lean = wander.thinks * if (held || refuses || reads) .0 else 1.0
        known = true
        light += (lit - light) * quick
        blue += (close - blue) * quick
        near += (depth - near) * if (animate) soft(dt, .18) else 1.0
        hangs += (hang - hangs) * if (animate) soft(dt, .1) else 1.0
        if (!begins) carry(eye.r, goal)
        head = eye.r.copyOf()
        target = goal?.copyOf()

        val side = side(eye, level)
        if (begins || !animate) for (p in points) settle(p, side)
        val shake = if (refuses) Manner.SHAKES * PX * sin(21 * shaken) * exp(-4.6 * shaken) else .0
        if (lean > 0) {
            val x = dot(sub(wander.next, middle), vec(-side.r[0], -side.r[3], -side.r[6]))
            val y = dot(sub(wander.next, middle), vec(side.r[1], side.r[4], side.r[7]))
            val long = max(1e-6, hypot(x, y))
            leanX = x / long
            leanY = y / long
        }
        want(aim, eye.p, side, care, shake, dt, animate, locked)
        // The springs are stiff. A late picture takes several steps of the same movement.
        val steps = ceil(dt * 120).toInt().coerceIn(1, 14)
        // Only a turn of the head drags it. It may come back from a thing at the side in its own time.
        val aside = if (wander.turning) .0 else max(apart(to, axis), min(if (begins) PI else slack, apart(middle, axis)))
        slack = max(Math.toRadians(Manner.SLACK), aside)
        edge = max(Math.toRadians(Manner.EDGE), slack + .05)
        if (animate) repeat(steps) { move(dt / steps, to, pace, weight, softly, locked, if (loose) axis else null) }
        else for (p in points) settle(p, side)
        for (p in points) if (p.waits <= 0) p.near += (near - p.near) * if (animate) soft(dt, .15) else 1.0
        face = side
    }

    private fun apart(a: DoubleArray, b: DoubleArray) = Wander.apart(a, b)

    /** Another thing is there at once: the ring itself goes to it. */
    private fun steady(at: DoubleArray, eye: DoubleArray, dt: Double, animate: Boolean): DoubleArray {
        val same = steady.set && apart(unit(sub(steady.at, eye)), unit(sub(at, eye))) < SAME
        if (!animate || !same) steady.set(at) else steady.to(at, dt)
        return steady.at
    }

    /** The nearest direction to [goal] that is not farther than [most] from [view], rad. */
    private fun within(goal: DoubleArray, view: DoubleArray, most: Double): DoubleArray {
        if (apart(goal, view) <= most) return goal
        val along = dot(goal, view)
        val side = DoubleArray(3) { goal[it] - along * view[it] }
        val wide = norm(side)
        return if (wide < 1e-9) view else DoubleArray(3) { view[it] * cos(most) + side[it] / wide * sin(most) }
    }

    /** The ring goes with the head, or with the station that it holds while the user steps aside. */
    private fun carry(now: DoubleArray, goal: DoubleArray?) {
        val old = head ?: return
        // The way of the head since the last picture.
        val way = DoubleArray(9)
        for (i in 0..2) for (j in 0..2) for (k in 0..2) way[3 * i + j] += now[3 * i + k] * old[3 * j + k]
        val before = target
        var dx = .0
        var dy = .0
        var dz = .0
        if (goal != null && before != null && distance2(goal, before) < .0012) {
            dx = (goal[0] - before[0]) * (1 - hangs)
            dy = (goal[1] - before[1]) * (1 - hangs)
            dz = (goal[2] - before[2]) * (1 - hangs)
        }
        fun x(x: Double, y: Double, z: Double) = x + hangs * (way[0] * x + way[1] * y + way[2] * z - x)
        fun y(x: Double, y: Double, z: Double) = y + hangs * (way[3] * x + way[4] * y + way[5] * z - y)
        fun z(x: Double, y: Double, z: Double) = z + hangs * (way[6] * x + way[7] * y + way[8] * z - z)
        fun turn(v: DoubleArray, k: Int, x: Double, y: Double, z: Double) {
            v[k] = x(x, y, z)
            v[k + 1] = y(x, y, z)
            v[k + 2] = z(x, y, z)
        }
        turn(middle, 0, middle[0], middle[1], middle[2])
        turn(speed, 0, speed[0], speed[1], speed[2])
        turn(aimed, 0, aimed[0], aimed[1], aimed[2])
        middle[0] += dx
        middle[1] += dy
        middle[2] += dz
        aimed[0] += dx
        aimed[1] += dy
        aimed[2] += dz
        for (p in points) {
            if (p.waits > 0) continue
            turn(moved, 0, p.x, p.y, p.z)
            turn(moved, 3, p.vx, p.vy, p.vz)
            turn(moved, 6, p.cx, p.cy, p.cz)
            p.x = moved[0] + dx
            p.y = moved[1] + dy
            p.z = moved[2] + dz
            p.vx = moved[3]
            p.vy = moved[4]
            p.vz = moved[5]
            p.cx = moved[6] + dx
            p.cy = moved[7] + dy
            p.cz = moved[8] + dz
        }
    }

    private val moved = DoubleArray(9)

    /** The plane of the ring, upright for the user. */
    private fun side(eye: Move, level: Level): Move {
        val far = 1 / (near * norm(middle))
        val at = vec(eye.p[0] + middle[0] * far, eye.p[1] + middle[1] * far, eye.p[2] + middle[2] * far)
        val face = facing(at, eye.p)
        return Move(mm(face.r, level.facing(face)), at)
    }

    /** Where each point wants to stand beside the middle of the ring: to the right and up, and its light. */
    private val right = DoubleArray(COUNT)
    private val up = DoubleArray(COUNT)
    private var rx = .0
    private var ry = .0
    private var rz = .0
    private var ux = .0
    private var uy = .0
    private var uz = .0

    private fun want(
        aim: Aim?,
        eye: DoubleArray,
        side: Move,
        care: Double,
        shake: Double,
        dt: Double,
        animate: Boolean,
        locked: Boolean,
    ) {
        rx = -side.r[0]
        ry = -side.r[3]
        rz = -side.r[6]
        ux = side.r[1]
        uy = side.r[4]
        uz = side.r[7]
        // Each point votes by itself. The order of the things must not depend on who is ahead just now, or
        // many points would change their mind at once.
        val ways =
            if (!votes || aim == null) emptyList()
            else aim.pulls.map { Wander.Thing(unit(sub(it.at, eye)), it.belief) }.sortedBy { atan2(it.to[0], -it.to[2]) }
        val amount = if (animate) lively * (Manner.AT_WORK + (Manner.FLOATS - Manner.AT_WORK) * idle) else .0
        val breath = breath(breathing)
        val wide = radius * (1 + idle * (Manner.SMALL + (Manner.LARGE - Manner.SMALL) * breath - 1))
        // Two slow ways that do not fit into each other: it never goes in a circle, and never the same way.
        val drift = idle * radius * Manner.DRIFT
        val aside = .07 * radius * lean * leanX + drift * (sin(.61 * breathing) + .4 * sin(1.13 * breathing + 1))
        val above = .07 * radius * lean * leanY + drift * (.9 * sin(.47 * breathing + 2) + .4 * sin(.97 * breathing))
        for (p in points) {
            val n = 2.0 * p.i
            val w = sin(time * (.9 + .5 * (n * .618).mod(1.0)) + n * 2.4)
            val v = sin(time * (.7 + .6 * (n * .37).mod(1.0)) + n * 4.1)
            val turn = 2 * PI * p.turn + .035 * v * amount
            val x = sin(turn)
            val y = -cos(turn)
            val faces = x * leanX + y * leanY
            val front = max(.0, faces)
            val reach = lean * (Manner.PEEK * front * front * front - .05 * max(.0, -faces))
            val r = wide * (1 + .045 * w * amount + reach)
            val ax = x * r + shake + aside
            val ay = y * r + above
            var dx = ax
            var dy = ay
            var bright = .0
            // Its own vote: for which thing, and how much it dares already.
            val mine = ways.vote(p, x, y)
            if (mine != null) {
                val gx = (mine.to[0] - p.cx) * rx + (mine.to[1] - p.cy) * ry + (mine.to[2] - p.cz) * rz
                val gy = (mine.to[0] - p.cx) * ux + (mine.to[1] - p.cy) * uy + (mine.to[2] - p.cz) * uz
                val far = hypot(gx, gy)
                val e = smooth(-.18, .18, mine.belief - p.bold * .75 - care * .1)
                val near = if (far > 1e-6) max(.0, (x * gx + y * gy) / far) else .0
                // Inside the ring already, there is no side: then all of them light up.
                val outside = ((far / PX - 24) / 110).coerceIn(.0, 1.0)
                bright = e * (1 - outside * (1 - near * near))
                val out = Manner.BULGE * r * e * outside * near * near * near
                if (out > 0) {
                    dx = ax + gx / far * out
                    dy = ay + gy / far * out
                }
            }
            // The user has made it change its mind: the light runs through the points, the bold ones first.
            if (heard < 1.2) bright = max(bright, .9 * exp(-((heard - .06 - .22 * p.bold) / .11).let { it * it }))
            if (looking > 0) {
                val at = -(1 + Manner.GLIMMER_WIDE / 2) * cos(PI * looking / Manner.GLIMMER_WAY)
                val near = exp(-((x - at) / Manner.GLIMMER_WIDE).let { it * it })
                bright = max(bright, Manner.GLIMMER * near * smooth(.0, .12, looking))
            }
            right[p.i] = dx
            up[p.i] = dy
            if (locked) bright = 1.0
            p.bright += (bright - p.bright) * if (animate) soft(dt, if (looking > 0) .05 else .1) else 1.0
            val own = Manner.LOW + (Manner.HIGH - Manner.LOW) * breath + Manner.TWINKLE * max(.0, v)
            p.rest = min(1.0, Manner.DIM + (own - Manner.DIM) * idle + .5 * lean * front * front)
        }
    }

    /** What speaks for a thing gives it votes, and a point rather takes the one that it faces. */
    private fun List<Wander.Thing>.vote(p: Point, x: Double, y: Double): Wander.Thing? {
        if (size < 2) return firstOrNull()
        fun weight(t: Wander.Thing): Double {
            val gx = (t.to[0] - p.cx) * rx + (t.to[1] - p.cy) * ry + (t.to[2] - p.cz) * rz
            val gy = (t.to[0] - p.cx) * ux + (t.to[1] - p.cy) * uy + (t.to[2] - p.cz) * uz
            return max(.0, t.belief - .1) * (1.05 + (x * gx + y * gy) / (hypot(gx, gy) + 30 * PX))
        }
        val all = sumOf(::weight)
        var share = .0
        return firstOrNull {
            share += weight(it)
            (p.i * .618).mod(1.0) * all <= share
        }
    }

    /** [view]: the middle of the view, for a ring that hangs on nothing. */
    private fun move(
        h: Double,
        to: DoubleArray,
        pace: Double,
        weight: Double,
        softly: Double,
        locked: Boolean,
        view: DoubleArray?,
    ) {
        val by = if (softly > 0) 1 - exp(-h / softly) else 1.0
        for (k in 0..2) {
            aimed[k] += (to[k] - aimed[k]) * by
            speed[k] += ((aimed[k] - middle[k]) * pace * pace - 2 * weight * pace * speed[k]) * h
            way[k] = speed[k] * h
            middle[k] += way[k]
        }
        // It stretches only so far. A quicker ring does not come apart.
        val together = 1 - (1 - Manner.TOGETHER) * min(1.0, STRETCHES / max(1e-6, norm(speed)))
        for (k in 0..2) way[k] *= together
        if (view != null) {
            drag(view, h)
            // It is a direction. A straight way to a far place must not make it shorter, or it would leap.
            val long = norm(middle)
            val out = dot(speed, middle) / long
            for (k in 0..2) {
                middle[k] /= long
                speed[k] -= out * middle[k]
            }
            for (p in points) {
                if (p.waits > 0) continue
                p.x += way[0]
                p.y += way[1]
                p.z += way[2]
                p.cx += way[0]
                p.cy += way[1]
                p.cz += way[2]
            }
        }
        val sx = speed[0] * rx + speed[1] * ry + speed[2] * rz
        val sy = speed[0] * ux + speed[1] * uy + speed[2] * uz
        val fast = hypot(sx, sy) + PX
        for (p in points) {
            if (p.waits > 0) {
                p.waits -= h
                p.cx = middle[0]
                p.cy = middle[1]
                p.cz = middle[2]
                continue
            }
            // The side that faces the goal sets off first, and the back follows: the ring stretches and
            // stays a ring.
            val a = right[p.i]
            val b = up[p.i]
            val r = max(PX, hypot(a, b))
            val back = (1 - (a * sx + b * sy) / (r * fast)) / 2 * min(1.0, fast / (60 * PX))
            val lag = 1 - exp(-h / if (locked) .02 else .035 + .13 * back)
            p.cx += (middle[0] - p.cx) * lag
            p.cy += (middle[1] - p.cy) * lag
            p.cz += (middle[2] - p.cz) * lag
            val gx = p.cx + a * rx + b * ux - p.x
            val gy = p.cy + a * ry + b * uy - p.y
            val gz = p.cz + a * rz + b * uz - p.z
            val stiff: Double
            val damp: Double
            if (p.flies > 0) {
                p.flies -= h
                stiff = 86.0
                damp = 13.4
            } else if (locked) {
                stiff = 900.0
                damp = 46.0
            } else {
                stiff = 230 - 40 * p.bold
                damp = 2 * sqrt(stiff) * .62
            }
            p.vx += (gx * stiff - damp * p.vx) * h
            p.vy += (gy * stiff - damp * p.vy) * h
            p.vz += (gz * stiff - damp * p.vz) * h
            p.x += p.vx * h
            p.y += p.vy * h
            p.z += p.vz * h
        }
    }

    /** How far all points go together in this step. */
    private val way = DoubleArray(3)

    /** A quick turn of the head leaves the ring behind, but does not lose it. */
    private fun drag(view: DoubleArray, h: Double) {
        val far = apart(middle, view)
        if (far <= slack) return
        val near = min(edge, slack + (far - slack) * exp(-h / Manner.DRAG))
        val long = norm(middle)
        val along = dot(middle, view)
        // Straight behind the user there is no side. Any will do.
        for (k in 0..2) across[k] = middle[k] - along * view[k]
        val wide = norm(across)
        if (wide < 1e-9) across[0] = 1.0
        for (k in 0..2) {
            val now = long * (view[k] * cos(near) + across[k] / max(1e-9, wide) * sin(near))
            way[k] += now - middle[k]
            middle[k] = now
        }
    }

    private val across = DoubleArray(3)
    private var slack = .0
    private var edge = .0

    /** The point stands in the ring, without a way to it. */
    private fun settle(p: Point, side: Move) {
        val r = radius
        val x = r * sin(2 * PI * p.turn)
        val y = -r * cos(2 * PI * p.turn)
        p.x = middle[0] - x * side.r[0] + y * side.r[1]
        p.y = middle[1] - x * side.r[3] + y * side.r[4]
        p.z = middle[2] - x * side.r[6] + y * side.r[7]
        p.vx = .0
        p.vy = .0
        p.vz = .0
        p.cx = middle[0]
        p.cy = middle[1]
        p.cz = middle[2]
        p.near = near
        p.waits = .0
        p.flies = .0
    }

    /**
     * put: the place of point i in the axes of [face], its radius in pixels, and its blue light. The line
     * runs from the left to both sides, and the points beside it light up with it.
     */
    fun show(eye: DoubleArray, line: Double, put: (Int, DoubleArray, Double, Double) -> Unit) {
        val left = seen * (1 - smooth(.0, 1.0, gone))
        for (p in points) {
            val far = 1 / (p.near * sqrt(p.x * p.x + p.y * p.y + p.z * p.z))
            val at =
                vec(
                    eye[0] + p.x * far - face.p[0],
                    eye[1] + p.y * far - face.p[1],
                    eye[2] + p.z * far - face.p[2],
                )
            // No point can be drawn more clearly than another. The eye takes a larger one for a brighter one.
            val bright = min(1.0, p.rest + (1 - p.rest) * p.bright)
            val size = Manner.POINT * (.86 + .3 * bright) * sqrt((.25 + .85 * bright) * light) * left
            val run = if (line > 0) smooth(p.along - .1, p.along, line * 1.1) else .0
            put(p.i, tv(face.r, at), size, max(blue, run * Manner.DRAWN * blue / Manner.BLUE))
        }
    }

    private fun breath(t: Double): Double {
        val u = (t / Manner.BREATH).mod(1.0)
        // It opens a little faster than it closes.
        return if (u < .42) smooth(.0, .42, u) else 1 - smooth(.46, 1.0, u)
    }

    private fun unit(v: DoubleArray) = mul(v, 1 / max(1e-9, norm(v)))

    companion object {
        const val COUNT = 24
        /** What the points stand on when the ring is closed: the middle of the ticks of the [Dial]. */
        const val TICK = 1 + Ticks.LONG / 2
        /** The square inside one of its bright points, in pixels: from this a tick begins. */
        const val SQUARE = 5.6
        private val COURAGE = doubleArrayOf(.16, .62, .38, .8, .27, .55, .71, .22, .47, .88, .33, .66)
        /** The ring says no, the ticks take over, and a point flies back, s. */
        private const val REFUSES = .55
        private const val HANDS = .3
        /** From this speed on it does not stretch more, rad/s. */
        private const val STRETCHES = .9
        private const val FLIGHT = .9
        /** The cosine of the angle from the middle of the view at which a station is out of it. */
        private val OUT = cos(Math.toRadians(Manner.SIGHT))
        /** So near to the middle of a thing the ring is around it, rad. */
        private const val LANDS = .026
        /** And so slow that its points have come too, rad/s. */
        private const val SLOWS = .3
        /** A thing that is farther than this from where it was is another one, rad. */
        private const val SAME = .035
        /** How far the place of a thing is behind the pictures, half of that, s. */
        private const val STEADY = .1
    }
}
