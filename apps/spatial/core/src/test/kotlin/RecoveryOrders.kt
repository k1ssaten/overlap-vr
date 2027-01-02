package io.github.haor.overlap.core

private enum class RecoveryEvent {
    Gap,
    Moved,
    Still,
    Small,
    Timeout,
    Off,
    WakeUp,
    WakeStill,
    Ask,
    Miss,
    SeeFirst,
    SeeSecond,
    Mismatch,
    Reply,
}

// Only the worker and the messages are modelled. The display, pause, search,
// answer uncertainty and PC feedback use the production classes. A remembered
// survey gives candidates, never a current measurement.
internal fun recoveryOrders() {
    for (sd in listOf(.010, .045, .0495, .055, .062)) recoveryOrders(sd)
}

private fun recoveryOrders(sd: Double) {
    val head = vec(.0, 1.6, .0)
    val bodies = listOf(facing(vec(-1.5, 2.3, -1.7), head), facing(vec(1.6, 2.1, 1.6), head))
    val known =
        Known(
            Rig(DoubleArray(33), 1.0, image = ImageSize.PICO),
            Shape("2.box", DoubleArray(3)),
            bodies,
            DoubleArray(2),
            .0,
            handSpread = sd,
        )
    val file = Stored(known, .0, 1.6, List(2) { emptyList() }, "old").bytes()
    val survey = checkNotNull(Stored.read(file, ImageSize.PICO)).known
    val search = Recall(survey)
    val pair =
        Recall.Result(
            listOf(
                Recall.Way(Move.NONE, listOf(0, 1), Recall.Spread(sd, .0105, baseline = true), .0)
            )
        )
    val one =
        bodies.indices.map { k ->
            Recall.Result(listOf(Recall.Way(Move.NONE, listOf(k), Recall.Spread(sd, .055), .0)))
        }
    val expected = if (sd < LOST_SD) "aligned" else "remeasure"
    // A placement against a wall can need a fresh baseline. Repeating the
    // same outline after waking cannot count the other mount from before sleep.
    for (first in bodies.indices) for (second in bodies.indices) for (sleep in
        listOf(false, true)) {
        fun placed(k: Int): TrackedFit<Unit> {
            val result =
                Recall.Result(
                    listOf(Recall.Way(Move.NONE, listOf(k), Recall.Spread(sd, .06), .0)),
                    exact = true,
                )
            return TrackedFit(Unit, search.placed(result), .0, head, result)
        }
        var live = placed(first)
        fun see(k: Int, t: Double): TrackedFit.Check {
            val b = bodies[k]
            return live.glance(
                t,
                List(3) { Glimpse(k, head, .0, b.p, b.r, .0, .2) },
                head,
                survey = survey,
            )
        }
        check(see(first, 1.0).uncertain)
        if (sleep) live = placed(second)
        val pending = sleep || first == second
        check(see(second, 4.0).uncertain == pending)
        if (pending) check(!see(1 - second, 7.0).uncertain)
        check(!live.keep.needsSurvey(90.0) && live.keep.error(7.0, head) >= sd)
        live.recheck(8.0)
        see(first, 9.0)
        check(!see(1 - first, 12.0).uncertain && !live.checking)
    }
    val visited = mutableSetOf<List<Any?>>()
    val failures =
        explore("Recovery", RecoveryEvent.entries) { path, fail ->
            val wake = Wake(REST)
            val pause = Pause()
            val asked = AskedLook()
            var now = .0
            var on = true
            var epoch = 0L
            var waiting = false
            var fit: TrackedFit<Recall.Result>? = null
            var saved: TrackedFit<Recall.Result>? = null
            var receipt = PCReply()
            var measured = 0
            fun warm() {
                repeat(17) {
                    now += .25
                    wake.look(now, true, .0)
                    wake.pose(now)
                    pause.pose(now)
                }
                pause.watched()
            }
            fun clear() {
                fit = null
                measured = 0
                receipt = PCReply()
            }
            fun step(e: RecoveryEvent): Boolean {
                when (e) {
                    RecoveryEvent.Off -> {
                        if (!on) return false
                        on = false
                        wake.look(now, false, .0)
                        saved = fit.takeUnless { waiting }
                        waiting = false
                        clear()
                    }
                    RecoveryEvent.WakeStill,
                    RecoveryEvent.WakeUp -> {
                        if (on) return false
                        on = true
                        if (wake.paused(epoch)) fail("sleep treated as pause")
                        epoch = wake.epoch
                        val back = saved
                        saved = null
                        if (e == RecoveryEvent.WakeStill) {
                            if (back == null) return false
                            now += 2.0
                            repeat(4) { tick ->
                                now += .25
                                wake.look(now, true, .0)
                                wake.pose(now)
                                val map = if (tick == 3) Pause.Comparison(true, .0, .0) else null
                                pause.pose(now, map = map)
                                val found =
                                    pause.afterSleep(now, wake.awake(now)) == Pause.Room.FOUND
                                if (found != (map != null) || wake.mayOpen(now))
                                    fail("premature map or camera")
                            }
                            if (back.resume(survey, now, head)) {
                                fit = back
                                if (back.provisional || !back.checking || back.keep.seen >= now)
                                    fail("unverified wake")
                            } else if (back.first === pair && !back.checking)
                                fail("lost a good fit")
                        }
                        warm()
                    }
                    RecoveryEvent.Gap -> {
                        if (!on || waiting) return false
                        now += 1.25
                        wake.look(now, true, .0)
                        wake.pose(now)
                        pause.pose(now)
                        if (pause.room(now) != Pause.Room.UNKNOWN) fail("unverified map")
                        waiting = true
                        receipt = PCReply("relook")
                    }
                    RecoveryEvent.Moved,
                    RecoveryEvent.Still,
                    RecoveryEvent.Small,
                    RecoveryEvent.Timeout -> {
                        if (!waiting) return false
                        val shift =
                            when (e) {
                                RecoveryEvent.Moved -> .35
                                RecoveryEvent.Small -> .003
                                else -> .0
                            }
                        if (e == RecoveryEvent.Timeout) now += 2.5
                        else
                            repeat(3) {
                                now += .25
                                wake.look(now, true, .0)
                                wake.pose(now)
                                pause.pose(
                                    now,
                                    map = if (it == 2) Pause.Comparison(true, shift, .0) else null,
                                )
                            }
                        when (pause.room(now)) {
                            Pause.Room.FOUND -> {
                                if (e == RecoveryEvent.Timeout || shift > .01)
                                    fail("kept old world")
                                fit?.recheck(now)
                                measured = 0
                            }
                            Pause.Room.OTHER -> clear()
                            else -> fail("unresolved pause")
                        }
                        waiting = false
                        warm()
                        epoch = wake.epoch
                    }
                    RecoveryEvent.Ask -> {
                        if (!on || asked.on) return false
                        asked.begin(now)
                        fit?.keep?.ask(now)
                    }
                    RecoveryEvent.Reply -> {
                        if (!on || waiting || fit == null) return false
                        val current = checkNotNull(fit)
                        val keep = current.keep
                        if (!current.checking && !keep.estimate(now, head).uncertain)
                            receipt =
                                PCReply(if (keep.surveySD >= LOST_SD) "remeasure" else "aligned")
                    }
                    else -> {
                        // Aim and lens detections are inputs. No lookup can bypass the display.
                        val allowed = wake.current(epoch, now) && wake.mayOpen(now)
                        if (!on || waiting) {
                            if (allowed) fail("opened during sleep or pause")
                            return false
                        }
                        if (!allowed) {
                            fail("no way to look")
                            return false
                        }
                        when (e) {
                            RecoveryEvent.Miss -> asked.tried(now)
                            RecoveryEvent.Mismatch -> {
                                clear()
                                asked.ends(AskedLook.End.OFF)
                            }
                            RecoveryEvent.SeeFirst,
                            RecoveryEvent.SeeSecond -> {
                                val k = if (e == RecoveryEvent.SeeFirst) 0 else 1
                                measured = measured or (1 shl k)
                                val old = fit
                                if (old != null && old.first === pair) {
                                    val b = bodies[k]
                                    val seen = List(3) { Glimpse(k, head, .0, b.p, b.r, .0, .2) }
                                    val result = old.glance(now, seen, head)
                                    if (result.renew) receipt = receipt.corrected(now)
                                } else {
                                    val next = if (measured == 3) pair else one[k]
                                    fit = TrackedFit(next, search.placed(next), now, head, next)
                                    receipt = PCReply()
                                }
                                asked.saw(measured.countOneBits())
                                if (measured == 3) asked.ends(AskedLook.End.DONE)
                            }
                            else -> error("unexpected look")
                        }
                    }
                }
                asked.expired(now)
                if (
                    receipt.at(now).word in listOf("aligned", "remeasure") &&
                        (!on || waiting || measured == 0 || fit?.first !== pair)
                )
                    fail("confirmed without a current observation")
                return true
            }
            warm()
            for (e in path) if (!step(e)) return@explore null
            val key =
                listOf(
                    on,
                    waiting,
                    measured,
                    fit?.first,
                    fit?.checking,
                    fit?.byMap,
                    saved?.first,
                    saved?.checking,
                    receipt.word,
                    asked.on,
                    asked.seen,
                    asked.end,
                    asked.due(now),
                )
            if (visited.add(key)) {
                // The display and tracking recover, and both stations become visible in turn.
                if (!on) step(RecoveryEvent.WakeUp)
                if (waiting) step(RecoveryEvent.Timeout)
                step(RecoveryEvent.SeeFirst)
                step(RecoveryEvent.SeeSecond)
                step(RecoveryEvent.Reply)
                if (receipt.word != expected)
                    fail("expected $expected after both stations, got ${receipt.word}")
            }
            if (path.size < 6) key else null
        }
    check(failures.isEmpty()) { failures }
    println("Survey $sd, recovery continuations: ${visited.size}")
}
