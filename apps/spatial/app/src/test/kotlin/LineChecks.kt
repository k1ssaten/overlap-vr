package io.github.haor.overlap

import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Shape
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.add
import io.github.haor.overlap.core.facing
import io.github.haor.overlap.core.mm
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.rot
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.vec
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

private const val EYES = 90.0

/** What the user sees of the strips, and how many calls into the system they took. */
private class SeenStrips : Strips {
    val at = Array(Outline.COUNT) { DoubleArray(3) }
    val roll = DoubleArray(Outline.COUNT)
    val tilt = DoubleArray(Outline.COUNT)
    val long = DoubleArray(Outline.COUNT)
    val wide = DoubleArray(Outline.COUNT)
    val on = BooleanArray(Outline.COUNT)
    var moves = 0
    var switches = 0

    override fun place(i: Int, x: Double, y: Double, z: Double) {
        at[i] = vec(x, y, z)
        moves++
    }

    override fun turn(i: Int, roll: Double, tilt: Double) {
        this.roll[i] = roll
        this.tilt[i] = tilt
        moves++
    }

    override fun size(i: Int, long: Double, wide: Double) {
        this.long[i] = long
        this.wide[i] = wide
        moves++
    }

    override fun show(i: Int, on: Boolean) {
        check(this.on[i] != on) { "a strip is switched to what it is already" }
        this.on[i] = on
        switches++
    }

    /** The length of all strips as the user sees them, without the bit that they have in common at a corner. */
    val length
        get() = ends().sumOf { hypot(it[0] - it[2], it[1] - it[3]) }

    /** Two ends for each strip, as the user sees them: x to the right. */
    fun ends() =
        on.indices.filter { on[it] }.map { i ->
            val half = (long[i] - .65 * wide[i]) / 2 * cos(tilt[i])
            val x = half * cos(roll[i])
            val y = half * sin(roll[i])
            doubleArrayOf(-(at[i][0] - x), at[i][1] - y, -(at[i][0] + x), at[i][1] + y)
        }
}

/** How far a point is from a strip with these two ends. */
private fun DoubleArray.away(x: Double, y: Double): Double {
    val dx = this[2] - this[0]
    val dy = this[3] - this[1]
    val k = (((x - this[0]) * dx + (y - this[1]) * dy) / max(1e-12, dx * dx + dy * dy)).coerceIn(.0, 1.0)
    return hypot(x - this[0] - dx * k, y - this[1] - dy * k)
}

/** A box with round edges, about as large as a station: more corners than the line has edges. */
private fun round(): Shape {
    val points = ArrayList<Double>()
    for (sx in listOf(-1, 1)) for (sy in listOf(-1, 1)) for (sz in listOf(-1, 1)) for (i in 0..5) for (j in 0..5) {
        val a = i * PI / 10
        val b = j * PI / 10
        points += sx * (.028 + .01 * cos(a) * cos(b))
        points += sy * (.03 + .01 * sin(a) * cos(b))
        points += sz * (.022 + .01 * sin(b))
    }
    return Shape("round box", points.toDoubleArray())
}

private class LineShow(val shape: Shape = round(), var pose: Move = Move(mm(rot(.0, .5, .0), rot(.3, .0, .1)), vec(.0, .0, -2.2))) {
    val seen = SeenStrips()
    val line = Outline(seen)
    private val rim = Silhouette(shape.points.size / 3)

    fun draw(drawn: Double, eye: DoubleArray = vec(.0, .0, .0)) {
        val face = facing(pose.p, eye)
        line.draw(rim, shape, face, pose, norm(sub(pose.p, eye)), drawn)
    }
}

/**
 * The part of the outline that the guide tells: pictures come 17 times a second and take .08 to .14 s, the guide
 * looks about ten times a second. As on the headset.
 */
private class Told(seed: Long, private val stops: Double = 9.0, private val goesOn: Double = 9.0) {
    private val random = Random(seed)
    private val pictures =
        generateSequence(.0) { it + .057 }.takeWhile { it < 6 }.map { it to it + .08 + .06 * random.nextDouble() }.toList()
    private var next = .0
    private var last = Double.NaN
    var part = .0
        private set

    fun at(t: Double): Double {
        while (next <= t) {
            val new = pictures.lastOrNull { (taken, ready) -> ready <= next && (taken < stops || taken > goesOn) }?.first
            if (new != null) {
                if (!last.isNaN()) part = minOf(1.0, part + minOf(new - last, .3) / 1.2)
                last = new
            }
            next += .092 + .012 * random.nextDouble()
        }
        return part
    }
}

/** The end of the line goes at an even pace, whatever the pictures do, and stops when they stop. */
private fun evenPace() {
    val worst = DoubleArray(3)
    for (seed in 1L..30L) {
        val told = Told(seed)
        val pace = LinePace()
        val show = LineShow()
        val steps = ArrayList<Double>()
        var last = .0
        var whole = .0
        show.draw(1.0)
        val all = show.seen.length
        for (i in 0..300) {
            val part = pace.step(told.at(i / EYES), 1 / EYES, true)
            check(told.part >= 1 || part <= told.part + 1e-9) { "the line is ahead of the pictures" }
            show.draw(part)
            val now = show.seen.length / all
            if (last > .15 && now < .97) steps += now - last
            if (now >= .999 && whole == .0) whole = i / EYES
            last = now
        }
        check(last > .999) { "the line does not close" }
        val mean = steps.average()
        worst[0] = max(worst[0], steps.max() / mean)
        worst[1] = max(worst[1], mean / steps.min())
        worst[2] = max(worst[2], steps.zipWithNext { a, b -> abs(b - a) }.max() / mean)
        check(whole < 1.8) { "the line takes $whole s" }
    }
    check(worst[0] < 1.45 && worst[1] < 1.6 && worst[2] < .2) {
        "the end of the line jumps: at most %.2f times the mean, at least 1/%.2f, from one picture to the next %.2f".format(*worst.toTypedArray())
    }
    // No pictures: it comes to rest where they stopped, and goes on with the next ones.
    val told = Told(3, .5, 1.6)
    val pace = LinePace()
    val parts = (0..340).map { pace.step(told.at(it / EYES), 1 / EYES, true) to told.part }
    val rest = parts.subList((1.35 * EYES).toInt(), (1.65 * EYES).toInt())
    check(rest.all { (part, told) -> told in .2..(.6) && abs(part - told) < .004 }) { "the line goes on without pictures" }
    check(rest.last().first - rest.first().first < .004 && parts.last().first == 1.0) {
        "it moves by ${rest.last().first - rest.first().first} without pictures, and ends at ${parts.last()}"
    }
    // A station that is known already gets its line quickly, and without the animations at once.
    val known = LinePace()
    val quick = (1..60).first { known.step(1.0, 1 / EYES, true) >= 1 }
    check(quick / EYES in .2..(.45)) { "a known line takes ${quick / EYES} s" }
    check(LinePace().step(.4, .01, false) == .4 && LinePace().step(1.0, .01, false) == 1.0)
    // It was whole for a long time and has to be drawn again: no time is lost with what was over.
    repeat(9000) { known.step(1.0, 1 / EYES, true) }
    repeat(60) { known.step(.0, 1 / EYES, true) }
    check(known.step(.0, 1 / EYES, true) < .03) { "the old line stays" }
}

/** From the left to both sides, without a gap, and never a whole edge at once. */
private fun growing() {
    val show = LineShow()
    show.draw(1.0)
    val all = show.seen.length
    val whole = show.seen.ends()
    val left = whole.minOf { minOf(it[0], it[2]) }
    val right = whole.maxOf { max(it[0], it[2]) }
    val middle = whole.flatMap { listOf(it[1], it[3]) }.let { (it.min() + it.max()) / 2 }
    val fresh = LineShow()
    var last = .0
    for (i in 1..110) {
        val part = i / 110.0
        val before = fresh.seen.switches
        fresh.draw(part)
        val now = fresh.seen.length / all
        // A strip that comes as a whole is a tenth of the line and more.
        check(abs(now - part) < .012 && now - last < .02) { "at $part there is $now of the line, before it was $last" }
        check(i == 110 || fresh.seen.switches - before <= 3) { "too many strips at once" }
        last = now
        val ends = fresh.seen.ends().flatMap { listOf(it[0] to it[1], it[2] to it[3]) }
        if (part < .3) check(ends.all { it.first < left + .35 * (right - left) + .02 }) { "it does not begin on the left" }
        // One piece: each end but two lies on another one.
        val free = ends.withIndex().count { (k, e) -> ends.withIndex().none { (j, o) -> j / 2 != k / 2 && hypot(e.first - o.first, e.second - o.second) < .0006 } }
        check(free <= 2) { "the line has gaps: $free ends at $part" }
        if (part < .06) check(ends.all { abs(it.second - middle) < .02 }) { "it does not begin at half of the height" }
    }
    // The point that runs around it goes the same way.
    val a = fresh.line.along(.0)
    check(abs(a[0] - left) < .004 && abs(a[1] - middle) < .004) { "along() begins at ${a.toList()}, not at $left, $middle" }
    check(fresh.line.along(.25)[1] > middle && fresh.line.along(.75)[1] < middle && fresh.line.along(.5)[0] > .6 * right)
    for (k in 0..99) {
        val p = fresh.line.along(k / 100.0)
        val q = fresh.line.along((k + 1) / 100.0 % 1.0)
        check(hypot(p[0] - q[0], p[1] - q[1]) < .012) { "along() leaps at $k" }
    }
}

/** A better distance or a small turn moves what has moved. The line is never laid again as a whole, and nothing blinks. */
private fun refined() {
    for (drawn in listOf(.45, 1.0)) {
        val show = LineShow()
        show.draw(drawn)
        val seen = show.seen
        val edges = seen.on.count { it }
        val on = seen.on.copyOf()
        var before = seen.moves
        var blinks = seen.switches
        // Closer and farther by up to 3 cm, picture by picture.
        val random = Random(5)
        val base = show.pose
        repeat(200) {
            show.pose = Move(base.r, add(base.p, vec(.0, .0, .06 * (random.nextDouble() - .5))))
            show.draw(drawn)
        }
        check(seen.moves - before <= 600 && seen.switches - blinks <= 12) {
            "${seen.moves - before} moves and ${seen.switches - blinks} switches for 200 better distances of a line with $edges edges"
        }
        // The user steps aside: the strips follow by less than a pixel at a time.
        before = seen.moves
        blinks = seen.switches
        var last = seen.ends()
        var largest = .0
        for (i in 1..180) {
            show.draw(drawn, vec(.15 * sin(i / 180.0 * PI / 2), .0, .0))
            val now = seen.ends()
            for (e in now) for (k in 0..4) {
                val x = e[0] + (e[2] - e[0]) * k / 4
                val y = e[1] + (e[3] - e[1]) * k / 4
                largest = max(largest, last.minOf { it.away(x, y) })
            }
            last = now
        }
        check(seen.switches - blinks <= 26) { "${seen.switches - blinks} switches while the user steps aside" }
        // A millimetre is one pixel of the headset at this distance.
        check(largest < .0015) { "the line leaps by $largest m" }
        check(drawn < 1 || seen.on.indices.count { on[it] } > 6)
    }
    // A corner may be the leftmost one now and another one in a moment. The beginning of the line stays.
    val square = Shape("box", doubleArrayOf(-.04, -.04, .0, .04, -.04, .0, .04, .04, .0, -.04, .04, .0))
    val show = LineShow(square, Move(Move.NONE.r, vec(.0, .0, -2.0)))
    var last: Pair<Double, Double>? = null
    for (i in -20..20) {
        show.pose = Move(rot(.0, .0, .0008 * i), vec(.0, .0, -2.0))
        show.draw(.2)
        val p = show.line.along(.0)
        last?.let { check(hypot(p[0] - it.first, p[1] - it.second) < .001) { "the line begins somewhere else" } }
        last = p[0] to p[1]
    }
    // No station: no strip.
    show.line.draw(Silhouette(4), null, Move.NONE, Move.NONE, 2.0, .0)
    check(show.seen.on.none { it })
}

/** A better place of the station: the line and the ring go there without a jolt. */
private fun followed() {
    val base = vec(.4, 1.9, -2.4)
    val random = Random(7)
    val shape = Shape("box", DoubleArray(0))
    var goal = Move(Move.NONE.r, base)
    var toward = goal
    var at = goal
    var speed = vec(.0, .0, .0)
    var jolt = .0
    for (i in 1..900) {
        if (i % 9 == 0) goal = Move(Move.NONE.r, add(base, DoubleArray(3) { .012 * (random.nextDouble() - .5) }))
        val p = Picture(Move.NONE, listOf(Target(goal, .4, true, shape)), stage = Move.NONE)
        toward = p.revised(p.targets[0], toward, true, 1 / EYES)
        val next = at.toward(toward, soft(1 / EYES, BETTER))
        val now = DoubleArray(3) { (next.p[it] - at.p[it]) * EYES }
        jolt = max(jolt, norm(sub(now, speed)))
        speed = now
        at = next
    }
    // A step of 12 mm in one stage of 85 ms would change the speed by 140 mm/s in one picture.
    check(jolt < .045) { "the station is jolted by ${jolt * 1000} mm/s" }
}

internal fun lineChecks() {
    evenPace()
    growing()
    refined()
    followed()
}
