package io.github.haor.overlap.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

internal fun halfTurns() {
    for (axis in listOf(vec(0.0, 1.0, 0.0), unit(vec(1.0, -2.0, 3.0)))) {
        for (angle in listOf(PI, PI - 1e-10, PI + 1e-8)) {
            val r = rot(mul(axis, angle))
            check("a half turn survives a round trip", norm(sub(rot(turnOf(r)), r)) < 1e-9)
        }
    }
}

private fun quatOf(r: DoubleArray): DoubleArray {
    val v = turnOf(r)
    val a = norm(v)
    val k = if (a < 1e-9) .5 else sin(a / 2) / a
    return doubleArrayOf(v[0] * k, v[1] * k, v[2] * k, cos(a / 2))
}

/** The outline must stay on the station when the system moves the room in which the app draws. */
internal fun joinedRooms() {
    // The head turns around the neck: first a little, then to the other station and back.
    fun pose(t: Double): Move {
        val far = 2.2 * (1 - cos(max(0.0, t - 6) * .5)) / 2
        val turn = head(vec(0.0, 0.0, 0.0), .1 * sin(.7 * t) + far, .1 * sin(1.1 * t))
        return Move(turn.r, add(vec(.1 * sin(.2 * t), 1.5, 0.0), turn.at(vec(0.0, .1, -.12))))
    }
    val station = vec(.3, 2.7, -2.0)
    for (step in listOf(vec(0.0, 0.0, 0.0), vec(.1, .11, 0.0), vec(0.0, -.6, 0.0))) {
        val between = Move(rot(.12, 0.0, 0.0), vec(0.0, .02, .05))
        val before = Move(rot(0.0, 2.1, 0.0), vec(.4, -1.1, -.7))
        val after = Move(before.r, add(before.p, step))
        val track = PoseTrack()
        val join = Join()
        var worst = 0.0
        for (k in 0..2200) {
            val t = k * .01
            val real = pose(t)
            track.add(t, real.p, quatOf(real.r))
            val room = if (t < 5) before else after
            val shown = room * pose(t - .012) * between
            join.add(t, shown.p, quatOf(shown.r))
            if (k % 200 == 180) join.solve(track)
            if (k % 10 == 0 && t > 3 && t !in 5.0..5.1)
                join.now(track)?.let {
                    worst = max(worst, norm(sub(it.at(station), room.at(station))))
                } ?: check("the rooms are joined", false) { "at $t s" }
        }
        check("the outline after a step of the room", worst < .012) {
            "%.0f mm after a step of %.0f mm".format(1e3 * worst, 1e3 * norm(step))
        }
    }
}

/** During a quick turn a pose that comes late is no jump, and a small jump is not taken for one. */
internal fun joinedInMotion() {
    fun yaw(a: Double) = doubleArrayOf(0.0, sin(a / 2), 0.0, cos(a / 2))
    // Fast turns to and fro. The headset tells the poses 20 ms ahead.
    fun angle(t: Double, rate: Double) = rate / 2.5 * sin(2.5 * t)
    fun place(t: Double, rate: Double) =
        add(vec(.1 * sin(t), 1.5, .0), mv(quatMatrix(yaw(angle(t, rate))), vec(.0, .0, -.1)))
    val station = vec(.0, 2.4, -2.0)
    for (rate in listOf(1.0, 3.0)) for (late in listOf(false, true)) for (jump in
        listOf(.0, -3.0, 3.0)) {
        val track = PoseTrack()
        val join = Join()
        val turned = Move(quatMatrix(yaw(jump * PI / 180)), vec(.0, .0, .0))
        var worst = 0.0
        var least = Int.MAX_VALUE
        for (k in 0..1200) {
            val t = k * .01
            track.add(t, place(t, rate), yaw(angle(t, rate)))
            val room = if (t < 7.5) Move.NONE else turned
            // Every 9th pose comes 30 ms late, and the next ones wait behind it.
            val behind = if (late) max(0, 3 - k % 9) else 0
            val shown = room * Move(quatMatrix(yaw(angle(t + .02, rate))), place(t + .02, rate))
            join.add(t + .01 * behind + 1e-4 * (k % 9), shown.p, quatOf(shown.r))
            if (k % 200 == 180) join.solve(track)
            if (k > 400) least = min(least, join.size)
            // A jump back along the way looks like late poses for the first .1 s.
            if (k > 400 && t !in 7.4..7.7)
                join.now(track)?.let {
                    worst = max(worst, norm(sub(it.at(station), room.at(station))))
                }
        }
        val name = "%.0f rad/s, late %s, jump %.0f deg".format(rate, late, jump)
        check("late poses are no jump", jump != .0 || least > 300) { "$name: $least poses left" }
        check("the outline during a quick turn", worst < .03) {
            "$name: %.0f mm".format(1e3 * worst)
        }
    }
}

/** A new Stage first tells the head in the coordinates of the last one. */
internal fun joinedAfterMove() {
    // The user looks at the first text and hardly moves.
    fun pose(t: Double): Move {
        val turn = head(vec(0.0, 0.0, 0.0), .05 * sin(.7 * t), .04 * sin(1.1 * t))
        return Move(turn.r, add(vec(.02 * sin(.9 * t), 1.5, .0), turn.at(vec(0.0, .1, -.12))))
    }
    val station = vec(.3, 2.7, -2.0)
    val after = Move(rot(0.0, 2.1, 0.0), vec(.4, -1.1, -.7))
    for ((name, before) in
        listOf(
            "turned" to Move(rot(0.0, .9, 0.0), vec(-.2, -1.0, .3)),
            "beside" to Move(after.r, add(after.p, vec(.06, .0, .03))),
        )) {
        val track = PoseTrack()
        val join = Join()
        var worst = 0.0
        for (k in 0..1500) {
            val t = k * .01
            val real = pose(t)
            track.add(t, real.p, quatOf(real.r))
            val room = if (t < 1.4) before else after
            val shown = room * pose(t - .012)
            join.add(t, shown.p, quatOf(shown.r))
            if (k % 200 == 180) join.solve(track)
            if (k % 10 == 0 && t > 4)
                join.now(track)?.let {
                    worst = max(worst, norm(sub(it.at(station), room.at(station))))
                } ?: check("the new Stage is joined", false) { "$name at $t s" }
        }
        val h = join.result!!.head
        check(
            "the poses from before a new Stage do not count",
            worst < .006 && norm(h.p) < .005 && norm(turnOf(h.r)) < .005,
        ) {
            "$name: %.0f mm, head frame %.0f mm %.2f deg"
                .format(1e3 * worst, 1e3 * norm(h.p), norm(turnOf(h.r)) * 180 / PI)
        }
    }
}

/** Small sweeps, a quick look across the room, then a short history at one station again. */
internal fun joinedAtStation() {
    val degree = PI / 180
    fun pose(t: Double): Move {
        val wide = 50 * (1 - cos(2 * (t - 6).coerceIn(.0, PI)))
        val small = 2 + 8 * (.5 - .5 * cos(.7 * t))
        val turn =
            head(vec(.0, .0, .0), degree * (wide + small * sin(2.3 * t)), degree * 2 * sin(t))
        return Move(turn.r, add(vec(.02 * sin(.9 * t), 1.5, .0), turn.at(vec(.0, .1, -.12))))
    }
    val random = java.util.Random(72)
    fun noise(scale: Double) = DoubleArray(3) { random.nextGaussian() * scale }
    val join = Join()
    val track = PoseTrack()
    val station = vec(.0, 1.6, -2.5)
    val before = Move(rot(.0, 2.1, .0), vec(.4, -1.1, -.7))
    val after = Move(before.r, add(before.p, vec(.0, -.02, .0)))
    val errors = ArrayList<DoubleArray>()
    var moved = Double.NaN
    for (k in 0..2000) {
        val t = .01 * k
        val real = pose(t)
        track.add(t, real.p, quatOf(real.r))
        val room = if (k < 1600) before else after
        val shown = room * pose(t + .031 + .002 * random.nextGaussian())
        join.add(t, add(shown.p, noise(.00025)), quatOf(mm(shown.r, rot(noise(.0005)))))
        if (k % 200 == 180) join.solve(track, if (k >= 1180) 2.8 else 25.0)
        if (k >= 180 && k % 3 == 0) {
            val now = checkNotNull(join.now(track))
            val error = mul(sub(now.at(station), room.at(station)), 1e3)
            if (k < 1600) errors += error
            if (k == 1605) moved = norm(error)
        }
    }
    val changes = DoubleArray(errors.size * (errors.size - 1) / 2)
    var at = 0
    for (i in errors.indices) for (j in 0 until i) changes[at++] = norm(sub(errors[i], errors[j]))
    changes.sort()
    val p95 = changes[changes.size * 95 / 100]
    val worst = changes.last()
    val miss = errors.maxOf(::norm)
    val detail = "p95 %.3f, max %.3f, miss %.3f, after step %.3f mm".format(p95, worst, miss, moved)
    check("the outline stays on the station", p95 < 2 && worst < 4 && miss < 4) { detail }
    check("the first usable pose follows a new floor", moved < 4) { detail }
}

/** A headset with a different head frame and floor can teach them on a wide sweep. */
internal fun joinedWithOffset() {
    val frame = Move(rot(.012, -.009, .005), vec(.011, -.007, .012))
    val room = Move(rot(.003, 1.3, .008), vec(.2, 1.0, -.6))
    val track = PoseTrack()
    val join = Join()
    for (i in 0..600) {
        val t = i * .01
        val a = if (i < 300) 1.3 else .03
        val h = head(vec(.12 * sin(t), 1.5, .0), a * sin(2 * t), a * .3 * sin(3 * t))
        track.add(t, h.p, quatOf(h.r))
        val shown = room * h * frame
        join.add(t - .031, shown.p, quatOf(shown.r))
        if (i == 299) join.solve(track)
    }
    val learned = checkNotNull(join.result)
    val short = checkNotNull(join.solve(track, 2.8))
    check(
        "a short look keeps the learned head frame",
        short.moved < 5 &&
            norm(sub(short.head.p, learned.head.p)) < 1e-9 &&
            norm(sub(short.head.r, learned.head.r)) < 1e-9,
    )
    check(
        "a different head frame is learned",
        norm(sub(short.head.p, frame.p)) < .001 &&
            norm(turnOf(mm(short.head.r, transpose(frame.r)))) < .0005,
    )
    val point = vec(.0, 1.5, -2.5)
    check(
        "the learned floor stays put",
        norm(sub(join.now(track)!!.at(point), room.at(point))) < .002,
    )
}

/** The poses of the tracking stop for a moment and come back. The Stage goes on. */
internal fun joinedInPause() {
    val room = Move(rot(.0, .8, .0), vec(.3, -1.0, .5))
    val point = vec(.0, 1.5, -2.5)
    val track = PoseTrack()
    val join = Join()
    var gone = 0
    fun run(from: Double, to: Double, tracks: Boolean = true) {
        for (i in 1..((to - from) * 100).toInt()) {
            val t = from + .01 * i
            val h = head(vec(.05 * sin(t), 1.5, .0), .3 * sin(2 * t), .1 * sin(t))
            if (tracks) track.add(t, h.p, quatOf(h.r))
            val shown = room * h
            join.add(t - .02, shown.p, quatOf(shown.r))
            if (i % 200 == 0) join.solve(track)
            if (join.result == null || i % 3 != 0) continue
            val now = join.held(track, t)
            if (now == null) gone++
            else check("a pause moves nothing", norm(sub(now.at(point), room.at(point))) < .003)
        }
    }
    run(.0, 4.0)
    run(4.0, 6.5, tracks = false)
    run(6.5, 9.0)
    check("the marks stay during a pause", gone == 0) { "$gone" }
    run(9.0, 14.0, tracks = false)
    check("they go when the poses stay away", gone > 0)
    run(14.0, 16.0)
    join.clear()
    check("nothing stays from another world", join.held(track, 16.0) == null)
}
