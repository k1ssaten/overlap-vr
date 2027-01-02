package io.github.haor.overlap.core

import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.sin

/** Exact stereo readings, with independent head poses. Exercise the real reprojection and solve. */
internal fun recallChecks() {
    val lens = DoubleArray(33)
    for (i in listOf(0, 9)) {
        lens[i] = 850.0
        lens[i + 1] = 850.0
        lens[i + 2] = PW * .5
        lens[i + 3] = PH * STRETCH * .5
    }
    lens[27] = .065
    val rig = Rig(lens, 1.0, image = ImageSize.PICO)
    val shape =
        Shape("2.box", doubleArrayOf(-.04, -.04, .0, .04, -.04, .0, .04, .04, .0, -.04, .04, .0))
    val head = vec(.0, 1.6, .0)
    val left = facing(vec(-1.3, 2.3, -1.7), head)
    val right = facing(vec(1.3, 1.6, 1.7), head)
    val same = Move(rot(.0, PI, .0), DoubleArray(3)) * left
    fun room(vararg bodies: Move) =
        Recall(
            Known(
                rig,
                shape,
                bodies.toList(),
                DoubleArray(bodies.size),
                .0,
                accuracy = Accuracy(.004, .006),
            ),
            .0,
        )
    val jump = Move(rot(.0, 2.85, .0), vec(1.4, -.5, .9))
    val camera = jump.at(head)
    val map = Array(2) { FloatArray(48 * 48 * 2) { if (it % 2 == 0) 0f else -2f } }
    val patch = Patch(580, 365, 460, 490, ByteArray(460 * 490 * 3))
    fun view(
        body: Move,
        t: Double,
        recall: Recall,
        blur: Double = .2,
        shell: Shape = shape,
        floor: Double = Double.NaN,
        eye: DoubleArray = add(camera, vec(.01 * t, .0, .0)),
    ): Recall.Result? {
        val at = jump * body
        val pose = Pose(t, facing(eye, at.p).r, eye, DoubleArray(3), DoubleArray(3))
        val layout = Layout(listOf(Listed("", at.r, at.p)))
        val q = DoubleArray(size(layout))
        at.p.copyInto(q, 3)
        val s = Sight((10 * t).toInt(), pose, listOf(patch, patch), .9)
        val reading = finish(prepare(rig, layout, shape, s, 0, 0, q, null)!!, map, 2.0)
        return recall.add(pose, Judge.Seen(blur, at, shell, obs = reading.obs), floor, true)
    }
    fun burst(k: Move, t: Double, recall: Recall, floor: Double = Double.NaN): Recall.Result? {
        repeat(2) { check(view(k, t + it * .2, recall, floor = floor) == null) }
        return view(k, t + .4, recall, floor = floor)
    }
    val back = room(left, right)
    check("memory cannot place a room", back.result == null)
    repeat(4) {
        check("a lamp has no clear outline", view(left, it * .25, back, 1.5) == null)
        check(
            "different generation",
            view(left, it * .25, back, shell = Shape("1", shape.points)) == null,
        )
        check("duplicate exposure", view(left, 1.0, back) == null)
    }
    check("an old picture cannot complete a burst", view(left, 4.0, back) == null)
    check(view(left, 4.2, back) == null)
    val one = checkNotNull(view(left, 4.4, back))
    check(
        "even a still map cannot override the pictures",
        one.best.stations == listOf(0) && norm(sub(one.best.by.at(head), camera)) < .001,
    )
    check("one station is not a pair", !one.paired && one.ways.size == 1)
    val keep = TrackedFit(Unit, back.placed(one), 4.4, camera, one).keep
    check("only the missing station is due early", keep.wants(1, 8.0) && !keep.wants(0, 8.0))
    check("a lone mount retains yaw uncertainty", keep.error(4.4, camera) >= one.sd)
    check(
        "the second station is in view",
        back.expected(
            Pose(10.0, facing(camera, jump.at(right.p)).r, camera, DoubleArray(3), DoubleArray(3))
        ),
    )
    val lone = checkNotNull(one.accuracy)
    check("a bare outline has no baseline", lone.handError >= .05)
    val second = facing(camera, jump.at(right.p))
    fun pose(t: Double, look: Move = second, speed: Double = .0) =
        Pose(t, look.r, look.p, vec(.0, speed, .0), DoubleArray(3))
    val trigger = RecallTrigger(listOf(.0, .7))
    val wake = Wake(REST)
    val epoch = wake.epoch
    var calls = 0
    fun permit(): Boolean {
        calls++
        return wake.current(epoch, 6.0) && wake.mayOpen(6.0)
    }
    val fresh = room(left, right)
    idleLooks(fresh.known, second) { search, t ->
        repeat(3) { view(right, t + .2 * it, search, eye = camera) }
    }
    // The survey was taken standing. Seated, the same mount is 28 degrees above the head.
    val mount = facing(vec(.0, 1.7, -1.3), head)
    val seated = vec(.0, 1.0, .0)
    val at = pose(6.0, facing(seated, mount.p))
    val away = pose(6.0, facing(seated, vec(-1.0, 1.0, .0)))
    val survey = room(mount, right)
    val placed = TrackedFit(Unit, survey.known, .0, head)
    check(placed.resume(survey.known, 5.0, seated))
    val mapped = RecallTrigger(listOf(.1, .0), placed::shows)
    check(!RecallTrigger(listOf(.1, .0)).due(at, false, survey) { true })
    check(!mapped.due(away, false, survey) { true } && !mapped.tryStation(away, survey))
    check(!mapped.due(at, false, survey) { false })
    check("the seated view reaches the finder", mapped.due(at, false, survey) { true })
    mapped.attempted(at)
    check(mapped.tryStation(at, survey) && !mapped.tryStation(at, survey))
    val waiting = back.resume(awaitPair = true)
    check(waiting.result == null)
    check(burst(right, 12.0, waiting)?.paired == true)
    // A look can end between its answer and the moment when somebody publishes it. The next one
    // must find the pair again. Without an answer it goes on with what has been seen.
    val asked = back.resume(awaitPair = true)
    val cut = asked.resume()
    check(burst(right, 12.0, cut)?.paired == true)
    val next = asked.after(cut.resume())
    check("an answer that nobody knows must not stay", next.result == null)
    check(burst(right, 16.0, next.resume())?.paired == true)
    val seen = asked.resume()
    check(asked.after(seen) === seen)
    check(back.after(back.resume()).result === one)
    // A noisy body turn can cost too much even with the correct pair distance. Nothing
    // has been published while waiting for both stations. A clearer burst can settle it.
    val pending = back.resume(awaitPair = true)
    val biased =
        Move(mm(rot(.0, 7.75 * PI / 180, .0), mm(right.r, rot(5 * PI / 180, .0, .0))), right.p)
    check(burst(biased, 8.0, pending) == null)
    check("an inconclusive turn does not disprove a pending survey", !pending.conflict)
    val turned = Move(mm(rot(.0, 9.1 * PI / 180, .0), right.r), right.p)
    check(burst(turned, 11.0, pending) == null && !pending.conflict)
    check(burst(right, 14.0, pending)?.paired == true)
    val published = back.resume()
    check(burst(biased, 8.0, published) == null && published.conflict)
    val displaced = back.resume(awaitPair = true)
    val shifted = Move(right.r, add(right.p, vec(.4, .0, .4)))
    check(burst(shifted, 8.0, displaced) == null && displaced.conflict)
    check("a span alone cannot identify the moved end", displaced.pushedStation == null)
    val follow = back.resume()
    val down = facing(camera, add(camera, vec(.0, -2.0, -1.0)))
    for (i in 0..60) {
        wake.look(i * .1, true, .0)
        wake.pose(i * .1)
    }
    check(!trigger.due(pose(6.0, down), false, fresh, ::permit))
    check(!trigger.due(pose(6.0, speed = 1.0), true, fresh, ::permit))
    check(trigger.due(pose(6.0, down), true, fresh, ::permit))
    check(trigger.due(pose(6.0), false, fresh, ::permit))
    check(trigger.due(pose(6.0), false, follow, ::permit))
    check("the permission gate runs only for an eligible look", calls == 3)
    val session = Exposure(epoch, { wake.epoch }, { true }, ::permit, { wake.poseReady(6.0, it) })
    check(session.ready())
    wake.look(6.0, false, .0)
    check(!session.submit { error("sleep between probe and submission") })
    calls = 0
    for (search in listOf(fresh, follow)) for (manual in listOf(false, true)) {
        check("every path honours display off", !trigger.due(pose(6.0), manual, search, ::permit))
    }
    check(calls == 4)
    trigger.attempted(pose(6.0))
    check(!trigger.due(pose(6.3), false, fresh) { true })
    check(trigger.due(pose(6.3), true, fresh) { true })
    check(trigger.due(pose(6.3, facing(camera, jump.at(left.p))), false, fresh) { true })
    check(trigger.due(pose(12.0), false, follow) { true })
    check("the same station twice", burst(left, 8.0, back) == null)
    val moved = room(left, right)
    checkNotNull(burst(left, 1.0, moved))
    check(
        "a pushed second station",
        burst(Move(right.r, add(right.p, vec(.4, .0, .4))), 10.0, moved) == null && moved.conflict,
    )
    val two = checkNotNull(burst(right, 14.0, back))
    check(
        "three pictures of the other station settle the turn",
        two.paired &&
            two.best.stations == listOf(0, 1) &&
            norm(sub(two.best.by.at(head), camera)) < .001,
    )
    check("a cancelled session leaves the first sight intact", follow.result === one)
    check(
        "the second station constrains the turn",
        checkNotNull(two.accuracy).handError < lone.handError,
    )
    // The single-outline floor and a shared baseline must survive the same survey.
    for (sd in listOf(.045, .0495, .055, .062)) {
        val survey = Known(rig, shape, listOf(left, right), DoubleArray(2), .0, handSpread = sd)
        val search = Recall(survey, .0)
        val first = checkNotNull(burst(left, 1.0, search))
        check(first.spread.placement >= .055 && first.sd == hypot(sd, first.spread.placement))
        val pair = checkNotNull(burst(right, 5.0, search))
        check(pair.sd == maxOf(sd, pair.spread.placement))
        val fixed = TrackedFit(Unit, search.placed(pair), 5.4, camera, pair)
        val estimate = fixed.keep.estimate(5.4, camera)
        check(!estimate.uncertain && estimate.sd >= sd && estimate.placementSD > .0)
    }
    val twins = room(left, same)
    for (r in listOf(burst(same, 1.0, twins), burst(left, 5.0, twins))) {
        check(
            "indistinguishable stations stay undecided",
            r != null && r.margin < Live.PLAIN && r.ways.size == 2,
        )
    }
    val many = room(left, same, right)
    check(
        "a switched-off station need not be present",
        burst(right, 1.0, many)!!.best.stations == listOf(2),
    )
    val five = room(*Array(5) { Move(rot(.0, it * 2 * PI / 5, .0), DoubleArray(3)) * left })
    check("do not discard a tied fifth order", burst(left, 1.0, five) == null)
    // A normal floor still tells similar mounts apart despite a small error in the body lean.
    val lean = rot(.035, .0, .0)
    val lower = Move(mm(same.r, lean), add(same.p, vec(.0, -.30, .0)))
    val noisy = Move(mm(left.r, lean), left.p)
    val high = checkNotNull(burst(noisy, 1.0, room(left, lower), jump.p[1]))
    check(high.best.stations == listOf(0))
    // Resetting the floor used to turn a valid second station into a conflict or block both.
    for (cm in listOf(0, 5, 10, 15, 17, 19, 25, 40, -19, -40)) {
        val reset = room(left, right)
        val floor = jump.p[1] + cm * .01
        checkNotNull(burst(left, 1.0, reset, floor))
        val pair = checkNotNull(burst(right, 4.0, reset, floor))
        check(pair.paired && !reset.conflict && pair.best.stations == listOf(0, 1))
        check(norm(sub(pair.best.by.at(head), camera)) < .001)
    }
}

/** Count both camera sessions of a short look. The room pictures are usable but never match. */
private fun idleLooks(known: Known, parked: Move, see: (Recall, Double) -> Unit) {
    fun pose(t: Double, x: Double = .0, yaw: Double = .0) =
        Pose(
            t,
            mm(rot(.0, yaw, .0), parked.r),
            add(parked.p, vec(x, .0, .0)),
            DoubleArray(3),
            DoubleArray(3),
        )
    val wall = Backdrop(pose(.0), emptyList(), ByteArray(0), ImageSize.PICO)

    class Visit(val byMap: Boolean = false) {
        val search = Recall(known, backdrops = listOf(listOf(wall), emptyList()))
        val gate = RecallTrigger(listOf(.0, .7), if (byMap) { _ -> null } else null)
        val rooms = ArrayList<Double>()
        val stations = ArrayList<Double>()
        var powered = false

        fun look(p: Pose, manual: Boolean = false, mayOpen: () -> Boolean = { true }): Boolean {
            if (!gate.due(p, manual, search, mayOpen)) return false
            val room = gate.attempted(p) && !manual && !byMap
            val at = if (room) Pose(p.t + .25, p.r, p.p, p.w, p.v) else p
            if (room) {
                rooms += p.t
                gate.saw(at)
            }
            val finder = manual || gate.tryStation(at, search)
            if (finder) stations += at.t
            if (finder && powered) see(search, at.t) else if (!manual) gate.missed()
            return finder
        }
    }

    fun run(path: (Double) -> Pose): Visit {
        val visit = Visit()
        for (ms in 0..238_000 step 95) visit.look(path(ms * .001))
        return visit
    }

    val mapped = Visit(byMap = true)
    val ordinary = Visit()
    val display = Wake(REST)
    for (tick in 0..600) {
        val t = tick * .1
        display.look(t, t >= 10, .0)
        display.pose(t)
        for (v in listOf(mapped, ordinary)) v.look(pose(t, yaw = .03 * t)) { display.mayOpen(t) }
    }
    check(mapped.rooms.isEmpty() && mapped.stations.first() == 12.5)
    check(mapped.stations.size <= ordinary.stations.size && ordinary.rooms.isNotEmpty())
    println(
        "Camera starts in a minute: ${ordinary.stations.size + ordinary.rooms.size} -> ${mapped.stations.size}"
    )

    fun desk() =
        run { pose(it) }
            .also {
                check("the same view gets fewer looks", it.rooms.size == 7 && it.stations.size == 7)
                val gaps = it.rooms.zipWithNext { a, b -> b - a }
                check(
                    "the pauses grow and stop growing",
                    gaps.take(5).zipWithNext().all { (a, b) -> b > a } &&
                        gaps.takeLast(2).all { gap -> gap in 60.0..60.4 },
                )
            }

    val jitter = run { t -> pose(t, x = .0008 * sin(t), yaw = .001 * sin(2 * t)) }
    check(
        "small tracking errors do not restart the search",
        jitter.rooms.size == 7 && jitter.stations.size == 7,
    )

    val late = desk()
    late.powered = true
    val next = (238_000..300_000 step 95).first { late.look(pose(it * .001)) }
    check(
        "a station switched on later is recognized without motion",
        next < 299_000 &&
            late.rooms.size == 8 &&
            late.stations.size == 8 &&
            late.search.result?.best?.stations == listOf(1),
    )

    for (p in listOf(pose(238.1, x = .3), pose(238.1, yaw = .25))) {
        val lifted = desk()
        check("first calm pose after pickup", lifted.look(p))
        check(lifted.rooms.size == 8 && lifted.stations.size == 8)
    }
    val request = desk()
    val wake = Wake(REST)
    val asked = AskedLook().apply { begin(238.1) }
    for (tick in 0..35) {
        val t = (2381 + tick) / 10.0
        wake.look(t, tick >= 10, .0)
        wake.pose(t)
        val found = request.look(pose(t), asked.due(t)) { wake.mayOpen(t) }
        check("the PC gets the first safe look, even during a long pause", found == (tick == 35))
    }
    check(request.rooms.size == 7 && request.stations.size == 8)

    // A seated head can sway and return before the next picture.
    for (turn in listOf(false, true)) {
        val worn = run { t ->
            val sway = sin(2 * PI * t / 3)
            if (turn) pose(t, yaw = .004 * sway) else pose(t, x = .003 * sway)
        }
        check(
            "small movements keep the usual cadence",
            worn.rooms.size == 32 && worn.stations.size == 25,
        )
        check(
            "only the room has an eight per minute budget",
            worn.rooms.zip(worn.rooms.drop(8)).all { (a, b) -> b - a >= 60 },
        )
        check(
            "the finder keeps its own intervals",
            worn.stations.zipWithNext().all { (a, b) -> b - a >= if (b > 120) 20.0 else 5.0 },
        )
    }
}
