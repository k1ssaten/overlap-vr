package io.github.haor.overlap.core

import kotlin.math.PI
import kotlin.math.abs

internal fun movedStation() {
    val old =
        listOf(
            Move(rot(-.5, .4, .02), vec(-1.8, 2.4, -1.5)),
            Move(rot(-.6, 3.0, -.01), vec(1.6, 2.4, 1.4)),
        )
    val room = Move(rot(.0, 1.1, .0), vec(3.0, -2.5, .7))
    fun after(by: DoubleArray) =
        miss(old, listOf(room * old[0], room * Move(old[1].r, add(old[1].p, by))))
    check("another origin is no miss", after(vec(0.0, 0.0, 0.0)) < 1e-6)
    // The line between the stations goes along (3.4, 0, 2.9).
    val along = unit(sub(old[1].p, old[0].p))
    for (way in listOf(along, vec(0.0, 1.0, 0.0), unit(vec(-along[2], 0.0, along[0])))) {
        check("a corrected station", after(mul(way, .006)) < .01) { "${after(mul(way, .006))} m" }
        check("a moved station", after(mul(way, .1)) > .03) { "${after(mul(way, .1))} m" }
    }
}

internal fun pairInclination() {
    val line = vec(4.0, .8, .0)
    val room = rot(.0, 1.1, .0)
    val original = mv(room, line)
    val moved = mv(room, add(line, vec(.25, .16, .0)))
    val fit = mul(moved, norm(line) / norm(moved))
    check("a rigid fit can hide changed spacing", changedPair(line, fit, moved))
    check("the other station came first", changedPair(line, fit, mul(moved, -1.0)))
    check(
        "a common range bias alone is inconclusive",
        !changedPair(line, original, mul(original, .94)),
    )
    check("the fit alone is inconclusive", !changedPair(line, fit, mul(original, .94)))
    check("a different height alone can be a tilt", !changedPair(line, fit, fit))
    check(
        "the two estimates must agree on which way",
        !changedPair(line, fit, mv(room, vec(4.3, .6, .0))),
    )
}

internal fun lateJudgement() {
    val pair = listOf(vec(-1.6, .1, -1.5), vec(1.7, .2, -1.7))
    check(
        "one station cannot contradict the list",
        idealRoom(pair, 1).settleLate() == LateAnswer.Accuracy,
    )
    val live = idealRoom(pair, 2)
    check(
        "a clean late pair is exact",
        (live.settleLate() as LateAnswer.Ready).progress.known!!.exact,
    )
    val r = live.result!!
    // The independent readings can arrive after the guide published its last preview.
    for (p in live.sight.places) p.measured(Judge.Seen(.0, Move(Move.NONE.r, p.at), live.shape!!))
    fun answer() = live.judgeLate(r, live.missing(r, 0, 0))
    live.halves[0] = .5
    check("a live survey would still ask for more views", !live.sound)
    val progress = (answer() as LateAnswer.Ready).progress
    val keep = DriftTracker(progress.known!!, .0, Move.NONE.p)
    check(
        "a late sweep can restore tracking but must ask for a better measurement",
        progress.trackable && !keep.exact && !keep.estimate(.0, Move.NONE.p).uncertain,
    )
    live.halves[1] = 20.0
    check("a shift between halves needs another sweep", answer() == LateAnswer.Accuracy)
    live.halves[1] = .0
    live.halves[0] = 1.0
    check("a large turn needs another sweep", answer() == LateAnswer.Accuracy)
    live.halves[0] = .5
    for (k in pair.indices) {
        tv(live.layout.stations[k].r, vec(.0, .04, .0)).copyInto(r.solution.q, 6 + 3 * k)
    }
    check("a common turn can hide a moved station", answer() == LateAnswer.Accuracy)
    r.solution.q.fill(.0, 6, 12)
    val place = live.sight.places.last()
    val moved = Move(Move.NONE.r, add(place.at, vec(.25, .0, .0)))
    repeat(2) { place.measured(Judge.Seen(.0, moved, live.shape!!)) }
    check("the observed spacing contradicts the list", answer() == LateAnswer.ListMismatch)
    val narrow = idealRoom(listOf(vec(-.4, .0, -2.0), vec(.4, .0, -2.0)), 2)
    check("a short baseline is a measurement problem", narrow.settleLate() == LateAnswer.Accuracy)
}

internal fun uncertainTurn() {
    val live = idealRoom(listOf(vec(0.0, 0.0, -2.0), vec(0.0, 0.0, 2.0)), 2)
    check("well constrained pair", live.settle())
    val r = live.result!!
    val c = r.solution.cov!!
    // A one-degree uncertainty about a station two metres away gives 35 mm at the head.
    c.fill(0.0)
    c[0] = (PI / 180) * (PI / 180)
    check("small station error does not imply a steady room", !live.sound)
    fun initial() = DriftTracker(live.known()!!, 0.0, Move.NONE.p).error(0.0, Move.NONE.p)
    val far = initial()
    check("hand spread includes the reach of the arm", r.solution.handSpread(Move.NONE.p)!! > .046)
    // The same yaw uncertainty about the user is harmless at that point.
    val p = live.place(0)!!
    val delta = cross(vec(0.0, 1.0, 0.0), p)
    val shift = DoubleArray(r.q.size)
    shift[0] = 1.0
    delta.copyInto(shift, 3)
    for (i in shift.indices) for (j in shift.indices) c[i * shift.size + j] =
        c[0] * shift[i] * shift[j]
    check("include covariance between turn and translation", live.sound)
    check(
        "a turn about the head still moves a hand",
        r.solution.handSpread(Move.NONE.p)!! in 0.012..0.013,
    )
    check("the pivot stays at the head", live.known()!!.initialVariance!! < .001 * .001)
    check("the reported error follows the hand", far > .046 && initial() in 0.012..0.013)
}

internal fun gravityAboutPair() {
    val first = Listed("a", rot(.2, -.7, .1), vec(1.0, 2.0, 1.0))
    val second = Listed("b", rot(.4, 2.3, -.2), vec(5.0, 2.4, 1.0))
    val pair = Layout(listOf(first, second))
    val deg = PI / 180
    fun answer(tilt: Double, common: Double): Solution {
        val q = DoubleArray(size(pair))
        q[0] = PI / 2
        q[2] = -tilt * deg
        first.p.copyInto(q, 3)
        for (k in 0..1) {
            tv(pair.stations[k].r, vec(common * deg, 0.0, 0.0)).copyInto(q, 6 + 3 * k)
        }
        val c = DoubleArray(q.size * q.size)
        c[2 * q.size + 2] = .2 * deg * deg
        return Solution(q, DoubleArray(0), 0.0, c, DoubleArray(0))
    }
    val fit = answer(.1, .02)
    val before = fit.q.copyOf()
    val after = fit.withGravity(pair)
    check("weak evidence about the line favours up", abs(after[2]) < .05 * deg)
    check("leave the next solve its starting point", fit.q.contentEquals(before))
    for (k in 0..1) {
        check(
            "gravity keeps centre $k",
            norm(sub(stationPlace(before, pair, k), stationPlace(after, pair, k))) < 1e-10,
        )
        check(
            "gravity keeps outline $k",
            norm(sub(stationTurn(before, pair, k), stationTurn(after, pair, k))) < 1e-10,
        )
    }
    val leaning = answer(.3, .3)
    check(
        "shared outline bias must not amplify a lean",
        abs(leaning.withGravity(pair)[2] - leaning.q[2]) < .0001 * deg,
    )
    val sloping = answer(.5, .0)
    sloping.q[1] = .8 * deg
    check("the height difference supports a real lean", sloping.withGravity(pair)[2] < sloping.q[2])
    sloping.q[1] = .1 * deg
    sloping.cov!![sloping.q.size + 1] = .04 * deg * deg
    check(
        "an uncertain height cannot amplify tilt",
        abs(sloping.withGravity(pair)[2]) <= abs(sloping.q[2]),
    )
}

internal fun measuredSlope() {
    val layout =
        Layout(
            listOf(
                Listed("a", Move.NONE.r, Move.NONE.p),
                Listed("b", Move.NONE.r, vec(4.0, .0, .0)),
            )
        )
    val q = DoubleArray(size(layout))
    val n = q.size
    val cov = DoubleArray(n * n)
    val fit = Solution(q, DoubleArray(0), .0, cov, DoubleArray(0))
    val deg = PI / 180
    val head = vec(2.0, .0, 1.0)
    q[2] = 2.2 * deg
    check("the measured height accounts for the slope", fit.tiltAtHand(layout, head)!! < 1e-8)
    cov[2 * n + 2] = deg * deg
    check("uncertain heights cannot confirm a tilt", fit.tiltAtHand(layout, head) == null)
    cov.fill(.0)
    q[8] = -q[2]
    check("a moved station can mimic a slope", fit.tiltAtHand(layout, head) == null)
    q[8] = .0
    q[6] = 2.0 * deg
    val near = fit.tiltAtHand(layout, Move.NONE.p)!!
    val far = fit.tiltAtHand(layout, head)!!
    check("the free turn matters more away from the station line", near < .025 && far > .059)
    q[2] = .0
    q[1] = 2.2 * deg
    check(
        "two stations cannot confirm a turn about their line",
        fit.tiltAtHand(layout, head) == null,
    )
}

internal fun narrowPair() {
    for (width in listOf(.4, .8)) {
        val live = idealRoom(listOf(vec(-width / 2, .0, -2.0), vec(width / 2, .0, -2.0)), 2)
        check("a narrow pair needs another viewpoint", !live.settle())
        val answer = live.result!!
        // Even perfectly repeatable pictures from one viewpoint can share a depth bias.
        answer.solution.cov!!.fill(0.0)
        check("a small covariance alone cannot validate the narrow pair", !live.sound)
        val sample = answer.used.first().second
        val head = vec(.4, .0, .0)
        repeat(10) { i ->
            val point = live.place(i % 2)!!
            val pose =
                Pose(10 + i * .4, facing(head, point).r, head, DoubleArray(3), DoubleArray(3))
            val sight = Sight(30 + i, pose, sample.eyes, .9)
            val ray = sub(point, head)
            live.feed(listOf(Spot(.9, head, unit(ray), norm(ray), sight, emptyList())))
        }
        check("a lateral step helps only a distinguishable pair", live.sound == (width == .8))
    }
}
