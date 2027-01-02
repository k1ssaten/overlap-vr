package io.github.haor.overlap.core

import kotlin.math.PI
import kotlin.math.abs

/** The same turn can leave both centres fixed and move the hand. */
internal fun accuracyChecks() {
    val shown = listOf(.0002, .0053, .0094, .0096, .0124, .0126, .0151, .029, .0524)
    check("steps of 1, then 5", shown.map(::typicalMM) == listOf(1, 5, 9, 10, 10, 15, 15, 30, 50))

    val layout = Layout(listOf(-1.8, 1.8).map { Listed("", Move.NONE.r, vec(it, .0, .0)) })
    val head = DoubleArray(3)
    val n = size(layout)
    fun survey(roll: Double, yaw: Double): Accuracy {
        val q = DoubleArray(n)
        q[3] = -1.8
        val cov = DoubleArray(n * n)
        cov[n + 1] = roll * roll
        cov[0] = yaw * yaw
        val fit = Solution(q, DoubleArray(0), .0, cov, DoubleArray(4))
        return checkNotNull(fit.accuracy(layout, head))
    }
    val still = survey(.0, .0)
    val along = survey(.02, .0)
    val across = survey(.0, .02)
    check(
        "rotation about the pair",
        abs(still.stationError - along.stationError) < 1e-7 && along.handError > still.handError,
    )
    check("rotation about one mount", across.stationError > along.stationError)
    check("a perfect fit still has lens error", still.stationError > .0 && still.handError > .0)

    val bodies = listOf(-2.0, 2.0).map { Move(Move.NONE.r, vec(it, .6, -1.0)) }
    fun room(accuracy: Accuracy?) =
        Known(
            Rig(DoubleArray(33), 1.0, image = ImageSize.PICO),
            Shape("box", DoubleArray(3)),
            bodies,
            DoubleArray(2),
            .0,
            handSpread = .016,
            accuracy = accuracy,
        )
    val initial = Accuracy(.005, .007)
    val saved = Stored(room(initial), .0, 1.5, List(2) { emptyList() }, "").bytes()
    val known = checkNotNull(Stored.read(saved, ImageSize.PICO)).known
    val keep = DriftTracker(known, .0, head)
    val legacy = DriftTracker(room(null), .0, head)
    check(legacy.accuracy(.0, head) == null)
    fun estimate(t: Double) = checkNotNull(keep.accuracy(t, head))
    check(
        estimate(.0).stationError == initial.stationError &&
            estimate(.0).handError == initial.handError
    )
    val later = estimate(120.0)
    check(
        "two minutes without a look",
        later.handError in 0.008..0.015 && later.stationError in 0.007..0.015,
    )
    val pair =
        bodies.flatMapIndexed { i, body ->
            List(3) { Glimpse(i, head, .0, body.p, body.r, .0, .2) }
        }
    for (t in listOf(120.0, 160.0, 240.0)) {
        val before = estimate(t)
        check(keep.take(t, pair, head) == legacy.take(t, pair, head))
        check(keep.error(t, head) == legacy.error(t, head))
        val after = estimate(t)
        check(
            "no step on confirmation",
            abs(before.handError - after.handError) < 1e-6 &&
                abs(before.stationError - after.stationError) < 1e-6,
        )
    }
    check("a recent pair limits drift", estimate(250.0).handError < estimate(600.0).handError)
    keep.leap(250.0, Move(rot(.0, .1, .0), vec(.1, .0, .0)))
    check("a jump needs a fresh look", keep.accuracy(250.0, head) == null)
    keep.hurry(250.0)
    check("after a gap", keep.accuracy(250.0, head) == null)

    // The new location comes from walls. A weak turn affects the stations more than the hand.
    fun walls(yaw: Double): Accuracy {
        val pose = Pose(.0, Move.NONE.r, head, head, head)
        val look = Places.Look(pose, Move.NONE, yaw, .003, head).apply { independent = true }
        val search = Recall(known)
        val result = checkNotNull(search.confirm(listOf(look), Places.Probe()))
        return checkNotNull(search.placed(result).accuracy)
    }
    val clear = walls(.0)
    val unsure = walls(.5 * PI / 180)
    check(clear.handError > initial.handError && clear.stationError > initial.stationError)
    check(unsure.stationError - clear.stationError > unsure.handError - clear.handError)
}
