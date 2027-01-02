package io.github.haor.overlap

import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Shape
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.Way
import io.github.haor.overlap.core.add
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
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

fun main() {
    cameraPolicyChecks()
    fitStateChecks()
    sweepArchiveChecks()
    captureStateChecks()
    returnSearchChecks()
    installTimeouts()
    placement()
    finishBar()
    roomPicture()
    clearHeadset()
    liftedRoom()
    lensRevision()
    leading()
    ringLook()
    waitingRoomChecks()
    println("Logic checks passed")
}

private fun expect(actual: Any?, expected: Any?) {
    check(actual == expected) { "Expected $expected, got $actual" }
}

private fun installTimeouts() {
    val waiting = InstallWait(0)
    expect(waiting.decide(29999) { error("queried too soon") }, InstallWait.Decision.WAIT)
    expect(waiting.decide(500, measure = true) { true }, InstallWait.Decision.ABANDON)
    expect(waiting.decide(30000) { false }, InstallWait.Decision.ABANDON)
    expect(waiting.decide(30000) { null }, InstallWait.Decision.RELEASE)
    val confirm = InstallWait(0)
    confirm.presented(1000)
    confirm.focus(1200, true)
    expect(confirm.decide(32000) { false }, InstallWait.Decision.WAIT)
    confirm.focus(34000, false)
    confirm.focus(36000, true)
    expect(confirm.decide(39999) { false }, InstallWait.Decision.WAIT)
    expect(confirm.decide(39999, measure = true) { false }, InstallWait.Decision.ABANDON)
    expect(confirm.decide(40000) { true }, InstallWait.Decision.WAIT)
    expect(confirm.decide(40000, measure = true) { true }, InstallWait.Decision.WAIT)
    expect(confirm.decide(40000) { false }, InstallWait.Decision.ABANDON)
    confirm.focus(41000, false)
    expect(confirm.decide(42000) { false }, InstallWait.Decision.WAIT)
    expect(confirm.decide(181000) { false }, InstallWait.Decision.ABANDON)
    expect(confirm.decide(181000) { true }, InstallWait.Decision.WAIT)
    expect(confirm.decide(481000) { true }, InstallWait.Decision.RELEASE)
}

private fun placement() {
    val head = Move.NONE
    // 26 by 11 degrees
    val card = CardSize.measured(741f, 254f, .001f)
    val plain = Picture(head, emptyList())
    fun place(
        p: Picture = plain,
        old: Placement = Placement(),
        dt: Double = .015,
    ) = placeCard(p, dt, Level(p.head), card, old, animate = true)
    fun station(x: Double, y: Double) =
        Target(Move(head.r, vec(x, y, -2.0)), .5, true, Shape("box", DoubleArray(0)))
    fun Placement.center() = checkNotNull(at).p
    val first = place()
    check(first.center().contentEquals(vec(.0, -.09 * 1.25, -1.25)))
    val down = place(Picture(head, emptyList(), Way.DOWN))
    check(down.center()[1] > 0)
    val hands = place(Picture(head, emptyList(), one = true, devices = emptyList()))
    check(hands.center()[1] > down.center()[1])
    val middle = Picture(head, listOf(station(.0, .0)))
    val under = place(middle)
    check(under.center()[1] / 1.25 + card.halfHeight <= -.10)
    val blocked = Picture(head, listOf(station(.0, -.24), station(.0, .24)))
    val beside = place(blocked)
    check(beside.side == 1 && beside.center()[0] > 0 && beside.scale < card.scale)
    val pause = place(plain, under, dt = .1)
    check(pause.center().contentEquals(first.center()))
    val tilt = Picture(Move(rot(.0, .0, .5), head.p), emptyList())
    check(abs(checkNotNull(place(tilt).at).r[3]) < 1e-12)
    val ceiling = Move(rot(Math.PI / 2, .0, .0), head.p)
    check(Level(ceiling).roll == .0)
}

/** With a pair measured, the card must not hide the station that the user looks for. */
private fun finishBar() {
    val shape = Shape("box", DoubleArray(0))
    val eyes = vec(.0, 1.6, .0)
    fun head(yaw: Double, pitch: Double, roll: Double = .0) =
        Move(mm(mm(rot(.0, yaw, .0), rot(pitch, .0, .0)), rot(.0, .0, roll)), eyes)
    val done = listOf(vec(.0, 2.2, -2.5), vec(-2.4, 2.3, .6)).map { Target(Move(Move.NONE.r, it), 1.0, true, shape) }
    // With words of two lines and the button, and what is left of it: six marks and a long language.
    val large = CardSize.measured(348f, 330f, .001f)
    val bar = CardSize.measured(500f, 62f, .001f)
    class Walk {
        var placed = Placement()
        var folded = false

        fun look(at: Move, seconds: Double = .014, kind: CardKind = CardKind.AT_STATION): Placement {
            var left = seconds
            while (left > .0) {
                val now = if (folded && kind == CardKind.AT_STATION) CardKind.LOW else kind
                val size = if (now == CardKind.LOW) bar else large
                val next = now.place(Picture(at, done), .014, Level(at), size, placed, folded, true)
                if (next == null) folded = true else placed = next
                left -= .014
            }
            return placed
        }

        fun middle(at: Move): Double {
            val size = if (folded) bar else large
            val v = tv(Level(at).axes, sub(checkNotNull(placed.at).p, at.p))
            val x = maxOf(.0, abs(v[0] / -v[2]) - size.halfWidth)
            val y = maxOf(.0, abs(v[1] / -v[2]) - size.halfHeight)
            check(v[2] < -.5) { "the card is not in front of the user" }
            return hypot(x, y)
        }
    }
    val station = head(.0, .24)
    val first = Walk()
    val large0 = first.look(station)
    check(!first.folded && large0.atStation && first.middle(station) > .05) { "the card stands below the station" }
    // The user moves a little, and looks down at the button: it stays.
    for ((yaw, pitch) in listOf(.08 to .2, -.08 to .3, .05 to .0, .0 to -.08)) {
        val now = head(yaw, pitch)
        val same = first.look(now) === large0
        val v = tv(Level(now).axes, sub(checkNotNull(large0.at).p, eyes))
        check(same && !first.folded) { "the card leaves at yaw $yaw pitch $pitch: ${v[0] / -v[2]} ${v[1] / -v[2]}" }
    }
    // The user turns away. From there on, only the bar is left, also when they come back.
    first.look(head(.6, .24))
    check(first.folded)
    first.look(station, 3.0)
    check(first.folded)
    // A station at the side can be measured with the eyes alone. The large card must not come up only to go again.
    val near = listOf(Target(done[0].at, .97, true, shape))
    check(largeFits(Picture(station, near)) && !largeFits(Picture(head(.35, .24), near)) && !largeFits(Picture(head(.0, -.4), near)))
    var large1 = 0
    for (yaw in -30..30) for (pitch in -20..30) {
        val at = head(yaw * .02, pitch * .02)
        val walk = Walk()
        walk.look(at)
        if (!largeFits(Picture(at, near))) continue
        large1++
        check(!walk.folded) { "the large card flashes at yaw ${yaw * .02} pitch ${pitch * .02}" }
    }
    check(large1 > 50) { "the large card has hardly a place: $large1" }
    var bars = 0
    for (yaw in -3..3) for (pitch in listOf(-1.2, -.6, -.2, .0, .2, .5, .9, 1.2)) for (roll in listOf(.0, .35, -.35, 1.4)) {
        val at = head(yaw * .9, pitch, roll)
        val walk = Walk()
        walk.look(station)
        walk.look(at, 4.0)
        // Right below the station the large card is still there, and the user looks at it.
        if (!walk.folded) {
            check(yaw == 0 && pitch in -.25..(.3)) { "the large card stays at yaw $yaw pitch $pitch" }
            continue
        }
        bars++
        check(walk.middle(at) >= .14) { "the middle is covered at yaw $yaw pitch $pitch roll $roll" }
        // A nod and a sway of 4 degrees, and the button is still where the user aims.
        val still = walk.placed
        for ((a, b) in listOf(.07 to .0, -.07 to .0, .0 to .07, .0 to -.07))
            check(walk.look(head(yaw * .9 + a, pitch + b, roll), .5) === still) { "the button runs away: yaw $yaw pitch $pitch roll $roll" }
        // Known stations stay visible.
        for (t in done) {
            val v = tv(Level(at).axes, sub(t.at.p, eyes))
            val b = tv(Level(at).axes, sub(checkNotNull(still.at).p, eyes))
            if (-v[2] < .3) continue
            check(abs(v[0] / -v[2] - b[0] / -b[2]) > bar.halfWidth || abs(v[1] / -v[2] - b[1] / -b[2]) > bar.halfHeight) { "the bar covers a station" }
        }
    }
    check(bars > 200) { "only $bars directions" }
    // On its way it does not cross the middle: the user looks down past it, and then up again.
    val walk = Walk()
    walk.look(station)
    walk.look(head(1.2, .0), 3.0)
    for (pitch in listOf(-.7, .5, -.2)) repeat(150) {
        walk.look(head(1.2, pitch))
        if (it > 3) check(walk.middle(head(1.2, pitch)) > .04) { "the bar crosses the middle" }
    }
    // All other words of a measurement: a title alone, a text below it, a picture above it, the question.
    for (height in listOf(130f, 200f, 375f, 420f)) for (yaw in listOf(.0, 1.2, 2.8)) for (pitch in listOf(-.9, -.3, .0, .3, .9)) {
        val size = CardSize.measured(348f, height, .001f)
        var put = Placement()
        fun see(at: Move, targets: List<Target> = done, times: Int = 280) {
            repeat(times) { put = checkNotNull(CardKind.LOW.place(Picture(at, targets), .014, Level(at), size, put, false, true)) }
        }
        fun top(at: Move) = tv(Level(at).axes, sub(checkNotNull(put.at).p, eyes)).let { v -> v[1] / -v[2] + size.halfHeight }
        val at = head(yaw, pitch)
        see(at)
        check(top(at) < -.15) { "words of $height dp reach ${top(at)} at yaw $yaw pitch $pitch" }
        val still = put
        see(head(yaw + .06, pitch - .05), times = 30)
        check(put === still) { "words of $height dp move with a nod" }
        // A box that is no station is right there. The words must not jump for it.
        val v = add(eyes, mv(at.r, vec(.0, -.35, -1.0)))
        see(at, done + Target(Move(Move.NONE.r, v), .0, false), 30)
        check(put === still) { "a wrong box pushes the words" }
    }
    // More words come below the title, and the title stays.
    val short = CardSize.measured(348f, 130f, .001f)
    val long = CardSize.measured(348f, 170f, .001f)
    val here = head(.0, .1)
    val one = checkNotNull(CardKind.LOW.place(Picture(here, emptyList()), .2, Level(here), short, Placement(), false, true))
    val two = checkNotNull(CardKind.LOW.place(Picture(here, emptyList()), .014, Level(here), long, one, false, true))
    fun edge(q: Placement, z: CardSize) = tv(here.r, sub(checkNotNull(q.at).p, eyes)).let { it[1] + z.halfHeight * DEPTH }
    check(abs(edge(one, short) - edge(two, long)) < .002) { "the title moves when a text comes" }
}

/** Between three or more stations the headset, its line to the floor and its name stand apart from all of them. */
private fun clearHeadset() {
    fun room(vararg p: Triple<Double, Double, Double>) = p.map { (x, y, z) -> vec(x, y, z) }
    val corners = room(Triple(-1.8, 2.3, -1.8), Triple(1.7, 2.6, 1.7), Triple(1.5, 1.3, -1.7), Triple(-1.7, 2.1, 1.5))
    val square = room(Triple(-2.0, 2.4, -1.8), Triple(2.0, 2.3, 1.8), Triple(2.0, 2.5, -1.8), Triple(-2.0, 2.2, 1.8))
    val large = square.map { vec(it[0] * 2.25, it[1] + .3, it[2] * 1.95) }
    val six = square.map { vec(it[0] * 1.5, it[1], it[2] * 1.1) } + room(Triple(.0, 2.4, -2.0), Triple(.0, 2.4, 2.0))
    class Room(val name: String, val points: List<DoubleArray>, val dot: Int, val line: Int, val word: Int)
    val rooms =
        listOf(
            Room("three in corners", corners.take(3), 80, 80, 65),
            Room("three high", square.take(3), 105, 80, 70),
            Room("four in corners", corners, 75, 50, 70),
            Room("four high", square, 100, 68, 70),
            Room("four in a hall", large, 120, 100, 80),
            Room("six", six, 40, 28, 25),
        )
    fun seen(plan: Plan, points: List<DoubleArray>, user: DoubleArray): Triple<Float, Float, Float> {
        val me = onScreen(plan.spot(user))
        val dots = points.map { onScreen(plan.spot(it)) }
        val word = listOf(-46, 46).maxOf { x -> dots.minOf { it.toWords(Dot(me.x + x, me.y + 2), 26f) } }
        return Triple(dots.minOf { it.to(me) }, dots.minOf { abs(it.x - me.x) }, word)
    }
    for (r in rooms) for (user in listOf(vec(.0, 1.6, .0), vec(.7, 1.6, .5), vec(-.7, 1.2, .3))) {
        // The window knows the head from the start, or only after the stations.
        for (first in listOf(user, null)) {
            val plan = Plan(r.points, .0, first)
            plan.follow(user)
            val (dot, line, word) = seen(plan, r.points, user)
            check(dot >= r.dot && line >= r.line && word >= r.word) { "${r.name}: the headset is $dot, its line $line, its name $word dp from a station, user ${user.toList()}" }
        }
    }
    val random = Random(3)
    for ((n, least) in listOf(3 to 60, 4 to 45)) repeat(300) {
        val points =
            listOf(-1 to -1, 1 to 1, 1 to -1, -1 to 1).take(n).map { (x, z) ->
                vec(x * random.nextDouble(1.5, 3.5), random.nextDouble(1.4, 2.7), z * random.nextDouble(1.3, 3.0))
            }
        val user = vec(random.nextDouble(-1.0, 1.0), random.nextDouble(1.1, 1.75), random.nextDouble(-1.0, 1.0))
        val plan = Plan(points, .0, user)
        plan.follow(user)
        val dot = seen(plan, points, user).first
        check(dot >= least) { "$n stations: the headset is $dot dp from one, ${points.map { it.toList() }}, user ${user.toList()}" }
    }
}

private fun roomPicture() {
    fun shown(plan: Plan, p: DoubleArray) = onScreen(plan.spot(p))
    val head = vec(.0, 1.6, 1.5)
    // The user faces a wall with a high station on the left and a low one on the right.
    for (flip in listOf(false, true)) {
        val left = vec(-1.5, 2.4, -1.5)
        val right = vec(1.5, .8, -1.5)
        val plan = Plan(if (flip) listOf(right, left) else listOf(left, right), .0, head)
        plan.follow(head)
        check(shown(plan, left).x < shown(plan, right).x) { "left and right as the user sees them" }
        check(shown(plan, left).y < shown(plan, right).y) { "high and low" }
        check(plan.inside(head) && plan.spot(head).z < plan.spot(left).z) { "the user stands in front" }
        check(!plan.inside(vec(.0, 1.6, 30.0)))
        plan.follow(vec(.0, 1.6, 30.0))
        check(plan.view.scale > .3) { "nobody can make the room vanish" }
    }
    // Without a known floor a station near the ground must not look like one below the ceiling.
    val low = Plan(listOf(vec(-1.5, 2.4, -1.5), vec(1.5, .3, -1.5)), Double.NaN, null)
    low.follow(head)
    check(low.spot(vec(1.5, .3, -1.5)).h < .3f) { "a low station stands low" }
    // Four stands, high and low in turn: seen from a wall, two sides of the ring would cross.
    var crossed = 0
    for (turn in 0 until 24) {
        val square =
            listOf(1.0, 2.4, 1.1, 2.35).mapIndexed { i, h ->
                val at = turn * PI / 48 + i * PI / 2
                vec(2.26 * cos(at), h, 2.26 * sin(at))
            }
        val plan = Plan(square, .0, vec(.0, 1.6, .0))
        plan.follow(vec(.0, 1.6, .0))
        val swung = listOf(-SWAY, 0f, SWAY).map { s -> square.map { onScreen(plan.spot(it), sway = s) } }
        if (swung.any { cross(it[0], it[1], it[2], it[3]) || cross(it[1], it[2], it[3], it[0]) }) crossed++
    }
    check(crossed == 0) { "the ring looks crossed from $crossed of 24 sides" }
    val random = Random(5)
    var covered = 0
    val inLine = IntArray(5)
    fun near(x: Double, by: Double) = x + random.nextDouble(-by, by)
    for (n in 1..4) repeat(400) {
        val wide = random.nextDouble(1.2, 3.5)
        val deep = random.nextDouble(1.0, 3.0)
        val points =
            listOf(-1 to -1, 1 to 1, 1 to -1, -1 to 1).take(n).map { (x, z) ->
                vec(near(x * wide, .4), random.nextDouble(.1, 2.8), near(z * deep, .4))
            }
        val user = vec(near(.0, 1.0), 1.6, near(.0, 1.0))
        val plan = Plan(points, .0, user)
        plan.follow(user)
        val late = Plan(points, .0, null)
        late.follow(user)
        expect(shown(late, points[0]).x, shown(plan, points[0]).x)
        val spots = points.map { plan.spot(it) }
        val dots = spots.map { onScreen(it) }
        for (i in points.indices) for (j in 0 until i) {
            val (a, b) = spots[i] to spots[j]
            val far = hypot(hypot(a.x - b.x, a.z - b.z), a.h - b.h) / plan.view.scale
            val real = points[i].zip(points[j]) { p, q -> p - q }.let { (x, y, z) -> hypot(hypot(x, y), z) }
            check(abs(far - real) < 1e-3) { "one scale for all, $far for $real m" }
            check(dots[i].to(dots[j]) > 30) { "station $i hides station $j" }
        }
        check(dots.all { abs(it.x) < 238 && it.y > -140 })
        if (dots.any { abs(it.x - shown(plan, user).x) < 14 }) inLine[n]++
        if (n > 2) for (one in listOf(plan, late)) for (l in one.lines) {
            val space = shown(one, points[l.a]).to(shown(one, points[l.b])) / (l.late.size + 1)
            // The picture shrinks when the user stands far outside.
            check(space > 2.5 && l.late.all { it in 0f..1f }) { "the points $space dp apart look like a solid line" }
        }
        // Only the line between two stations has a distance.
        val (a, b) = plan.pair ?: return@repeat
        val v = plan.view
        val words =
            Dot(
                dots[a].x + (dots[b].x - dots[a].x) * v.part + v.dx,
                dots[a].y + (dots[b].y - dots[a].y) * v.part + v.dy,
            )
        check(dots.all { it.toWords(words) > 12 }) { "a station hides the distance" }
        for (one in listOf(plan, late)) {
            val ends = listOf(a, b).map { shown(one, points[it]) }
            fun on(k: Float) =
                Dot(ends[0].x + (ends[1].x - ends[0].x) * k, ends[0].y + (ends[1].y - ends[0].y) * k)
            val middle = on(one.view.part).let { Dot(it.x + one.view.dx, it.y + one.view.dy) }
            val gap = (0..30).minOf { on(it / 30f).toWords(middle) }
            check(gap > 3) { "the line crosses the distance: $gap, late ${one === late}, $n stations" }
        }
        if (shown(plan, user).toWords(words) < 8) covered++
    }
    // In a small, crowded picture there may be no free place left.
    check(covered < 12) { "the user stands on the distance in $covered of 400 rooms" }
    check(inLine.max() < 20) { "the user stands in line with a station: ${inLine.toList()} of 400 rooms" }
}

/** The picture of the room stands in the middle of its page, for each room and wherever the user is. */
private fun liftedRoom() {
    fun turned(p: DoubleArray, by: Double) =
        vec(p[0] * cos(by) - p[2] * sin(by) + 3, p[1] - .4, p[0] * sin(by) + p[2] * cos(by) - 2)
    fun room(wide: Double, deep: Double, vararg high: Double) =
        listOf(-1.0 to -1.0, 1.0 to 1.0, 1.0 to -1.0, -1.0 to 1.0, .0 to -1.0, .0 to 1.0).zip(high.toList()) { (x, z), h ->
            vec(x * wide / 2, h, z * deep / 2)
        }
    val rooms =
        listOf(
            room(3.5, 3.5, 2.3, 2.6),
            room(2.0, 1.6, 2.2, 2.1),
            room(8.0, 6.0, 2.6, 2.4),
            room(4.0, 3.0, .7, 1.1),
            room(4.0, 4.0, 2.4, 2.3, 2.5),
            room(4.0, 3.5, 2.4, 2.3, 2.5, 2.2),
            room(9.0, 7.0, 2.7, 2.6, 2.7, 2.6),
            room(6.0, 4.0, 2.4, 2.3, 2.5, 2.2, 2.4, 2.4),
        )
    for (points in rooms) for (user in listOf(vec(.0, 1.6, .0), vec(.6, 1.6, .5), vec(-.7, 1.2, .3))) {
        val plan = Plan(points, .0, user)
        plan.follow(user)
        val dots = points.map { onScreen(plan.spot(it)) }
        val v = plan.view
        val words = plan.pair?.let { (a, b) -> dots[a].y + (dots[b].y - dots[a].y) * v.part + v.dy - 8.5f }
        val top = HORIZON - plan.lift + minOf(dots.minOf { it.y } - LIGHT, words ?: 999f)
        val foot = HORIZON - plan.lift + GROUND
        val name = "${points.size} stations, ${points[0].toList()}, user ${user.toList()}"
        // Beside two stations as low as a table, the words about the distance make room for the user. In
        // a room with more of them, a view that shows the headset well can be a little higher or lower.
        val near = if (points.size > 2) 12 else if (points.all { it[1] > 1.5 }) 4 else 20
        check(abs(top - (2 * HALF - foot)) <= near) { "$top above and ${2 * HALF - foot} below: $name" }
        check(top > 20 && HORIZON - plan.lift + onScreen(plan.spot(user)).y > 20) { "out of the page: $name" }
        // Nothing moves up or down when the user walks.
        val still = plan.lift
        for (to in listOf(vec(1.0, 1.7, -1.0), vec(-6.0, 1.0, 5.0))) plan.follow(to)
        expect(plan.lift, still)
        // The search knows the same room from another day, turned and in another place.
        for (by in listOf(.3, 1.9, 4.0)) {
            val before = Plan(points.map { turned(it, by) }, -.4, null)
            check(abs(before.lift - still) < 1) { "the floor jumps by ${before.lift - still} after the search: $name" }
        }
    }
    // One station: the picture is wider the farther the user is away.
    val one = Plan(listOf(vec(.0, 2.4, -1.5)), .0, vec(.0, 1.6, 1.5))
    one.follow(vec(.0, 1.6, 1.5))
    val top = HORIZON - one.lift + onScreen(one.spot(vec(.0, 2.4, -1.5))).y - LIGHT
    check(abs(top - (2 * HALF - HORIZON + one.lift - GROUND)) < 4) { "one station: $top" }
    val still = one.lift
    one.follow(vec(2.0, 1.6, 3.0))
    expect(one.lift, still)
}

/** The light leads the way that a head turns, and its end stays in the view. */
private fun leading() {
    val eyes = vec(.0, 1.6, .0)
    fun head(yaw: Double, pitch: Double = .0) = Move(mm(rot(.0, yaw, .0), rot(pitch, .0, .0)), eyes)
    fun ends(head: Move, station: DoubleArray, lead: Lead = Lead()): Pair<Double, Double> {
        val path = checkNotNull(lead.path(head, station))
        val to = sub(station, eyes)
        check(norm(sub(path.at(path.whole), mul(to, 1 / norm(to)))) < 1e-9) { "misses the station" }
        val v = tv(head.r, path.at(path.end))
        val x = atan2(v[0], -v[2])
        val y = asin(v[1])
        check(abs(x) < Math.toRadians(27.0) && abs(y) < Math.toRadians(21.0)) { "the end is out of view: $x $y" }
        check(hypot(x, y) > Math.toRadians(15.0)) { "the way is too short to be seen" }
        return x to y
    }
    val right = ends(head(.0), vec(3.0, 2.2, .2))
    check(right.first > .3 && abs(right.second) < .1)
    val above = ends(head(.0), vec(.1, 3.6, -1.2))
    check(above.second > .25 && abs(above.first) < .1)
    // High on the wall behind the user: a turn to one side, not over the ceiling.
    for (pitch in listOf(-.3, .0, .3)) {
        val behind = ends(head(.0, pitch), vec(.4, 2.5, 2.6))
        check(behind.first > .3 && abs(behind.second) < behind.first) { "over the ceiling: $behind" }
    }
    // Straight behind, a small sway must not send the light to the other side.
    val lead = Lead()
    val sides = (0..40).map { ends(head(.12 * sin(it * .5)), vec(.0, 2.3, 2.4), lead).first > 0 }
    check(sides.distinct().size == 1) { "it jumps from side to side" }
}

private fun lensRevision() {
    val shape = Shape("box", DoubleArray(0))
    val old = Move(Move.NONE.r, vec(.0, 1.6, -2.5))
    val revised = Move(rot(.0, .05, .0), vec(.019, 1.61, -2.54))
    val stage = Move(rot(.0, .3, .0), vec(.0, -.02, .0))
    val target = Target(stage * revised, 1.0, true, shape)
    val picture = Picture(Move.NONE, listOf(target), stage = stage).with(stage)
    val shift = checkNotNull(picture.changeFrom(Move.NONE))
    check(picture.changeFrom(stage) == null)
    // Project onto the station plane. A change of depth alone has no lateral jump.
    fun screen(at: Move): DoubleArray {
        val v = stage.back().at(at.p)
        return vec(-2.5 * v[0] / v[2], -2.5 * (v[1] - 1.6) / v[2], .0)
    }
    var shown = shift * old
    check(norm(sub(shown.p, stage.at(old.p))) < 1e-9)
    for (i in 1..36) {
        val next = picture.revised(target, shown, true, 1.0 / 72)
        check(norm(sub(screen(next), screen(shown))) < .004)
        check(norm(sub(next.p, target.at.p)) < norm(sub(shown.p, target.at.p)))
        check(norm(sub(next.r, target.at.r)) < norm(sub(shown.r, target.at.r)))
        shown = next
    }
    check(norm(sub(shown.p, target.at.p)) < .0002)
    check(picture.revised(target, null, false, .01) === target.at)
}
