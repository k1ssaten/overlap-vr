package io.github.haor.overlap.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random

private const val DEG = PI / 180
private val HEAD = vec(0.0, 1.6, 0.0)
private val NONE = Move.NONE.r

internal val keepChecks =
    listOf(
        ::nothingHappens,
        ::driftAroundOneMount,
        ::oneStationDuringPlay,
        ::oneBiasedOutline,
        ::unreferencedOutline,
        ::longGame,
        ::continuousTracking,
        ::trackingAfterRecovery,
        ::pushedAgainstTheWalls,
        ::lateWalls,
        ::movingScenery,
        ::unexpectedTurn,
        ::hiddenDuringTurn,
        ::turnWithSparseWalls,
        ::smallShift,
        ::toAndFro,
        ::smallDrift,
        ::initialError,
        ::refineAfterRecall,
        ::otherAfterRecall,
        ::roughAfterRecall,
        ::pushAfterRecall,
        ::unconfirmedPlacement,
        ::bothSlip,
        ::afterAGap,
        ::afterSleep,
        ::unmovedAfterAGap,
        ::slightTurnAfterAGap,
        ::pushOrSlip,
        ::waitForAnotherCentre,
        ::aWrongLook,
        ::aPush,
        ::gone,
        ::covered,
        ::smoothHead,
        ::wildHead,
        ::leaps,
        ::twoLeaps,
        ::halfATurn,
        ::sameHandInAnotherFrame,
        ::darkness,
        ::emptyAfterGap,
        ::secondInPassing,
        ::hiddenMount,
        ::glances,
    )

private fun stations() =
    listOf(vec(-1.8, 2.4, -1.5), vec(1.7, 2.3, 1.6)).map {
        Move(mm(facing(it, vec(0.0, 1.2, 0.0)).r, rot(-.02, 0.0, .01)), it)
    }

private fun known(seen: List<Int> = listOf(0, 1)) =
    Known(
        Rig(DoubleArray(33), 1.0, image = ImageSize.PICO),
        Shape("", DoubleArray(3)),
        stations(),
        DoubleArray(2),
        0.0,
        seen,
    )

/** Turned about the head, then shifted. */
private fun slip(degrees: Double, x: Double, y: Double, z: Double): Move {
    val r = rot(0.0, degrees * DEG, 0.0)
    return Move(r, sub(add(HEAD, vec(x, y, z)), mv(r, HEAD)))
}

/** Somebody who sees some stations whenever a look is due. */
private class Player(val keep: DriftTracker, seed: Int) {
    val g = java.util.Random(seed.toLong())
    var t = 0.0
    val words = ArrayList<DriftTracker.Word>()
    /** Moves the room, and then single stations. */
    var world = Move.NONE
    var pushed = List(2) { DoubleArray(3) }

    fun look(vararg k: Int, off: DoubleArray = DoubleArray(3)): DriftTracker.Word {
        t = maxOf(t + 1, keep.next)
        val eye = world.at(HEAD)
        val all =
            k.flatMap { i ->
                List(3) {
                    val at = add(add(world.at(add(stations()[i].p, pushed[i])), off), noise(.002))
                    val turn = turnOf(world.r)[1] + g.nextGaussian() * .4 * DEG
                    val body = keep.body(i)
                    val start = turnOf(mm(body.r, back(stations()[i].r)))[1]
                    val far = angle(sub(at, eye), sub(body.p, eye)) * DEG > keep.reach
                    val blur = if (far) Double.POSITIVE_INFINITY else .2
                    Glimpse(i, eye, .1, at, body.r, turn - start, blur)
                }
            }
        return keep.take(t, all, eye).also { words += it }
    }

    private fun noise(s: Double) = DoubleArray(3) { g.nextGaussian() * s }

    private fun back(r: DoubleArray) =
        doubleArrayOf(r[0], r[3], r[6], r[1], r[4], r[7], r[2], r[5], r[8])

    /** How far hands and hip are from where they should be, the largest, m. */
    fun off() =
        listOf(vec(.5, -.4, 0.0), vec(-.5, -.4, 0.0), vec(0.0, -.7, .3)).maxOf {
            norm(sub(keep.move.at(add(HEAD, it)), world.at(add(HEAD, it))))
        }
}

private fun player(seed: Int = 1, seen: List<Int> = listOf(0, 1)) =
    Player(DriftTracker(known(seen), 0.0, HEAD), seed)

/** The room turns about a visible station. The outline cannot resolve the small change. */
private fun driftAroundOneMount() {
    val p = player()
    val fixed = stations()[0]
    fun look(turn: Double) {
        val r = rot(.0, turn, .0)
        p.world = Move(r, sub(fixed.p, mv(r, fixed.p)))
        p.t = p.keep.next
        val eye = p.world.at(HEAD)
        val burst = List(3) { Glimpse(0, eye, .1, fixed.p, fixed.r, .0, .2) }
        val back = Backing(turn, fixed.p, 80, .2 * DEG, .012)
        p.keep.take(p.t, burst, eye, 0 to back)
    }
    for (i in 1..30) look(i * .04 * DEG)
    check(!p.keep.lost && p.off() < .012) { "the room turned around the station: ${p.off()}" }
    repeat(20) { look(1.2 * DEG) }
    check(p.off() < .006) { "a long look at the same station: ${p.off()}" }
}

/** The last pair is old. Only the more distant station comes into view during play. */
private fun oneStationDuringPlay() {
    val base = known()
    val survey = Known(base.rig, base.shape, base.bodies, base.fat, .0, handSpread = .017)
    val head = add(HEAD, vec(-.6, .0, -.6))
    val keep = DriftTracker(survey, .0, head)
    fun look(t: Double, k: Int, yaw: Double = .0): DriftTracker.Word {
        val body = survey.bodies[k]
        val seen = List(3) { Glimpse(k, head, .1, body.p, body.r, yaw, .2) }
        return keep.take(t, seen, head)
    }

    check(keep.unseen.isEmpty()) { "all were just measured" }
    // Missed pictures do not count as looks. The outline has a small fixed bias.
    val bias = -.4 * DEG
    for (t in listOf(540.0, 610.0, 720.0, 800.0, 846.0, 912.0)) {
        if (t == 610.0 || t == 720.0) {
            check(keep.take(t, emptyList(), head) == DriftTracker.Word.NOTHING)
            continue
        }
        val before = keep.error(t, head)
        check(look(t, 1, bias) == DriftTracker.Word.SAME)
        val after = keep.estimate(t, head)
        check(!after.uncertain && after.sd <= before) {
            "steady look at $t: $before -> ${after.sd}"
        }
    }
    // The same centre, but a slow turn. Its absolute reading stays small because of the bias.
    for (i in 1..10) {
        val t = 912.0 + i * 40
        if (keep.wants(1, t)) look(t, 1, bias + i * .1 * DEG)
    }
    check(keep.estimate(1312.0, head).uncertain)
    check(!keep.wants(1, 1392.0) && keep.wants(0, 1315.0))
    check(keep.unseen == listOf(0)) { "the station to look at: ${keep.unseen}" }
    // The other centre rules out the apparent turn in one look.
    check(look(1315.0, 0) == DriftTracker.Word.SAME)
    check(!keep.estimate(1315.0, head).uncertain)
    check(keep.wants(1, keep.next))
    check(0 !in keep.unseen) { "it has just been seen" }
    // After a gap all are equally unknown: any station helps.
    keep.hurry(1400.0)
    check(keep.unseen.isEmpty())
}

/** The outline has a fixed bias, but the change in its angle is visible without the walls. */
private fun oneBiasedOutline() {
    for (bias in listOf(-.8, .8)) {
        val p = player()
        val body = stations()[0]
        for (i in -5..65) {
            val turn = i.coerceIn(0, 40) * .04 * DEG
            val r = rot(.0, turn, .0)
            p.world = Move(r, sub(body.p, mv(r, body.p)))
            p.t = p.keep.next
            val eye = p.world.at(HEAD)
            val burst = List(3) { Glimpse(0, eye, .1, body.p, body.r, turn + bias * DEG, .2) }
            val back = if (i < 0) 0 to Backing(.0, body.p, 80, .2 * DEG, .012) else null
            p.keep.take(p.t, burst, eye, back)
            check(!p.keep.lost && (p.off() < .05 || p.keep.error(p.t, eye) >= .05)) {
                "a hidden wall left the hand ${p.off()} m off"
            }
        }
        check(p.keep.move.p.contentEquals(Move.NONE.p) && p.keep.turn == .0)
        check(p.keep.estimate(p.t, p.world.at(HEAD)).uncertain)
        repeat(3) { p.look(1) }
        check(p.off() < .02) { "fixed outline bias $bias, hand error ${p.off()}" }
    }
}

/** Recorded times and burst sizes. The outline biases are synthetic. */
private fun longGame() {
    val base = known()
    val survey = Known(base.rig, base.shape, base.bodies, base.fat, .0, handSpread = .017)
    val keep = DriftTracker(survey, .0, HEAD)
    val b = survey.bodies[1]
    fun burst(t: Int, yaw: Double) {
        val n = if (t == 542 || t == 845 || t == 1584) 2 else 3
        val pictures = List(n) { Glimpse(1, HEAD, .1, b.p, b.r, yaw * DEG, .2) }
        check(keep.take(t.toDouble(), pictures, HEAD) != DriftTracker.Word.SLIPPED) {
            "a lone outline turned the room at $t s"
        }
    }
    for (t in listOf(542, 799, 845, 911, 1454, 1584)) burst(t, -1.1)
    for (t in listOf(2994, 3117, 3216, 4398, 4468, 4986)) burst(t, -.3)
    for (t in listOf(5526, 5583, 5625, 5676)) burst(t, -1.2)
    check(keep.move.p.contentEquals(Move.NONE.p) && keep.turn == .0)
    check(keep.wants(0, 5680.0))
}

/** Missing a photograph must not age the room faster than never looking. */
private fun continuousTracking() {
    val base = known()
    for (count in listOf(1, 3, 4)) {
        val bodies = List(count) { Move(NONE, vec(it * 1.5, 2.1, -2.3)) }
        val survey = Known(base.rig, base.shape, bodies, DoubleArray(count), .0, handSpread = .017)
        val poses = Pause()
        poses.pose(.0)
        poses.watched()
        val missed = DriftTracker(survey, .0, HEAD, tracking = poses)
        val quiet = DriftTracker(survey, .0, HEAD)
        val dark = DriftTracker(survey, .0, HEAD)
        dark.interrupted()
        val jumped = DriftTracker(survey, .0, HEAD)
        jumped.leap(.0, Move.NONE)
        for (i in 1..36000) {
            val t = i / 10.0
            poses.pose(t)
            if (i % 800 != 0) continue
            for (k in listOf(missed, dark, jumped)) k.take(t, emptyList(), HEAD)
            check(abs(missed.error(t, HEAD) - quiet.error(t, HEAD)) < 1e-9)
        }
        check(!missed.estimate(3600.0, HEAD).uncertain)
        check(dark.estimate(3600.0, HEAD).uncertain && jumped.estimate(3600.0, HEAD).uncertain)
        // A fresh pose alone cannot clear a relocation or a failed map comparison.
        poses.pose(3600.1, relocated = true)
        check(!poses.current(3600.1))
        poses.pose(3600.2, map = Pause.Comparison(true, .0, .0))
        check(poses.current(3600.2) && !poses.current(3601.0))
        poses.pose(3600.3, map = Pause.Comparison(false, .0, .0))
        check(!poses.current(3600.3))
        val b = bodies.first()
        repeat(8) { i ->
            val t = 3650.0 + i * 40
            val turn = .25 * i * DEG
            val seen = List(3) { Glimpse(0, HEAD, .1, b.p, b.r, turn, .2) }
            check(quiet.take(t, seen, HEAD) != DriftTracker.Word.SLIPPED)
        }
        check(quiet.estimate(3930.0, HEAD).uncertain) { "a late turn went unnoticed" }
    }
}

/** A new direction reference can end the extra drift allowance, even after a long game. */
private fun trackingAfterRecovery() {
    val base = known()
    val survey = Known(base.rig, base.shape, base.bodies, base.fat, .0, handSpread = .017)
    fun fresh() = TrackedFit(Unit, survey, .0, HEAD)
    fun TrackedFit<Unit>.look(t: Double, wall: Boolean, k: Int = 1) {
        val b = survey.bodies[k]
        val seen = List(3) { Glimpse(k, HEAD, .1, b.p, b.r, .0, .2) }
        val room = if (wall) k to Backing(.0, b.p, 80, .2 * DEG, .012) else null
        check(glance(t, seen, HEAD, room, survey).word == DriftTracker.Word.SAME)
    }
    // Compare the same placement with and without continuous tracking.
    fun TrackedFit<Unit>.forecast(t: Double, bounded: Boolean) {
        val sd = keep.error(t + 600, HEAD)
        keep.interrupted()
        val extra = keep.error(t + 600, HEAD) - sd
        check(if (bounded) extra > .001 else abs(extra) < 1e-9) { "at $t: $sd + $extra" }
    }
    fun wake() =
        fresh().apply {
            look(540.0, true)
            check(resume(survey, 604.0, HEAD))
        }
    val carried = wake()
    carried.unmoved(605.0, 1)
    carried.look(610.0, false)
    carried.look(640.0, false)
    carried.forecast(640.0, false)
    val awake = wake()
    awake.look(610.0, true)
    awake.look(640.0, true)
    awake.forecast(640.0, true)

    // Neither the previous background nor the previous centre can cross the interruption.
    val dark = fresh()
    dark.look(5.0, true, 0)
    dark.keep.interrupted()
    dark.look(10.0, true)
    dark.forecast(10.0, false)
    val jumped = fresh()
    jumped.look(5.0, true, 0)
    jumped.keep.leap(6.0, Move.NONE)
    jumped.look(10.0, false)
    jumped.forecast(10.0, false)
    val paired = fresh()
    paired.keep.leap(6.0, Move.NONE)
    paired.look(15.0, false)
    paired.look(20.0, false, 0)
    paired.forecast(20.0, true)

    fun reopen(sd: Double): TrackedFit<Unit> {
        val way = Recall.Way(Move.NONE, listOf(1), Recall.Spread(.017, sd), .0)
        val result = Recall.Result(listOf(way), exact = true)
        return TrackedFit(Unit, Recall(survey).placed(result), .0, HEAD, result)
    }
    val exact = reopen(.011)
    exact.look(30.0, false)
    exact.forecast(30.0, true)
    val broad = reopen(.04)
    broad.look(30.0, true)
    broad.look(70.0, true)
    broad.forecast(70.0, false)
}

/** A changing view of the housing alone cannot overturn an otherwise precise survey. */
private fun unreferencedOutline() {
    val p = player()
    val body = stations()[0]
    repeat(80) { i ->
        p.t = p.keep.next
        val turn = .8 * DEG * kotlin.math.sin(i * .12)
        val burst = List(3) { Glimpse(0, HEAD, .1, body.p, body.r, turn, .2) }
        p.keep.take(p.t, burst, HEAD)
        check(p.off() < .005 && !p.keep.lost)
    }
}

private fun pushedAgainstTheWalls() {
    val p = player()
    val body = stations()[0]
    fun seen(by: DoubleArray): DriftTracker.Word {
        p.t = p.keep.next
        val burst = List(3) { Glimpse(0, HEAD, .1, add(body.p, by), body.r, .0, .2) }
        val back = Backing(.0, body.p, 80, .2 * DEG, .012)
        return p.keep.take(p.t, burst, HEAD, 0 to back)
    }
    val moved = vec(-.06, .0, .06)
    check(seen(moved) == DriftTracker.Word.DOUBT && !p.keep.lost)
    check(seen(DoubleArray(3)) == DriftTracker.Word.SAME) { "one bad outline is not a push" }
    check(seen(moved) == DriftTracker.Word.DOUBT)
    check(seen(moved) == DriftTracker.Word.PUSHED && p.keep.lost && p.off() < .001)
}

/** An intermittent view of a wall can contradict an earlier, provisional correction. */
private fun lateWalls() {
    val p = player()
    val body = stations()[0]
    val at = add(body.p, vec(-.06, .0, .06))
    val burst = List(3) { Glimpse(0, HEAD, .1, at, body.r, .0, .2) }
    val wall = Backing(.0, body.p, 80, .2 * DEG, .012)
    val words =
        List(6) { i ->
            p.t = p.keep.next
            p.keep.take(p.t, burst, HEAD, if (i % 3 == 2) 0 to wall else null).also {
                check(p.keep.error(p.t, HEAD) >= .05 || p.off() < .05) {
                    "second explanation lost at $i"
                }
            }
        }
    check(DriftTracker.Word.PUSHED in words && p.off() < .005) { "background arrived late: $words" }
}

/** The furniture can move while the station and the headset stand still. */
private fun movingScenery() {
    val body = stations()[0]
    for (axis in 0..2) {
        val yaw = if (axis == 0) 2 * DEG else .0
        val p = player()
        val burst = List(3) { Glimpse(0, HEAD, .1, body.p, body.r, .0, .2) }
        repeat(40) { i ->
            val at =
                when {
                    i < 3 || axis == 0 -> body.p
                    axis == 1 -> add(body.p, vec(.06, .0, -.06))
                    else -> add(body.p, unit(sub(body.p, HEAD)), .09)
                }
            val wall = Backing(if (i < 3) .0 else yaw, at, 80, .2 * DEG, .012)
            p.t = p.keep.next
            p.keep.take(p.t, burst, HEAD, 0 to wall)
            check(!p.keep.lost && p.off() < .005) { "the scenery moved the hand: ${p.off()}" }
        }
    }
}

/** A change can already matter at the hand while it still fits the yaw noise of one look. */
private fun unexpectedTurn() {
    val p = player()
    val fixed = stations()[0]
    fun see(turn: Double, measured: Double = turn) {
        val r = rot(.0, turn, .0)
        p.world = Move(r, sub(fixed.p, mv(r, fixed.p)))
        val eye = p.world.at(HEAD)
        p.t = p.keep.next
        val burst = List(3) { Glimpse(0, eye, .1, fixed.p, fixed.r, turn, .2) }
        p.keep.take(p.t, burst, eye, 0 to Backing(measured, fixed.p, 80, .2 * DEG, .012))
    }
    repeat(3) { see(.0) }
    see(1.1 * DEG)
    check(p.off() > .05 && p.keep.error(p.t, p.world.at(HEAD)) >= .05) { "first look trusted" }
    see(1.1 * DEG, .9 * DEG)
    check(p.off() < .01 && !p.keep.lost) { "a weaker second look still supports the turn" }
}

/** Losing the background does not contradict a large turn seen in the previous look. */
private fun hiddenDuringTurn() {
    val p = player()
    val body = stations()[0]
    val turn = 1.75 * DEG
    val r = rot(.0, turn, .0)
    p.world = Move(r, sub(body.p, mv(r, body.p)))
    val eye = p.world.at(HEAD)
    val burst = List(3) { Glimpse(0, eye, .1, body.p, body.r, turn, .2) }
    val wall = Backing(turn, body.p, 80, .2 * DEG, .012)
    check(p.keep.take(15.0, burst, eye, 0 to wall) == DriftTracker.Word.DOUBT)
    repeat(2) {
        val t = 18.0 + it * 10
        p.keep.take(t, burst, eye)
        check(p.keep.error(t, eye) >= .05 && !p.keep.lost) { "a hidden wall cleared the turn" }
    }
    val other = p.world * stations()[1]
    val seen = List(3) { Glimpse(1, eye, .1, other.p, other.r, .0, .2) }
    p.keep.take(30.0, seen, eye, 1 to Backing(turn, other.p, 80, .2 * DEG, .012))
    check(!p.keep.lost && p.off() < .012)
}

/** Two views of the turned room are separated from the other mount by two outlines. */
private fun turnWithSparseWalls() {
    val p = player()
    val turn = 1.75 * DEG
    val fixed = stations()[0].p
    val r = rot(.0, turn, .0)
    p.world = Move(r, sub(fixed, mv(r, fixed)))
    val eye = p.world.at(HEAD)
    fun see(t: Double, k: Int, wall: Boolean) {
        val body = stations()[k]
        val at = p.world.at(body.p)
        val measured = turn - (if (k == 0) .7 else .4) * DEG
        val burst = List(3) { Glimpse(k, eye, .1, at, body.r, measured, .2) }
        val back = if (wall) k to Backing(turn, at, 80, .2 * DEG, .012) else null
        val word = p.keep.take(t, burst, eye, back)
        check(!p.keep.lost) { "a turn became $word at $t" }
    }
    see(20.0, 0, false)
    see(50.0, 0, true)
    see(55.0, 0, true)
    see(80.0, 0, false)
    see(105.0, 1, false)
    see(115.0, 1, true)
    check(p.off() < .012) { "still off by ${p.off()}" }
}

/** A small sideways shift is much clearer at the mount than on the user's side of the room. */
private fun smallShift() {
    for (stays in listOf(false, true)) {
        val p = player()
        val fixed = stations()[0]
        fun see(by: DoubleArray) {
            p.t = p.keep.next
            p.world = Move(NONE, by)
            val at = p.world.at(fixed.p)
            val eye = p.world.at(HEAD)
            val burst = List(3) { Glimpse(0, eye, .1, at, fixed.r, .0, .2) }
            p.keep.take(p.t, burst, eye, 0 to Backing(.0, at, 80, .2 * DEG, .012))
        }
        repeat(6) { see(Move.NONE.p) }
        val delta = mul(unit(cross(fixed.p, vec(.0, 1.0, .0))), .015)
        see(delta)
        check(norm(p.keep.move.p) < 1e-8) { "one look moved the controller" }
        check(p.keep.next - p.t <= 15) { "a clear shift must be checked soon" }
        see(if (stays) delta else Move.NONE.p)
        check(p.off() < if (stays) .008 else .001) { "shift persists=$stays, off=${p.off()}" }
    }
}

/** Two calm looks, then looks at one station each that is off by so much. */
private fun offLooks(vararg looks: Pair<Int, DoubleArray>): Player {
    val base = known()
    val survey = Known(base.rig, base.shape, base.bodies, base.fat, .0, handSpread = .016)
    val p = Player(DriftTracker(survey, .0, HEAD), 1)
    for ((k, off) in listOf(0 to DoubleArray(3), 1 to DoubleArray(3)) + looks) {
        p.t = maxOf(p.t + 1, p.keep.next)
        val body = stations()[k]
        val at = add(body.p, off)
        val seen = List(3) { Glimpse(k, HEAD, .1, at, p.keep.body(k).r, .0, .2) }
        p.words += p.keep.take(p.t, seen, HEAD, k to Backing(.0, at, 80, .2 * DEG, .012))
    }
    check(!p.keep.lost)
    return p
}

/** Each view errs by a few mm in its own way. That must not move the devices to and fro. */
private fun toAndFro() {
    val high = 1 to vec(.0, .006, .0)
    val right = 0 to DoubleArray(3)
    // The middle of two stations that never agree is worth one move at most.
    val p = offLooks(*Array(30) { if (it % 2 == 0) high else right })
    check(p.words.count { it == DriftTracker.Word.SLIPPED } <= 1 && p.off() < .006) {
        "off by ${p.off()}, ${p.words}"
    }
    // Two views of one station err to different sides.
    val low = 1 to vec(.0, -.006, .0)
    val q = offLooks(*Array(30) { if (it % 3 == 0) high else if (it % 3 == 1) right else low })
    check(DriftTracker.Word.SLIPPED !in q.words && q.off() < 1e-9) { "${q.words}" }
    val back = offLooks(high, high, right, high)
    check(back.off() < 1e-9) { "a look in between did not agree: ${back.words}" }
}

/** The same few mm at both stations, or again and again at one, are a drift. */
private fun smallDrift() {
    val up = vec(.0, .006, .0)
    for ((most, stations) in listOf(3 to listOf(0, 1, 0), 4 to listOf(1, 1, 1, 1))) {
        val p = offLooks(*stations.map { it to up }.toTypedArray())
        check(p.words.count { it == DriftTracker.Word.SLIPPED } == 1) { "$stations: ${p.words}" }
        check(abs(p.keep.move.p[1] - .006) < .0025) { "after $most looks ${p.keep.move.p[1]}" }
    }
    // One look is enough for what no error of a view explains.
    val side = mul(unit(cross(stations()[1].p, vec(.0, 1.0, .0))), .024)
    val p = offLooks(1 to side)
    check(p.words.last() == DriftTracker.Word.SLIPPED) { "24 mm to the side: ${p.words}" }
}

private fun initialError() {
    // Two equally steady tracks can start from very different measurements.
    val k = known()
    val hand =
        Known(k.rig, k.shape, k.bodies, k.fat, k.squint, initialVariance = .0001, handSpread = .031)
    check(abs(DriftTracker(hand, .0, HEAD).error(.0, HEAD) - .031) < 1e-9)
    // An hour of a game in which no station comes into view is no loss of the alignment.
    val good = Known(k.rig, k.shape, k.bodies, k.fat, k.squint, handSpread = .015)
    val hour = DriftTracker(good, .0, HEAD).error(3600.0, HEAD)
    check(hour > .025 && hour < .05) { "after an hour $hour" }
    for (sd in listOf(.006, .024)) {
        val first = Known(k.rig, k.shape, k.bodies, k.fat, k.squint, initialVariance = sd * sd)
        val keep = DriftTracker(first, 0.0, HEAD)
        check(abs(keep.error(0.0, HEAD) - sd) < 1e-9)
        val p = Player(keep, 11)
        repeat(4) { p.look(it % 2) }
        val now = keep.error(p.t, HEAD)
        check(now >= sd && keep.error(p.t + 120, HEAD) > now)
    }
}

/**
 * An uncertain placement need not stay uncertain after a fresh baseline. The original survey's
 * error, however, is shared by every placement.
 */
private fun refineAfterRecall() {
    val base = known()
    for (sd in listOf(.009, .055)) {
        val survey = Known(base.rig, base.shape, base.bodies, base.fat, .0, handSpread = sd)
        val by = slip(117.0, .32, .0, -.28)
        val exact =
            Recall.Result(
                listOf(Recall.Way(by, listOf(0), Recall.Spread(sd, .060), .0)),
                exact = true,
            )
        val placed = Recall(survey).placed(exact)
        val eye = by.at(HEAD)
        val live = TrackedFit(Unit, placed, .0, eye, exact)
        check(!live.needsSurvey) { "a new survey preempted the first check" }
        check(live.keep.wants(0, .0))
        check(live.keep.needsSurvey(90.0)) { "no view must not block a new survey forever" }
        fun see(k: Int, now: Double): TrackedFit.Check {
            val body = placed.bodies[k]
            val burst = List(3) { Glimpse(k, eye, .1, body.p, body.r, .0, .2) }
            val wall = Backing(.0, body.p, 80, .2 * DEG, .012)
            return live.glance(now, burst, eye, k to wall, survey)
        }
        repeat(3) { check(see(0, it * 15.0 + 1).uncertain) }
        check(!live.needsSurvey && live.keep.needsSurvey(90.0))
        val checked = see(1, 40.0)
        check(!live.keep.needsSurvey(90.0) && !live.needsSurvey)
        check(checked.sd >= sd && !checked.uncertain) {
            "after a second mount, survey $sd, placement ${checked.sd}"
        }
    }
}

/**
 * The surroundings of one station have placed the room with a small wrong turn. The other station
 * shows it best, and nobody has seen that one since. It must not cost more looks over time.
 */
private fun otherAfterRecall() {
    val base = known()
    val survey = Known(base.rig, base.shape, base.bodies, base.fat, .0, handSpread = .0154)
    val fixed = base.bodies[0].p
    val r = rot(.0, .36 * DEG, .0)
    val by = Move(r, add(sub(fixed, mv(r, fixed)), vec(.004, .0, -.006)))
    fun kept(stations: List<Int>): TrackedFit<Unit> {
        val way = Recall.Way(by, stations, Recall.Spread(.0154, .011), .0)
        val result = Recall.Result(listOf(way), exact = true)
        return TrackedFit(Unit, Recall(survey).placed(result), .0, HEAD, result)
    }
    fun off(live: TrackedFit<Unit>) = norm(sub((live.keep.move * by).at(base.bodies[1].p), base.bodies[1].p))
    val first = kept(listOf(0)).keep
    check(!first.wants(1, 2.9) && first.wants(1, 3.0)) { "the unseen station waits its turn" }
    check(!first.wants(0, 14.9)) { "the station of the recall has just been seen" }
    check(kept(emptyList()).keep.let { !it.wants(0, 14.9) && !it.wants(1, 14.9) })

    /** Ten minutes. What shows a station when it is due: true, false for a covered one, or null. */
    fun play(live: TrackedFit<Unit>, seed: Int, view: (Int, Double) -> Boolean?): Pair<Int, Double> {
        val g = java.util.Random(seed.toLong())
        var looks = 0
        var good = Double.NaN
        var t = .5
        while (t < 600) {
            val due = live.due(0..1) { t }.filterKeys { view(it, t) != null }
            if (due.isNotEmpty()) {
                looks++
                val seen =
                    due.flatMap { (k, body) ->
                        List(3) {
                            val p = base.bodies[k].p
                            val at = DoubleArray(3) { i -> p[i] + g.nextGaussian() * .002 }
                            val turn = turnAbout(body.r, base.bodies[k].r) + g.nextGaussian() * .4 * DEG
                            val blur = if (view(k, t) == true) .2 else Double.POSITIVE_INFINITY
                            Glimpse(k, HEAD, .1, at, body.r, turn, blur)
                        }
                    }
                live.glance(t, seen, HEAD, null, survey)
            }
            check(!live.keep.lost)
            if (good.isNaN() && off(live) < .010) good = t
            t += .5
        }
        return looks to good
    }
    for (seed in 1..20) {
        val (looks, good) = play(kept(listOf(0)), seed) { _, _ -> true }
        check(good <= 4 && looks <= 20) { "both in view: $looks looks, right after $good s" }
        // The user turns to the other station later.
        val late = play(kept(listOf(0)), seed) { k, t -> if (k == 0 || t > 40) true else null }
        check(late.second in 40.0..41.0) { "seen after 40 s, right after ${late.second} s" }
        // A curtain or a switched-off station may ask earlier, but not more often than before.
        val covered = play(kept(listOf(0)), seed) { k, _ -> k == 0 }.first
        val usual = play(kept(listOf(0, 1)), seed) { k, _ -> k == 0 }.first
        check(covered <= 22 && usual <= 22) { "$covered looks, else $usual" }
        // The cloth is taken away.
        val open = play(kept(listOf(0)), seed) { k, t -> k == 0 || t > 100 }
        check(open.first <= 22 && open.second <= 145) { "$open" }
        // Only an arm in front of it.
        val arm = play(kept(listOf(0)), seed) { k, t -> k == 0 || t > 8 }
        check(arm.first <= 22 && arm.second <= 25) { "$arm" }
        val empty = play(kept(listOf(0)), seed) { k, _ -> if (k == 1) false else null }.first
        val before = play(kept(listOf(0, 1)), seed) { k, _ -> if (k == 1) false else null }.first
        check(empty <= before + 1) { "$empty looks at a covered station, else $before" }
    }
}

/**
 * Few points around one station give only a rough place, and it is told as such. The sight of the
 * second station must end this state, however large the told error was.
 */
private fun roughAfterRecall() {
    val base = known()
    val survey = Known(base.rig, base.shape, base.bodies, base.fat, .0, handSpread = .0154)
    val fixed = base.bodies[0].p
    for (told in listOf(.051, .12, .5)) for (degrees in listOf(.0, .3, 1.0, 3.0)) for (walls in
        listOf(true, false)) for (seed in 1..10) {
        // A large turn without any background can also be a pushed station. That starts a search.
        if (degrees > 1 && !walls) continue
        val g = java.util.Random(seed.toLong())
        val r = rot(.0, degrees * DEG, .0)
        val by = Move(r, add(sub(fixed, mv(r, fixed)), vec(.004, .0, -.006)))
        val way = Recall.Way(by, listOf(0), Recall.Spread(.0154, told), .0)
        val result = Recall.Result(listOf(way), exact = true)
        val live = TrackedFit(Unit, Recall(survey).placed(result), .0, HEAD, result)
        val why = { "told $told, turned $degrees, walls $walls, seed $seed" }
        var t = .5
        while (t < 60) {
            val due = live.due(0..1) { t }.filterKeys { it == 0 || t >= 10 }.entries.lastOrNull()
            if (due != null) {
                val (k, body) = due
                val p = base.bodies[k].p
                val turn = turnAbout(body.r, base.bodies[k].r)
                val seen =
                    List(3) {
                        val at = DoubleArray(3) { i -> p[i] + g.nextGaussian() * .002 }
                        Glimpse(k, HEAD, .1, at, body.r, turn + g.nextGaussian() * .4 * DEG, .2)
                    }
                val wall = Backing(-degrees * DEG + g.nextGaussian() * .0015, p, 80, .002, .005)
                live.glance(t, seen, HEAD, if (walls) k to wall else null, survey)
            }
            check(!live.keep.lost, why)
            check(live.keep.estimate(t, HEAD).uncertain == t < 10) { "after $t s: ${why()}" }
            t += .5
        }
        val hand = add(HEAD, vec(.6, -.4, .0))
        check(norm(sub((live.keep.move * by).at(hand), hand)) < .010, why)
    }
}

/** A broad placement prior can cover both positions. The wall and body are nevertheless apart. */
private fun pushAfterRecall() {
    val base = known()
    val survey = Known(base.rig, base.shape, base.bodies, base.fat, .0, handSpread = .009)
    val result =
        Recall.Result(
            listOf(Recall.Way(Move.NONE, listOf(1), Recall.Spread(.009, .066), .0)),
            exact = true,
        )
    val placed = Recall(survey).placed(result)
    val body = base.bodies[0]
    val moved = add(body.p, unit(cross(body.p, vec(.0, 1.0, .0))), .070)
    for (push in listOf(false, true)) {
        val live = TrackedFit(Unit, placed, .0, HEAD, result)
        val other = base.bodies[1]
        val before = List(3) { Glimpse(1, HEAD, .0, other.p, other.r, .0, .2) }
        live.glance(.5, before, HEAD, 1 to Backing(.0, other.p, 80, .2 * DEG, .012), survey)
        val at = if (push) moved else body.p
        val wall = Backing(.0, if (push) body.p else moved, 80, .2 * DEG, .012)
        val seen = List(3) { Glimpse(0, HEAD, .0, at, body.r, .0, .2) }
        live.glance(1.0, seen, HEAD, 0 to wall, survey)
        val second = live.glance(4.0, seen, HEAD, 0 to wall, survey)
        check(second.rollback == push && live.keep.lost == push) { "push=$push, ${second.word}" }
    }
}

/**
 * A recalled view is closer to the moving object than to the true mount. It is not independent
 * evidence against the mount.
 */
private fun unconfirmedPlacement() {
    val base = known()
    val map = Known(base.rig, base.shape, base.bodies, base.fat, .0, handSpread = .009)
    val body = base.bodies[0]
    val side = unit(cross(body.p, vec(.0, 1.0, .0)))
    val guess = Move(NONE, mul(side, .046))
    val result =
        Recall.Result(
            listOf(Recall.Way(guess, listOf(0), Recall.Spread(.009, .018), .0)),
            exact = true,
        )
    val live = TrackedFit(Unit, Recall(map).placed(result), .0, HEAD, result)
    val wall = Backing(.0, add(body.p, side, .065), 80, .2 * DEG, .012)
    val seen = List(3) { Glimpse(0, HEAD, .0, body.p, body.r, .0, .2) }
    repeat(2) { i ->
        val check = live.glance(1.0 + i * 3, seen, HEAD, 0 to wall, map)
        check(!check.rollback && !live.keep.lost) { "a moving object erased the survey" }
    }
}

private fun nothingHappens() {
    for (seed in 1..40) {
        val p = player(seed)
        repeat(20) { p.look(it % 2) }
        check(p.words.all { it == DriftTracker.Word.SAME }) { "seed $seed: ${p.words}" }
        check(p.keep.next - p.t > 35) { "a good answer needs few looks" }
        val now = p.keep.error(p.t, HEAD)
        check(now < .02 && p.keep.error(p.t + 600, HEAD) > now + .005) { "an old look says less" }
    }
}

private fun bothSlip() {
    for (seed in 1..40) {
        val p = player(seed)
        p.look(0)
        p.look(1)
        p.world = slip(if (seed % 2 == 0) 2.0 else -2.0, .035, 0.0, -.035)
        check(p.off() > .05)
        repeat(3) { p.look(0) }
        repeat(3) { p.look(1) }
        check(p.off() < .015 && !p.keep.lost) { "seed $seed: ${p.off()} ${p.words}" }
    }
}

private fun afterAGap() {
    val fixed = stations()[0].p
    val r = rot(0.0, 5.1 * DEG, 0.0)
    for (by in listOf(slip(5.1, .383, .0, .0), Move(r, sub(fixed, mv(r, fixed))))) {
        val p = player()
        p.look(1)
        p.world = by
        p.keep.hurry(p.t)
        val head = by.at(HEAD)
        check(p.keep.error(p.t, head) >= .05)
        repeat(3) {
            p.look(0)
            check(p.keep.error(p.t, head) >= .05) { "one mount can also have moved" }
        }
        p.look(1)
        check(!p.keep.lost && p.off() < .015 && p.keep.error(p.t, head) < .05) {
            "the second station must settle the turn: ${p.off()} ${p.words}"
        }
    }
    val same = player()
    same.keep.hurry(.0)
    check(same.look(0) == DriftTracker.Word.SAME && same.keep.error(same.t, HEAD) < .05)

    // A small turn around a mount can fit the previous position without moving the mount at all.
    val turn = rot(.0, 2 * DEG, .0)
    val pivot = player()
    pivot.world = Move(turn, sub(fixed, mv(turn, fixed)))
    pivot.keep.hurry(.0)
    repeat(3) {
        pivot.look(0)
        check(pivot.keep.error(pivot.t, pivot.world.at(HEAD)) >= .05) {
            "the visible mount did not move but the hands did: ${pivot.off()}"
        }
        check(pivot.keep.wants(1, pivot.t + 3))
    }
}

/** The walls around station 0 tell that the room stands still. Only station 1 can tell a turn. */
private fun unmovedAfterAGap() {
    for (degrees in listOf(.0, .7)) for (seed in 1..40) {
        val r = rot(.0, degrees * DEG, .0)
        val fixed = stations()[0].p
        val p = player(seed)
        p.look(0)
        p.look(1)
        p.keep.hurry(p.t)
        p.world = Move(r, sub(fixed, mv(r, fixed)))
        val head = p.world.at(HEAD)
        check(p.keep.error(p.t, head) > .05)
        p.keep.unmoved(p.t, 0)
        val told = p.keep.error(p.t, head)
        check(told < .05 && told > .75 * p.off()) { "tells $told, off by ${p.off()}" }
        check(p.keep.wants(1, p.t + 3)) { "the other station decides" }
        repeat(2) { p.look(0) }
        repeat(3) { p.look(1) }
        repeat(2) { p.look(0) }
        check(!p.keep.lost && p.off() < .02) { "$degrees deg, seed $seed: ${p.off()} ${p.words}" }
    }
}

private fun slightTurnAfterAGap() {
    val fixed = stations()[0].p
    for (degrees in listOf(.0, 1.1, 1.2, 1.4)) {
        val r = rot(.0, degrees * DEG, .0)
        var first = 0
        for (seed in 1..160) {
            val p = player(seed)
            p.keep.hurry(.0)
            p.world = Move(r, sub(fixed, mv(r, fixed)))
            p.t = 2.0
            var back = Double.POSITIVE_INFINITY
            repeat(3) { i ->
                val word = p.look(0)
                val sd = p.keep.error(p.t, p.world.at(HEAD))
                if ((word == DriftTracker.Word.SAME || word == DriftTracker.Word.SLIPPED) && sd < .05) {
                    check(p.off() < .05) {
                        "$degrees degrees, seed $seed: ${p.off()} m, estimate $sd"
                    }
                    if (i == 0) first++
                    back = minOf(back, p.t)
                }
            }
            if (degrees == .0) check(back <= 6) { "seed $seed: still waiting after two looks" }
        }
        if (degrees == .0) check(first >= 80) { "only $first unchanged rooms passed on one look" }
    }
}

private fun pushOrSlip() {
    val survey = known()
    val push = Player(DriftTracker(survey, .0, HEAD), 1)
    val room = player()
    push.pushed = listOf(vec(.15, .0, .0), DoubleArray(3))
    room.world = slip(.0, .15, .0, .0)
    for (p in listOf(push, room)) {
        repeat(3) {
            p.look(0)
            val sd = p.keep.error(p.t, p.world.at(HEAD))
            check(sd >= .05 && p.off() < 2 * sd) {
                "a single mount cannot decide: ${p.off()} / $sd"
            }
        }
        p.look(1)
    }
    check(push.keep.lost && push.off() < .01)
    check(push.keep.pushedIn(survey) == 0 && push.keep.pushedIn(known()) == null)
    check(!room.keep.lost && room.off() < .015)

    // A measured change of coordinates cannot settle a dispute about a physical mount.
    val p = player()
    p.pushed = push.pushed
    repeat(2) { p.look(0) }
    p.world = slip(2.0, .1, .0, .0)
    p.keep.leap(p.t, p.world)
    check(p.keep.error(p.t, p.world.at(HEAD)) >= .05) { "a leap confirmed a disputed correction" }
}

/** A shift and a turn look alike at one station. Wait for the other to move the devices. */
private fun waitForAnotherCentre() {
    for (seed in 1..60) {
        val g = Random(seed)
        val p = player(seed)
        p.world = slip(if (g.nextBoolean()) 2.0 else -2.0, .05 * (g.nextInt(3) - 1), 0.0, .03)
        repeat(4) { p.look(0) }
        check(DriftTracker.Word.SLIPPED !in p.words && p.keep.turn == .0)
        if (p.off() >= .05)
            check(p.keep.estimate(p.t, p.world.at(HEAD)).uncertain) {
                "seed $seed: ${p.off()} ${p.words} ${p.keep.error(p.t,p.world.at(HEAD))}"
            }
        // Perhaps the world turned about this station: then only the other one shows it.
        repeat(4) { p.look(1) }
        check(p.off() < .025) { "seed $seed: ${p.off()} ${p.words}" }
    }
}

private fun aWrongLook() {
    for (seed in 1..40) {
        val p = player(seed)
        p.look(0)
        val word = p.look(1, off = vec(.05, -.03, .04))
        check(word == DriftTracker.Word.DOUBT && p.off() < 1e-9) { "one look must not move anything" }
        check(p.keep.next - p.t < 5) { "a doubt cannot wait" }
        p.look(1)
        p.look(0)
        check(p.off() < 1e-9 && !p.keep.lost) { "seed $seed: ${p.words}" }
    }
}

private fun aPush() {
    var told = 0
    for (seed in 1..40) {
        val p = player(seed)
        p.look(0)
        p.look(1)
        p.pushed = listOf(DoubleArray(3), vec(-.06, 0.0, .06))
        repeat(3) { p.look(1) }
        repeat(3) { p.look(0) }
        if (p.keep.lost) {
            told++
            check(p.off() < .01) { "a pushed station must not turn the room: ${p.off()}" }
            check(p.keep.error(p.t, HEAD) > .05 && !p.keep.wants(0, p.t + 1000))
        }
    }
    check(told >= 36) { "$told of 40" }
}

private fun gone() {
    val p = player()
    p.world = slip(70.0, .5, 0.0, -.8)
    p.keep.hurry(p.t)
    val words = List(3) { p.look(0, 1) }
    check(words.last() == DriftTracker.Word.LOST && p.keep.lost) { "$words" }
    // The same after a jump that was measured wrongly.
    val jump = player()
    jump.look(0)
    jump.world = slip(70.0, .5, 0.0, -.8)
    jump.keep.leap(jump.t, slip(1.0, .1, .0, .0))
    check(List(3) { jump.look(0, 1) }.last() == DriftTracker.Word.LOST) { "${jump.words}" }
    // Nobody saw where a station should be: that says nothing about the world.
    val q = player()
    repeat(5) { q.look() }
    check(q.words.all { it == DriftTracker.Word.NOTHING } && !q.keep.lost)
}

/** The user's headset, 2026-12-27: a cloth over the stations ended the alignment for good. */
private fun covered() {
    val p = player()
    p.look(0)
    p.look(1)
    val good = p.keep.error(p.t, HEAD)
    // Hidden from the camera, and not a gap in the tracking.
    val waits =
        List(12) {
            p.t = maxOf(p.t + 1, p.keep.next)
            val hidden =
                List(3) { Glimpse(it % 2, HEAD, .1, HEAD, NONE, .0, Double.POSITIVE_INFINITY) }
            check(p.keep.take(p.t, hidden, HEAD) == DriftTracker.Word.NOTHING && !p.keep.lost)
            p.keep.next - p.t
        }
    check(waits.take(3).all { it <= 3 } && waits.last() >= 60) { "$waits" }
    val sd = p.keep.error(p.t, HEAD)
    check(sd > good && sd < .05) { "$good -> $sd" }
    check(p.look(0) == DriftTracker.Word.SAME && p.look(1) == DriftTracker.Word.SAME && p.off() < 1e-9)
    check(p.keep.error(p.t, HEAD) < sd)
    // The room has slipped behind the cloth: the looks after it must still find that out.
    p.world = slip(2.0, .035, .0, -.035)
    repeat(3) { p.look(0) }
    repeat(3) { p.look(1) }
    check(!p.keep.lost && p.off() < .015) { "${p.off()} ${p.words}" }
}

/** A head that sways and turns, 200 poses in a second. */
private fun sway(t: Double) =
    Move(
        mm(
            rot(0.0, 1.5 * kotlin.math.sin(1.7 * t), 0.0),
            rot(.3 * kotlin.math.sin(2.3 * t), 0.0, 0.0),
        ),
        add(HEAD, vec(.3 * kotlin.math.sin(1.9 * t), .03 * kotlin.math.sin(9 * t), .2 * t % 1e9)),
    )

private fun smoothHead() {
    val leap = Leap()
    for (i in 0..20_000) check(leap.add(i * .005, sway(i * .005)) == null) { "at ${i * .005} s" }
}

private fun leaps() {
    for (seed in 1..60) {
        val g = Random(seed)
        fun u(a: Double) = (2 * g.nextDouble() - 1) * a
        val by = slip(u(20.0), .02 + abs(u(.5)), u(.1), u(.5))
        val leap = Leap()
        val got =
            (0..400).mapNotNull { i ->
                val m = sway(i * .005)
                leap.add(i * .005, if (i < 200) m else by * m)?.let { i to it }
            }
        check(got.size == 1 && got[0].first in 203..215) { "seed $seed: ${got.map { it.first }}" }
        val move = got[0].second.by!!
        val at = sway(1.0).p
        check(norm(sub(move.at(at), by.at(at))) < .003) { "seed $seed" }

        // The answer goes with the world at once, and the next look agrees.
        val p = player(seed)
        p.look(0)
        p.world = by
        p.keep.leap(p.t + 1, by)
        check(p.off() < 1e-9 && p.keep.next - p.t <= 4)
        p.look(0)
        p.look(1)
        check(p.words.all { it == DriftTracker.Word.SAME }) { "seed $seed: ${p.words}" }
    }
    // Tracking was away for a while, or the world glides: then only a picture can tell.
    fun other(world: (Int) -> Move, runs: (Int) -> Boolean): List<Leap.Jump> {
        val leap = Leap()
        return (0..600).filter(runs).mapNotNull { leap.add(it * .005, world(it) * sway(it * .005)) }
    }
    val far = slip(3.0, .2, 0.0, 0.0)
    val away = other({ if (it < 230) Move.NONE else far }) { it !in 200..230 }
    check(away.all { it.by == null })
    val glide = { i: Int -> ((i - 200) / 20.0).coerceIn(0.0, 1.0) }
    check(other({ slip(3 * glide(it), .2 * glide(it), 0.0, 0.0) }) { true }.all { it.by == null })
    val bad = other({ if (it == 200) far else Move.NONE }) { true }
    check(bad.isEmpty()) { "one bad pose is no leap" }
}

/** Tracking is away for a moment and returns elsewhere; a small leap follows. */
private fun twoLeaps() {
    val leap = Leap()
    val far = slip(0.0, .20, 0.0, 0.0)
    val near = slip(0.0, .21, 0.0, 0.0)
    val got =
        (0..400)
            .filter { it !in 200..209 }
            .mapNotNull { i ->
                val world = if (i < 210) Move.NONE else if (i < 230) far else near
                leap.add(i * .005, world * sway(i * .005))
            }
    // The app must see that this one does not lead back to the first world.
    check(got.all { it.from >= 210 * .005 }) { "${got.map { it.from }}" }
}

/** The world can turn by more than half a turn in several leaps. */
private fun halfATurn() {
    val p = player()
    for (degrees in listOf(170.0, 15.0)) {
        val by = slip(degrees, 0.0, 0.0, 0.0)
        p.world = by * p.world
        p.keep.leap(p.t + 1, by)
        p.look(0)
        p.look(1)
    }
    check(p.words.all { it == DriftTracker.Word.SAME } && !p.keep.lost) { "${p.words}" }
}

/** Moving the origin of tracking must not change a correction at the same physical hand. */
private fun sameHandInAnotherFrame() {
    fun run(frame: Move): List<Double> {
        val p = player()
        repeat(4) { p.look(it % 2) }
        p.keep.leap(p.t, frame)
        val result = ArrayList<Double>()
        val fixed = stations()[0]
        val r = rot(.0, 1.5 * DEG, .0)
        val world = frame * Move(r, sub(fixed.p, mv(r, fixed.p)))
        val eye = world.at(HEAD)
        repeat(6) {
            val k = it % 2
            val at = world * stations()[k]
            val wall = Backing(turnAbout(NONE, world.r), at.p, 80, .2 * DEG, .012)
            val burst = List(3) { Glimpse(k, eye, .1, at.p, at.r, .0, .2) }
            p.t = p.keep.next
            val old = p.keep.move
            val word = p.keep.take(p.t, burst, eye, k to wall)
            if (word == DriftTracker.Word.SLIPPED) {
                val hip = add(eye, vec(.0, -.6, .0))
                val off = norm(sub(hip, old.at(p.keep.move.back().at(hip))))
                check(abs(off - p.keep.shift) < 1e-8) {
                    "the PC moves $off m, reported ${p.keep.shift} m"
                }
                result += off
            }
            result += p.keep.error(p.t, eye)
        }
        check(result.size > 6)
        return result
    }
    val base = run(Move.NONE)
    for (by in listOf(slip(.0, 2.8, .0, .7), slip(131.0, -1.5, .1, -2.0))) {
        val other = run(by)
        check(base.size == other.size && base.zip(other).all { abs(it.first - it.second) < 1e-7 }) {
            "the error depends on the tracking origin: $base, $other"
        }
    }
}

/** Looks that show nothing must become rare, also after one that missed a station. */
private fun darkness() {
    val p = player()
    p.world = slip(70.0, .5, 0.0, -.8)
    p.look(0, 1)
    val waits = List(8) { p.look().let { p.keep.next - p.t } }
    check(waits.last() >= 60 && !p.keep.lost) { "$waits" }
}

private fun emptyAfterGap() {
    val p = player()
    p.keep.hurry(15.0)
    var now = 15.0
    val waits =
        List(9) {
            check(p.keep.wants(0, now))
            now += 4
            check(p.keep.take(now, emptyList(), HEAD) == DriftTracker.Word.NOTHING)
            val wait = (1..200).first { p.keep.wants(0, now + it) }
            check(p.keep.wants(1, now + wait))
            now += wait
            wait
        }
    check(waits == listOf(3, 3, 6, 12, 24, 48, 80, 80, 80)) { "$waits" }
    check(!p.keep.lost)
    p.t = now
    check(p.look(0) == DriftTracker.Word.SAME)
    check(p.keep.wants(1, p.t + 3)) { "The second station must still get a quick look" }
}

/** After a long time facing the first mount, the second is visible only in passing. */
private fun secondInPassing() {
    val p = player()
    repeat(12) { p.look(0) }
    val t = p.t + 3
    check(!p.keep.wants(0, t) && p.keep.wants(1, t)) { "the one chance to see both was missed" }
    // The player turned away while the cameras were opening. Respect the backoff.
    check(p.keep.take(t, emptyList(), HEAD) == DriftTracker.Word.NOTHING)
    check(!p.keep.wants(1, t + 3))
    p.look(0)
    check(p.keep.wants(1, p.t + 3))
    p.look(1)
    check(!p.keep.wants(0, p.t + 3)) { "two fresh mounts need no more pictures" }
}

private fun hiddenMount() {
    val p = player(seen = listOf(0))
    check(p.keep.wants(0, 100.0) && !p.keep.wants(1, 100.0)) { "nobody has seen it" }
}

/**
 * The pictures have one bright dot at the middle of the station. The network reads the way to it
 * from the small picture, but only when it is near, as the real one does.
 */
private fun glances() {
    val n = DoubleArray(33)
    for (i in listOf(0, 9)) {
        n[i] = 1140.0
        n[i + 1] = 1140.0
        n[i + 2] = PW * .5
        n[i + 3] = PH * STRETCH * .5
    }
    n[27] = .064
    val rig = Rig(n, 1.0, skew = .002, image = ImageSize.PICO)
    val corners =
        (0..7).flatMap {
            listOf(
                if (it and 1 == 0) -.04 else .04,
                if (it and 2 == 0) -.05 else .05,
                if (it and 4 == 0) -.03 else .03,
            )
        }
    val body = facing(vec(.2, .3, -2.2), Move.NONE.p)
    val known = Known(rig, Shape("box", corners.toDoubleArray()), listOf(body), DoubleArray(1), 0.0)
    val net =
        object : Net {
            override fun run(left: FloatArray, right: FloatArray) =
                arrayOf(answer(left), answer(right))

            private fun answer(x: FloatArray): FloatArray {
                var sum = 0.0
                var u = 0.0
                var v = 0.0
                for (i in 0 until CROP * CROP) if (x[6 * i] > 2) {
                    sum += x[6 * i]
                    u += x[6 * i] * (i % CROP + .5)
                    v += x[6 * i] * (i / CROP + .5)
                }
                val near = sum > 0 && hypot(u / sum - 48, v / sum - 48) < 14
                return FloatArray(48 * 48 * 2) {
                    val at = 6 * ((it / 96 * 2) * CROP + it / 2 % 48 * 2)
                    if (it % 2 == 1) if (near) -1.6f else .8f
                    else if (near)
                        ((u / sum - 48) * x[at + 4] + (v / sum - 48) * x[at + 5]).toFloat() / 4
                    else 0f
                }
            }
        }
    val pose = Pose(1.0, NONE, DoubleArray(3), DoubleArray(3), DoubleArray(3))
    fun cutter(real: DoubleArray, head: Pose = pose) = Cutter { eye, x, y, w, h ->
        val c = rig.camera(head, eye, null, 0, if (eye == 0) -.001 else .001)
        val q = tv(c.r, sub(real, c.o))
        val at = DoubleArray(2)
        rig.project(q[0], q[1], q[2], eye, at, 0)
        val rgb =
            ByteArray(3 * w * h) {
                val i = it / 3
                val d = hypot(x + i % w + .5 - at[0], (y + i / w + .5) * STRETCH - at[1])
                (60 + (150 * (1 - d / 5)).coerceIn(0.0, 150.0)).toInt().toByte()
            }
        Patch(x, y, w, h, rgb)
    }
    val glance = Glance(known)
    val silent =
        object : Net {
            override fun run(left: FloatArray, right: FloatArray): Array<FloatArray> =
                throw NoOutput()
        }
    val failed = runCatching { glance.look(silent, pose, 0, body, 3 * DEG, cutter(body.p)) }
    check(failed.exceptionOrNull() is NoOutput) { "a service failure is not a blurry outline" }
    wallAfterRecall(known)
    /** Beside the line of sight, m. Along it a tenth of a pixel is a centimetre. */
    fun off(by: DoubleArray): Double {
        val at = add(body.p, by)
        val g = glance.look(net, pose, 0, body, 3 * DEG, cutter(at))!!
        return if (g.clear) norm(cross(unit(at), sub(g.at, at))) else Double.POSITIVE_INFINITY
    }
    for (by in listOf(vec(.01, -.005, .02), vec(.08, .04, 0.0), vec(-.06, .07, .05))) check(
        off(by) < .005
    ) {
        "${by.toList()}: ${off(by)}"
    }
    check(off(vec(.3, 0.0, 0.0)).isInfinite()) { "too far" }
    // When the old world is gone, a single wide search can exhaust the entire camera session.
    val missing = cutter(add(body.p, vec(1.5, .0, .0)))
    var runs = 0
    val slow =
        object : Net {
            override fun run(left: FloatArray, right: FloatArray): Array<FloatArray> {
                runs++
                return net.run(left, right)
            }
        }
    val expired = glance.look(slow, pose, 0, body, 6.5 * DEG, missing) { runs < 4 }
    check(expired == null && runs == 4) { "an interrupted search must stop without voting" }
    val finished = glance.look(slow, pose, 0, body, 6.5 * DEG, missing)
    check(finished != null && !finished.clear && finished.runs > 4) {
        "a complete search can still rule out the expected mount"
    }
    check(!glance.shows(pose, Move(NONE, vec(0.0, 0.0, 2.0)))) { "behind the user" }
    check(!glance.shows(pose, Move(body.r, vec(2.5, 0.0, -2.0)))) { "beside the picture" }
    // The same spot in turns to the left and right must still give the same distance.
    fun turning(w: Double): DoubleArray {
        val head = Pose(pose.t, pose.r, pose.p, vec(0.0, w, 0.0), pose.v)
        return glance
            .look(net, head, 0, body, 0.0, cutter(body.p, head))!!
            .also { check(it.clear) }
            .at
    }
    val delta = sub(turning(.8), turning(-.8))
    check(abs(dot(delta, unit(body.p))) < .01) { "turn-dependent range: ${delta.toList()}" }
    check(norm(cross(delta, unit(body.p))) < .002) { "the mean exposure must not move" }
    val black = Cutter { _, x, y, w, h -> Patch(x, y, w, h, ByteArray(3 * w * h)) }
    check(glance.look(net, pose, 0, body, 3 * DEG, black) == null) { "a black picture" }
}

/** A painted wall with a fixed stereo disparity. The two placements straddle a half turn. */
private fun wallAfterRecall(survey: Known) {
    fun paint(style: Int) = Cutter { eye, x, y, w, h ->
        val rgb = ByteArray(w * h * 3)
        for (j in 0 until h) for (i in 0 until w) {
            val a = (x + i + eye * 30) / 12
            val b = (y + j) / 12
            val gray = ((a * 1529341 xor b * 2977321 xor style) * 1103515245 ushr 21).toByte()
            for (c in 0..2) rgb[3 * (j * w + i) + c] = gray
        }
        Patch(x, y, w, h, rgb)
    }
    fun pose(by: Move) = Pose(.0, by.r, by.p, DoubleArray(3), DoubleArray(3))
    val cut = paint(0)
    val finder = Backdrops(survey.rig)
    val wall = checkNotNull(finder.remember(finder.read(pose(Move.NONE), cut)))
    val actual = Move(rot(.0, -179.8 * DEG, .0), vec(.6, .1, -.6))
    val by = Move(rot(.0, 179.8 * DEG, .0), actual.p)
    val body = survey.bodies.single()
    val first = by * body
    val placed = Known(survey.rig, survey.shape, listOf(first), survey.fat, .0)
    val glance = Glance(placed)
    val room = checkNotNull(glance.against(survey, listOf(listOf(wall))))
    val view = room.view(pose(actual), cut)
    fun look(push: Double): DriftTracker.Word {
        val at = add(actual.at(body.p), vec(push, .0, .0))
        val seen = List(3) { Glimpse(0, actual.p, .0, at, first.r, .0, .2) }
        val result = checkNotNull(room.match(listOf(0 to view), seen))
        check(abs(result.second.yaw / DEG - .4) < .15) { "the placement was applied twice" }
        val keep = DriftTracker(placed, .0, actual.p)
        if (push == .0) {
            fun checkFit(yaw: Double, sd: Double, reason: String) {
                val fit = Backing(yaw, result.second.place, 80, sd, .012)
                keep.take(.5, seen, actual.p, 0 to fit)
                check(keep.backgroundStatus == reason)
            }
            checkFit(.0, DEG, "turnSD")
            checkFit(5 * DEG, .2 * DEG, "conflict")
        }
        keep.take(1.0, seen, actual.p, result)
        if (push == .0) check(keep.backgroundStatus == "used")
        return keep.take(4.0, seen, actual.p, result)
    }
    check(look(.0) == DriftTracker.Word.SAME)
    check(look(.18) == DriftTracker.Word.PUSHED)

    // A new appearance can be registered directly against two centres after a world jump.
    val pair =
        Known(
            survey.rig,
            survey.shape,
            listOf(body, facing(vec(.0, .3, 2.0), Move.NONE.p)),
            DoubleArray(2),
            .0,
        )
    val saved = listOf(listOf(wall), emptyList())
    val live = TrackedFit(Unit, pair, .0, Move.NONE.p)
    live.keep.leap(1.0, actual)
    fun burst(k: Int): List<Glimpse> {
        val at = actual * pair.bodies[k]
        return List(3) { Glimpse(k, actual.p, .0, at.p, at.r, .0, .2) }
    }
    // The first mount leaves the picture. The other one has a confirmed outline.
    val both = checkNotNull(live.glance.against(pair, listOf(listOf(wall), listOf(wall))))
    val switched = burst(1).take(1) + burst(0).take(2)
    check(both.match(listOf(1 to view, 0 to view), switched)?.first == 0)
    fun moving(t: Double) =
        finder.view(Pose(t, actual.r, actual.p, vec(.0, .6, .0), DoubleArray(3)), cut)
    val quick = 0 to moving(1.0)
    check(both.match(listOf(quick), switched) == null && both.miss == "motion")
    val fit = checkNotNull(both.match(listOf(quick, 0 to moving(1.2)), switched))
    check(abs(abs(fit.second.yaw) - PI) < DEG)
    check(both.extended(live.keep) == null)
    val otherLight = finder.view(pose(actual), paint(137927))
    check(live.keep.canLearn(1.0).isEmpty())
    live.glance(2.0, burst(1), actual.p)
    check(live.keep.canLearn(3.0) == setOf(0) && live.keep.toSurvey(pair, 1) == null)
    val reference = checkNotNull(live.glance.against(pair, saved, live.keep.canLearn(3.0)))
    check(reference.match(listOf(1 to otherLight), burst(1)) == null && reference.miss == "noRef")
    val unmatched = reference.match(listOf(0 to otherLight), burst(0))
    check(reference.miss != null && reference.miss != "noRef")
    check((unmatched?.second?.support ?: 0) < 40)
    live.glance(8.0, burst(0), actual.p, unmatched)
    val updated = checkNotNull(reference.extended(live.keep))
    check(updated[0].size == 2 && updated[0].first() === wall && saved[0].size == 1)
    check(live.keep.canLearn(101.0).isEmpty())
    check(reference.extended(live.keep) == null)
    val stored = checkNotNull(Stored.read(Stored(pair, .0, .0, updated, "").bytes(), ImageSize.PICO))
    val next = Recall(stored.known, backdrops = stored.backdrops)
    val seen = Judge.Seen(.2, actual * body, stored.known.shape)
    val placedAgain =
        checkNotNull(next.recognize(seen, finder.read(otherLight))) {
            "the second appearance was forgotten"
        }
    check(placedAgain.exact && placedAgain.best.stations == listOf(0))
    check(norm(sub(placedAgain.best.by.at(HEAD), actual.at(HEAD))) < .005)

    // The incoming placement may already contain an error. It must not enter the new view.
    val guess = Move(rot(.0, .12 * DEG, .0), vec(.006, .0, .0)) * actual
    val biased = Known(pair.rig, pair.shape, pair.bodies.map { guess * it }, pair.fat, .0)
    val after = DriftTracker(biased, .0, actual.p)
    after.take(1.0, burst(1), actual.p)
    after.take(6.0, burst(0), actual.p)
    val original = checkNotNull(after.toSurvey(pair, 0))
    check(norm(sub(original.at(actual.at(HEAD)), HEAD)) < 1e-8)
    val shifted =
        burst(0).map { Glimpse(0, it.eye, .0, add(it.at, vec(.0, .0, .04)), it.start, .0, .2) }
    after.take(9.0, shifted, actual.p)
    check(after.toSurvey(pair, 0) == null) { "different station spacing" }
    after.hurry(10.0)
    check(after.canLearn(11.0).isEmpty() && after.toSurvey(pair, 0) == null)
}

/**
 * A quick game: turns and ducks one after the other, up to 100 rad/s2 and 25 m/s2, and poses that
 * come late now and then. None of this is a leap of the world.
 */
private fun wildHead() {
    for (late in listOf(.0, .05, .3)) {
        var found = 0
        for (seed in 1..10) {
            val g = Random(seed)
            fun u(a: Double) = (2 * g.nextDouble() - 1) * a
            val from = DoubleArray(6)
            val to = DoubleArray(6)
            var begin = .0
            var long = .3
            fun next(t: Double) {
                to.copyInto(from)
                begin = t
                long = .15 + .4 * g.nextDouble()
                val turn = minOf(1.2, 100 * long * long / 5.78)
                val shift = minOf(.35, 25 * long * long / 5.78)
                to[0] = u(.4).coerceIn(from[0] - turn, from[0] + turn)
                to[1] = from[1] + u(turn)
                to[2] = u(.2).coerceIn(from[2] - turn, from[2] + turn)
                for (k in 3..5) to[k] = u(.3).coerceIn(from[k] - shift, from[k] + shift)
            }
            fun pose(t: Double): Move {
                if (t >= begin + long) next(begin + long)
                val s = ((t - begin) / long).coerceIn(.0, 1.0)
                val f = s * s * s * (10 - 15 * s + 6 * s * s)
                val x = DoubleArray(6) { from[it] + (to[it] - from[it]) * f }
                return Move(
                    mm(rot(.0, x[1], .0), rot(x[0], .0, x[2])),
                    add(HEAD, vec(x[3] + u(2e-4), x[4] + u(2e-4), x[5] + u(2e-4))),
                )
            }
            val leap = Leap()
            var t = .0
            while (t < 120) {
                t += if (g.nextDouble() < late) .005 + .019 * g.nextDouble() else .005
                if (leap.add(t, pose(t)) != null) found++
            }
        }
        check(found == 0) { "$found leaps in 20 minutes of a quick game, late poses $late" }
    }
}

private fun afterSleep() {
    val survey =
        Known(
            Rig(DoubleArray(33), 1.0, image = ImageSize.PICO),
            Shape("box", DoubleArray(3)),
            stations(),
            DoubleArray(2),
            .0,
            handSpread = .018,
        )
    val old = TrackedFit(Unit, survey, 2.0, HEAD)
    val prior = old.keep.error(420.0, HEAD)
    check(old.resume(survey, 420.0, HEAD))
    val error = old.keep.estimate(420.0, HEAD)
    check(error.sd > prior && !error.uncertain && old.checking && old.byMap)
    check(old.keep.seen == 2.0 && old.keep.accuracy(420.0, HEAD) == null)
    check(old.keep.bodies.zip(survey.bodies).all { (a, b) -> norm(sub(a.p, b.p)) < 1e-8 })
    fun solution(sd: Double, by: Move = Move.NONE, exact: Boolean = false) =
        Recall.Result(listOf(Recall.Way(by, listOf(0), Recall.Spread(.018, sd), .0)), exact)
    val rough = solution(.065)
    check(old.preferMap(survey, rough, 421.0, HEAD))
    check(!old.preferMap(survey, solution(.01, exact = true), 421.0, HEAD))
    val far = slip(.0, .4, .0, .0)
    check(!old.preferMap(survey, solution(.065, far), 421.0, HEAD))
    val ambiguous = Recall.Result(solution(.065, far).ways + rough.ways)
    check(old.preferMap(survey, ambiguous, 421.0, HEAD))
    check(old.keep.seen == 2.0)
    old.unmoved(422.0, 0)
    check(!old.checking && !old.byMap && old.keep.seen == 422.0)
    val recent = TrackedFit(Unit, survey, 1.0, HEAD)
    for (t in listOf(3.0, 6.0, 9.0)) {
        check(recent.resume(survey, t, HEAD))
        check(recent.keep.seen == 1.0 && recent.checking)
    }
    recent.recheck(11.0)
    check(!recent.resume(survey, 12.0, HEAD))
    check(!TrackedFit(Unit, survey, 1.0, HEAD, rough).resume(survey, 2.0, HEAD))
}
