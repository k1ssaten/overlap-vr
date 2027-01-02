package io.github.haor.overlap.core

import kotlin.math.PI

/**
 * A headset on a clock of its own. The display, the head and the faults are scripts. The guards of
 * the cameras are those of the app, and a session opens in the same order as in Ml.
 */
private class Headset(
    val on: (Double) -> Boolean = { true },
    val tracked: (Double) -> Boolean = on,
    val pose: (Double) -> Pose = { still(it) },
) {
    var now = .0
        private set

    val wake = Wake(REST)
    val openings = Openings()
    val lookout = Lookout()
    val opened = ArrayList<Double>()
    val closed = ArrayList<Double>()
    val pictures = ArrayList<Double>()
    /** A fault that the next session or picture has. */
    var broken: (String) -> Unit = {}
    private var session: Exposure? = null
    private var tick = 0L

    fun step(ms: Long) {
        repeat(ms.toInt()) {
            now = ++tick * .001
            if (tick % 11 == 0L && tracked(now)) wake.pose(now)
            // The worker looks each 45 ms, and the broadcast of the system comes at once.
            if (tick % 45 == 0L || on(now) != on(now - .001)) wake.look(now, on(now), .0)
            if (session != null && !on(now)) dark++
            check("closed soon after the display went off", dark < 120)
        }
    }

    private var dark = 0

    fun awake() = on(now)

    fun mayOpen() = awake() && wake.mayOpen(now)

    inner class Session(private val exposure: Exposure) : Shots {
        private var last = -1.0

        override fun next(): Double? {
            broken("picture")
            step(20)
            if (!exposure.submit { check("never while the display is off", on(now)) }) return null
            broken("stamp")
            val at = (now * 30).toLong() / 30.0
            return if (at == last) Double.NaN else at.also { last = it }
        }

        override fun close() {
            session = null
            dark = 0
            closed += now
            openings.end(now)
        }
    }

    fun open(active: () -> Boolean): Session {
        while (!openings.begin(now)) {
            if (!active()) throw InterruptedException()
            step(50)
        }
        val exposure = Exposure(wake.epoch, { wake.epoch }, active, ::awake, { wake.poseReady(now, it) })
        try {
            if (!exposure.allowed()) throw InterruptedException()
            check("a session needs a display that is on", on(now) && wake.awake(now) >= REST.display)
            opened += now
            broken("session")
        } catch (e: Throwable) {
            openings.end(now)
            closed += now
            throw e
        }
        // The service needs this time for the session. Only the first picture opens the cameras.
        step(200)
        session = exposure
        return Session(exposure)
    }

    /** One held look, as the app starts it. */
    fun look(
        until: Double,
        missing: () -> Boolean = { true },
        hot: Boolean = false,
        pace: FinderPace = FinderPace(),
        ready: () -> Boolean = { true },
        seen: (Double) -> Boolean = { false },
    ) {
        val epoch = wake.epoch
        fun wanted() =
            now < until && awake() && wake.epoch == epoch && lookout.holds(now, missing())
        try {
            HeldCamera(
                    lookout,
                    ::now,
                    ::step,
                    ::wanted,
                    ::mayOpen,
                    { open(::wanted) },
                    { pace.due(pose(now), ready(), hot) },
                    { _, at ->
                        broken("copy")
                        pictures += at
                        pace.taken(pose(at), ready())
                        step(40)
                        pace.judged(seen(at))
                    },
                    {},
                )
                .run()
        } catch (_: InterruptedException) {}
    }

    /** The worker of the app starts another look at once whenever it may. */
    fun play(
        until: Double,
        missing: () -> Boolean = { true },
        seen: (Double) -> Boolean = { false },
    ) {
        while (now < until) {
            if (awake() && wake.current(wake.epoch, now) && lookout.holds(now, missing()))
                look(until, missing, seen = seen)
            step(80)
        }
    }

    val seconds
        get() = opened.indices.sumOf { closed[it] - opened[it] }

    /** The most sessions that began within one second, and within a minute. */
    fun most(span: Double) = opened.maxOfOrNull { a -> opened.count { it in a..<a + span } } ?: 0
}

private fun still(t: Double, yaw: Double = .0, pitch: Double = .0, w: Double = .0) =
    Pose(t, mm(rot(.0, yaw, .0), rot(pitch, .0, .0)), DoubleArray(3), vec(.0, w, .0), DoubleArray(3))

/** One session catches each short sight of a station. */
internal fun heldLook() {
    val glimpses = listOf(9.0, 12.7, 16.1, 20.45, 25.3)
    val a = Headset()
    var back = Double.NaN
    a.play(30.0, missing = { back.isNaN() || a.now < back }, seen = { t -> glimpses.any { t - it in .0.. .6 } })
    check("the cameras open once", a.opened.size == 1) { "${a.opened}" }
    check("as soon as they may", a.opened.single() in 2.5..2.7) { "${a.opened}" }
    for (g in glimpses) {
        val within = a.pictures.count { it - g in .0.. .6 }
        check("three pictures of a sight of 0.6 s", within >= 3) { "$g $within" }
    }
    val rate = a.pictures.zipWithNext { x, y -> y - x }
    check("five a second at most, without a station", rate.count { it < .165 } == 0)
    check(rate.sorted()[rate.size / 2] in .19.. .24) { "${rate.sorted()[rate.size / 2]}" }

    // The answer comes after 11 s. Nothing stays open, and a known place opens nothing for hours.
    val b = Headset()
    b.play(40.0, missing = { b.now < 11 })
    check("closed with the answer", b.opened.size == 1 && b.closed.single() < 11.1) { "${b.closed}" }
    check("a known place costs nothing", !b.lookout.holds(b.now, false))
    val c = Headset()
    c.play(3600.0, missing = { false })
    check(c.opened.isEmpty() && c.pictures.isEmpty())

    // A head that turns gives no picture, and the session goes on.
    val d = Headset(pose = { still(it, w = if (it % 4 < 2) 1.2 else .1) })
    d.play(40.0)
    check(d.opened.size == 1 && d.pictures.all { it % 4 >= 1.9 || it % 4 < .05 }) { "${d.pictures}" }
}

/** Cameras that were opened while the headset slept stayed broken until its next start. */
internal fun heldLookAsleep() {
    val on = { t: Double -> t < 20.013 || t in 50.0..52.5 || t >= 60.0 }
    val a = Headset(on)
    a.play(90.0)
    check("closed at once", a.closed.first() - 20.013 in .0.. .1) { "${a.closed}" }
    check("the pause after each wake", a.opened.size == 2 && a.opened[1] in 62.5..62.8) { "${a.opened}" }
    check("no picture in the dark", a.pictures.none { !on(it) })

    // The display goes off in each step of the opening and of a picture.
    for (ms in 2400..3700 step 13) {
        val off = ms * .001
        val h = Headset({ it < off || it >= 30 })
        h.play(36.0)
        check(h.opened.none { it in off..32.49 } && h.pictures.none { it > off && it < 32.49 }) {
            "$off ${h.opened}"
        }
    }
    // The display is on, and the tracking has a gap.
    val gap = Headset(tracked = { it !in 12.0..13.4 })
    gap.play(30.0)
    check("a short gap does not open them again", gap.opened.size == 1) { "${gap.opened}" }
    check("no picture without a pose", gap.pictures.none { it in 12.6..13.3 }) { "${gap.pictures}" }
}

/** Whatever fails: one session a second at most, and less and less often. */
internal fun heldLookFaults() {
    val faults =
        mapOf<String, (Headset) -> (String) -> Unit>(
            "no session" to { _ -> { if (it == "session") error("service") } },
            "no picture" to { _ -> { if (it == "picture") error("service") } },
            "no copy" to { _ -> { if (it == "copy") error("service") } },
            "interrupted" to { _ -> { if (it == "picture") throw InterruptedException() } },
            "every other session" to
                { h ->
                    { if (it == "session" && h.opened.size % 2 == 1) error("service") }
                },
            "after some pictures" to
                { h ->
                    { if (it == "copy" && h.pictures.size % 7 == 6) h.pictures += .0; error("x") }
                },
        )
    for ((name, fault) in faults) {
        val h = Headset()
        h.broken = fault(h)
        h.play(400.0)
        check("$name: one a second", h.most(1.0) <= 1) { "${h.opened}" }
        check("$name: a minute", h.most(60.0) <= RecallTrigger.PER_MINUTE) { "${h.opened}" }
        check("$name: in the end the short looks take over", h.opened.size <= 8) { "${h.opened}" }
        println("held look, $name: ${h.opened.size} sessions in 400 s, ${h.most(60.0)} in a minute")
    }
    val given = Headset()
    given.broken = { if (it == "session") error("service") }
    given.play(2000.0)
    check("a broken service ends the held look", given.opened.size in 5..8) { "${given.opened}" }

    // One fault in each of many searches, and each place came back. That is no broken service.
    val often = Lookout()
    for (i in 1..10) {
        val t = i * 300.0
        check("search $i may open the cameras", often.lasts(t) && often.mayOpen(t))
        often.opened(t)
        often.failed(t)
        often.closed(t)
        check("not at once again", !often.mayOpen(t + .5))
        often.renew(t + 100)
    }

    // The reason to look comes and goes many times a second.
    val nervous = Headset()
    nervous.play(200.0, missing = { (nervous.now * 7).toInt() % 2 == 0 })
    check(nervous.most(1.0) <= 1 && nervous.most(60.0) <= RecallTrigger.PER_MINUTE) {
        "${nervous.opened}"
    }

    // The service answers with one frozen picture. A session that gives nothing new is replaced.
    val frozen = Headset()
    frozen.broken = { if (it == "stamp") frozen.step(0) }
    val same = object : Shots {
        override fun next(): Double {
            frozen.step(20)
            return Double.NaN
        }

        override fun close() {
            frozen.openings.end(frozen.now)
        }
    }
    var sessions = 0
    HeldCamera(
            frozen.lookout,
            frozen::now,
            frozen::step,
            { frozen.now < 400 && frozen.lookout.lasts(frozen.now) },
            frozen::mayOpen,
            { same.also { sessions++ } },
            { true },
            { _, _ -> error("a frozen picture was used") },
            {},
        )
        .run()
    check("a frozen camera is opened again a few times only", sessions in 3..8) { "$sessions" }
}

/** Two minutes, and then only somebody who turns or looks up gets a look. */
internal fun heldLookEnds() {
    val a = Headset()
    a.play(600.0)
    check("two minutes with open cameras", a.opened.size == 1 && a.seconds in 119.9..120.6) {
        "${a.seconds}"
    }
    // Another wear, or a request of the user, begins again.
    a.lookout.renew(a.now)
    a.play(605.0)
    check(a.opened.size == 2)

    val known =
        Known(
            Rig(DoubleArray(33), 1.0, image = ImageSize.PICO),
            Shape("2.box", DoubleArray(3)),
            listOf(Move(Move.NONE.r, vec(.0, .6, -2.0))),
            DoubleArray(1),
            .0,
        )
    fun looks(missing: Boolean, pose: (Double) -> Pose): List<Double> {
        val search = Recall(known)
        val trigger = RecallTrigger(listOf(.6))
        trigger.missing = missing
        trigger.began(.0)
        val found = ArrayList<Double>()
        for (i in 1210..6000) {
            val p = pose(i / 10.0)
            if (!trigger.due(p, false, search) { true }) continue
            trigger.attempted(p)
            if (trigger.tryStation(p, search)) found += p.t
            trigger.missed()
        }
        return found
    }
    val up = .2
    // The head turns to another wall at 130.05 s and looks up from the desk at 150.05 s.
    val path = { t: Double ->
        when {
            t < 130 -> still(t, pitch = up)
            t < 130.5 -> still(t, yaw = (t - 130) * 2, pitch = up, w = 2.0)
            t < 141 -> still(t, yaw = 1.0, pitch = up)
            t < 150 -> still(t, yaw = 1.0, pitch = -1.0)
            else -> still(t, yaw = 1.0, pitch = up)
        }
    }
    val found = looks(true, path)
    check("a turn gets a look at once", found.any { it in 130.5..130.7 }) { "$found" }
    check("and a look up", found.any { it in 150.0..150.2 }) { "$found" }
    check("a place that is known waits as before", looks(false, path).none { it in 130.5..130.7 })
    val busy = looks(true) { t -> still(t, yaw = (t.toInt() % 6) * PI / 3, pitch = up) }
    check(
        "the looks have a budget",
        // The look each 20 s goes on beside them.
        busy.all { a -> busy.count { it in a..<a + 60 } <= RecallTrigger.PER_MINUTE + 2 },
    ) {
        "$busy"
    }
}

/**
 * Once the place is back, only DriftTracker opens the cameras, by its own clock. A held look before that
 * must not change one of these looks.
 */
internal fun afterReturn() {
    val head = DoubleArray(3)
    val bodies = listOf(vec(-1.5, .7, -1.7), vec(1.6, .5, 1.6)).map { facing(it, head) }
    val known =
        Known(
            Rig(DoubleArray(33), 1.0, image = ImageSize.PICO),
            Shape("2.box", DoubleArray(3)),
            bodies,
            DoubleArray(2),
            .0,
            handSpread = .01,
        )
    val answer =
        Recall.Result(
            listOf(Recall.Way(Move.NONE, listOf(0), Recall.Spread(.01, .012), .0)),
            exact = true,
        )

    fun looks(held: Boolean): Pair<List<Double>, Double> {
        val h = Headset()
        if (held) h.play(40.0, missing = { h.now < 30 })
        while (h.now < 41) h.step(1)
        check(h.opened.size == if (held) 1 else 0)
        val before = h.opened.size
        val spent = h.seconds
        val kept = TrackedFit(Unit, Recall(known).placed(answer), h.now, head, answer)
        while (h.now < 3641) {
            h.step(500)
            // The order of the app: first the search, then the known stations.
            h.play(h.now, missing = { false })
            if (h.lookout.holds(h.now, false)) error("a held look for a known place")
            val due = kept.due(kept.indices, h::now)
            if (due.isEmpty()) continue
            val session = h.open { true }
            repeat(3) {
                session.next()
                h.step(200)
            }
            session.close()
            val seen = due.map { (k, b) -> List(3) { Glimpse(k, head, .0, b.p, b.r, .0, .2) } }
            check(!kept.glance(h.now, seen.flatten(), head).uncertain)
        }
        return h.opened.drop(before) to h.seconds - spent
    }
    val (old, seconds) = looks(held = false)
    val (new, more) = looks(held = true)
    check("the same looks after the return", old.size > 5 && old == new) { "$old $new" }
    check("the same time with open cameras", kotlin.math.abs(more - seconds) < 1e-6) {
        "$seconds $more"
    }
    println("an hour after the return: ${old.size} looks, %.1f s, with or without a held look before".format(seconds))
}

/** A stream begins as soon as the room returns. Neither the wall nor the map needs another wall. */
internal fun afterRoomReturn() {
    val head = DoubleArray(3)
    val bodies = listOf(vec(.0, .0, -2.0), vec(.6, .5, -2.5)).map { facing(it, head) }
    val shape =
        Shape("2.box", doubleArrayOf(-.04, -.04, .0, .04, -.04, .0, .04, .04, .0, -.04, .04, .0))
    val survey = Known(Rig.design(ImageSize.PICO), shape, bodies, DoubleArray(2), .0, handSpread = .018)
    val turns = listOf(120, 90, 150, 240, 150, 90)
    fun openings(
        detail: Boolean,
        asleep: Boolean = false,
        recognized: Boolean = false,
        station: (Double) -> Boolean,
    ): List<Double> {
        val h = Headset(on = { !asleep || it <= 3.0 })
        h.step(3000)
        val start = h.now
        val pose = still(start, yaw = turns.first() * PI / 180)
        val view = Backdrop(pose, emptyList(), ByteArray(0), ImageSize.PICO)
        val search = Recall(survey, backdrops = bodies.map { listOf(view) })
        val look = Places.Look(pose, Move.NONE, .001, .003, head).apply { needsMap = detail }
        check(search.confirm(listOf(look), Places.Probe()) == null)
        val frame = MapFrame(.0, Move.NONE, MapError(.0281, Math.toRadians(.74)))
        val answer = checkNotNull(search.confirmMap(Move.NONE, frame, start))
        check(answer.mapPlacement == detail)
        var kept = TrackedFit(Unit, search.placed(answer), start, head, answer)
        check(kept.keep.next == start + 15.0)
        val trigger = RecallTrigger(emptyList())
        trigger.attempted(pose)
        var checking = true
        h.lookout.renew(start)
        while (h.now < start + 3600) {
            h.step(500)
            val t = h.now - start
            // A station enters view for one second. It may be covered throughout.
            val yaw = if (station(t)) 0 else turns[(t.toInt() / 4) % turns.size]
            val p = still(h.now, yaw = yaw * PI / 180)
            check(!h.lookout.holds(h.now, missing = false))
            val verify = checking && trigger.due(p, false, search, h::mayOpen)
            val visible = kept.due(kept.indices, h::now).filterValues { kept.glance.shows(p, it) }
            if (!verify && (visible.isEmpty() || !h.mayOpen())) continue
            h.open { true }.use { it.next() }
            if (verify) {
                trigger.attempted(p)
                if (!search.expected(p)) continue
                checking = false
                if (recognized) {
                    val fix = Recall.Way(Move.NONE, listOf(0), Recall.Spread(.018, .012), .0)
                    val result = Recall.Result(listOf(fix), exact = true)
                    kept = TrackedFit(Unit, search.placed(result), h.now, head, result)
                } else kept.keep.ask(h.now)
            } else {
                val missed =
                    visible.map { (i, b) ->
                        Glimpse(i, head, .0, b.p, b.r, .0, Double.POSITIVE_INFINITY)
                    }
                kept.glance(h.now, missed, head, survey = survey)
            }
        }
        return h.opened
    }
    fun compare(name: String, recognized: Boolean = false, station: (Double) -> Boolean): Int {
        val walls = openings(false, recognized = recognized, station = station)
        val detail = openings(true, recognized = recognized, station = station)
        println("an hour after the room returned, $name: walls=${walls.size} detail=${detail.size}")
        check("a detail must not keep reopening the cameras", detail == walls)
        return walls.size
    }
    check(compare("out of view") { false } == 0)
    check(compare("once after ten minutes", recognized = true) { it in 600.0..<601.0 } == 1)
    check(compare("covered after ten minutes") { it in 600.0..<601.0 } == 2)
    check(compare("covered") { it >= 24 && it % 24 < 1 } > 1)
    check(openings(true, asleep = true) { true }.isEmpty())
}

/** A station in one picture is followed at once, whatever the pace was. */
internal fun finderPace() {
    val pace = FinderPace()
    fun due(t: Double, hot: Boolean = false, ready: Boolean = true, yaw: Double = .0, w: Double = .0) =
        pace.due(still(t, yaw, w = w), ready, hot)
    check(due(1.0))
    pace.taken(still(1.0), true)
    pace.judged(false)
    check(!due(1.19) && due(1.2))
    check("a hot headset looks less often", !due(1.2, hot = true) && due(1.33, true))
    check("too fast for an outline", !due(3.0, w = .51) && due(3.0, w = .5))
    pace.judged(true)
    for (hot in listOf(false, true)) check(!due(1.16, hot) && due(1.17, hot)) { "follow $hot" }
    // A lamp is no reason for the fast pace for ever.
    repeat(8) { pace.judged(true) }
    check(!due(1.17) && due(1.2) && !due(1.2, hot = true))
    pace.judged(false)
    pace.judged(true)
    check(due(1.17, hot = true))

    // Nothing can look at these pictures yet.
    val cold = FinderPace()
    val kept = ArrayList<Double>()
    for (i in 0..80) {
        val p = still(4 + i * .1, yaw = -i * 1.01 * PI / 180)
        if (cold.due(p, false, false)) {
            cold.taken(p, false)
            kept += p.t
        }
    }
    check("one of each direction waits for the finder", kept == listOf(4.0, 5.0, 6.0)) { "$kept" }
    check("then the usual pace", cold.due(still(12.1), true, false))
}

/** A unit that was refused must not cost time at each start. */
internal fun networkUnits() {
    var now = .0
    val units = Units<String>({ now }) { if (it == "GPU") 600.0 else 10.0 }
    val fast = listOf("NPU", "GPU")
    fun order() = units.order(fast, "CPU")
    fun fails(error: Exception, active: () -> Unit = {}) {
        check(runCatching { units.picture("NPU", active) { throw error } }.isFailure)
    }
    fun burst() = repeat(5) { fails(IllegalStateException()) }

    // A burst can contain just one run. Neither an interruption nor a failed crop is a run.
    burst()
    fails(InterruptedException())
    fails(IllegalStateException()) { throw InterruptedException() }
    check(order() == fast + "CPU")
    repeat(6) {
        runCatching {
            units.picture("NPU", {}) { emptyList<Int>() }
            error("crop")
        }
    }
    burst()
    check("a good picture ended the earlier streak", order().first() == "NPU")
    fails(IllegalStateException())
    check("the next burst can finish the streak", order() == listOf("GPU", "CPU"))
    units.refused("GPU")
    check("a refusal cannot hide the CPU", order() == listOf("CPU"))
    units.refused("CPU")
    check("no immediate loop if all fail", order().isEmpty())
    now = 10.0
    check("a fast unit comes back without a restart", order() == listOf("NPU", "CPU"))
    burst()
    fails(IllegalStateException())
    now = 21.0
    check("a warm-up alone did not reset the pause", order() == listOf("CPU"))
    now = 30.0
    units.picture("NPU", {}) { true }
    units.refused("NPU")
    now = 40.0
    check("a working finder resets the pause", order() == listOf("NPU", "CPU"))
    now = 601.0
    check(order() == fast + "CPU")
    units.refused("GPU")
    now = 1300.0
    check("later each time", "GPU" !in order())
    now = 1802.0
    check("a refused unit gets another chance", order() == fast + "CPU")
}

/** After a wake the networks load while the cameras must still wait. */
internal fun networksAfterWake() {
    val wake = Wake(REST)
    fun run(from: Int, to: Int, on: Boolean, poses: Boolean) {
        for (i in from until to) {
            wake.look(i * .05, on, .0)
            if (poses) wake.pose(i * .05)
        }
    }
    run(0, 200, on = true, poses = true)
    run(200, 1200, on = false, poses = false)
    check(!wake.mayLoad(59.9, false))
    run(1200, 1230, on = true, poses = false)
    check("the display alone proves nothing", !wake.mayLoad(61.45, false))
    run(1230, 1232, on = true, poses = true)
    check("the first pose does", wake.mayLoad(61.55, false) && !wake.mayOpen(61.55))
    run(1232, 1285, on = true, poses = true)
    check("the cameras keep their pause", wake.mayOpen(62.6) && !wake.mayOpen(62.4))
    run(1285, 1290, on = false, poses = true)
    check("never in the dark", !wake.mayLoad(64.45, true))
}

internal fun returnLog() {
    val log = ReturnLog("wake", 100.0, 100.4)
    log.begins()
    log.allowed(104.1)
    log.loaded(103.2, "NPU")
    log.pictured(104.6)
    log.searched(104.6, false)
    log.searched(106.0, true)
    log.compared()
    check("the search goes on", !log.over(missing = true, sameWear = true))
    log.back(106.25, "station")
    log.back(109.0, "other")
    check("the cameras still close", !log.over(missing = false, sameWear = true))
    log.ends(1, 2.2)
    // A measurement has begun meanwhile. It has withdrawn the place and holds the cameras.
    check("the return is over all the same", log.over(missing = true, sameWear = true))
    val line = log.line(170.0, 3)
    check(
        line ==
            "return: from=wake back=station after=6.3 asked=0.4 cameras=4.1 networks=3.2 " +
                "picture=4.6 station=6.0 s; finder=2 on=NPU walls=1 opened=1 for=2.2s heat=3"
    ) {
        line
    }

    // Two looks without an answer, a measurement of the user between them, then the display goes off.
    val none = ReturnLog("lost", 5.0, 5.0)
    for (k in 0..1) {
        none.begins()
        none.ends(1, .5)
    }
    check(!none.over(missing = true, sameWear = true) && none.over(missing = true, sameWear = false))
    val text = none.line(65.0, null)
    check("back=no after=60.0" in text && "opened=2 for=1.0s" in text && text.length < 210) { text }
}
