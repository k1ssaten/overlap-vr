package io.github.haor.overlap.core

private enum class Home {
    Stop,
    Cancel,
    Off,
    Wake,
    Tick,
}

// Wake also observes short sleeps that fall entirely between two checks by Visit.hidden.
// Half-second ticks saturate at ten seconds. A stop can last for any number of ticks.
internal fun absenceOrders() {
    fun search(control: Boolean) =
        explore(if (control) "Stop watching at sleep" else "Home", Home.entries) { path, fail ->
            val wake = Wake(REST)
            val rooms = RoomRequests()
            val id = rooms.ask()
            check(rooms.enter(0, id))
            var now = .0
            var on = true
            var stopped: Double? = null
            var elapsed = 0
            var watching = false
            wake.look(now, true, .0)
            for (e in path) {
                when (e) {
                    Home.Stop -> {
                        if (stopped != null) return@explore null
                        stopped = now
                        watching = true
                    }
                    Home.Cancel -> {
                        if (stopped == null || !on) return@explore null
                        stopped = null
                        watching = false
                        elapsed = 0
                    }
                    Home.Off,
                    Home.Wake -> {
                        if (on == (e == Home.Wake)) return@explore null
                        on = !on
                        elapsed = 0
                    }
                    Home.Tick -> {
                        now += .5
                        if (stopped != null && on) elapsed++
                        if (!on && control) watching = false
                    }
                }
                wake.look(now, on, .0)
                if (e != Home.Tick || stopped == null) continue
                val end = watching && rooms.away(now, stopped, wake.awake(now))
                if (end && elapsed < 20) fail("ended before ten awake seconds")
                if (!end && elapsed >= 20) fail("hidden visit survived wake")
                if (end || elapsed >= 20) return@explore null
            }
            listOf(
                on,
                stopped?.let { minOf(10.0, now - it) },
                minOf(10.0, wake.awake(now)),
                elapsed,
                watching,
            )
        }
    check("hidden visit survived wake" in search(true))
    val failed = search(false)
    check(failed.isEmpty()) { failed }
}

private enum class Transfer {
    Cover,
    Retry,
    LeaveHint,
    StopA,
    StartA,
    ResumeA,
    Off,
    Wake,
    Tick,
    EnterB,
    StartB,
    StartAgain,
}

// A hint can precede StopA or be followed by ResumeA alone. StopA can also mean sleep.
// B may arrive during the three seconds for the request or the ten seconds of grace.
internal fun transferOrders() {
    fun search(control: Boolean) =
        explore(if (control) "Background retries" else "Handoff", Transfer.entries) { path, fail ->
            val rooms = RoomRequests()
            val id = rooms.ask()
            check(rooms.enter(0, id))
            var tries = -1
            var now = 0
            var awake = 10
            var due = 0
            var stopped: Int? = null
            var away = 0
            var held = false
            for (e in path) {
                val front = stopped == null && awake >= 0
                when (e) {
                    Transfer.Cover -> {
                        if (tries >= 0 || rooms.door != 0) return@explore null
                        check(rooms.transfer(false))
                        tries = 3
                    }
                    Transfer.Retry -> {
                        if (tries < 0 || rooms.door != 0) return@explore null
                        when (rooms.handoff(now.toDouble(), front || control, tries)) {
                            RoomRequests.Step.OPEN -> {
                                if (held && front) fail("requested B after leave")
                                if (!front) fail("opened over Home")
                                if (now < due || tries == 0) fail("extra request")
                                tries--
                                due = now + 3
                            }
                            RoomRequests.Step.WINDOW -> {
                                if (held && front) fail("window after leave")
                                if (!front) fail("window over Home")
                                if (tries != 0 || now < due) fail("early fallback")
                                return@explore null
                            }
                            RoomRequests.Step.WAIT ->
                                if (front && !held && now >= due) fail("stuck in handoff")
                        }
                    }
                    Transfer.LeaveHint -> {
                        if (!front || held) return@explore null
                        held = true
                        if (!control) {
                            check(rooms.hold(0, id, on = true))
                            due = now
                            check(!rooms.hold(1, id, on = false))
                            check(rooms.accepts(id, 0) && !rooms.accepts(id, 1))
                            check(rooms.watch(true, false, false, false) == RoomRequests.Watch.NONE)
                        }
                        if (!rooms.accepts(id) || rooms.returning(id)) fail("hint ended visit")
                    }
                    Transfer.StopA -> {
                        if (rooms.door != 0 || stopped != null) return@explore null
                        stopped = now
                        check(
                            rooms.watch(false, false, tries >= 0, false) == RoomRequests.Watch.AWAY
                        )
                    }
                    Transfer.StartA -> {
                        if (rooms.door != 0 || stopped == null || awake < 0) return@explore null
                        stopped = null
                        away = 0
                    }
                    Transfer.ResumeA -> {
                        if (!held || !front) return@explore null
                        if (!control) check(rooms.hold(0, id, on = false))
                        check(rooms.accepts(id, 1))
                        held = false
                    }
                    Transfer.Off -> {
                        awake = -1
                        away = 0
                    }
                    Transfer.Wake -> {
                        if (awake >= 0) return@explore null
                        awake = 0
                    }
                    Transfer.Tick -> {
                        if (awake >= 0) {
                            awake = minOf(10, awake + 1)
                            if (stopped != null && now >= due) away++
                        }
                        now++
                        if (stopped == null) continue
                        val end = rooms.away(now.toDouble(), stopped.toDouble(), awake.toDouble())
                        if (end && away < 10) fail("counted a transfer as Home")
                        if (!end && away >= 10) fail("stopped transfer waited forever")
                        if (end) {
                            rooms.leave(id, back = false)
                            if (rooms.returning(id) || rooms.enter(1, id)) fail("revived a visit")
                            return@explore null
                        }
                    }
                    Transfer.EnterB -> {
                        if (tries !in 0..2 || rooms.door != 0) return@explore null
                        if (held) {
                            if (rooms.enter(1, id)) fail("late B took over Home")
                            return@explore null
                        }
                        if (!rooms.enter(1, id)) fail("lost the new room")
                        stopped = now
                        due = now
                        away = 0
                    }
                    Transfer.StartB -> {
                        if (rooms.door != 1 || awake < 0) return@explore null
                        check(rooms.accepts(id))
                        return@explore null
                    }
                    Transfer.StartAgain -> {
                        if (stopped == null || awake < 0 || rooms.door != 0 || tries !in 0..2)
                            return@explore null
                        // B has a task record but no Activity. The first request can revive that
                        // old Intent. The retry must still admit B for the new visit.
                        rooms.leave(id, back = false)
                        val next = rooms.ask()
                        check(rooms.enter(0, next) && rooms.transfer(false))
                        check(rooms.handoff(now.toDouble(), true, 3) == RoomRequests.Step.OPEN)
                        check(!rooms.enter(1, id))
                        check(!rooms.hold(0, id, on = true))
                        check(rooms.handoff(now + 3.0, true, 2) == RoomRequests.Step.OPEN)
                        check(rooms.enter(1, next))
                        return@explore null
                    }
                }
            }
            listOf(
                rooms.door,
                tries,
                awake,
                maxOf(0, due - now),
                stopped?.let { minOf(13, now - it) },
                away,
                held,
            )
        }
    val control = search(true)
    check("opened over Home" in control && "window over Home" in control)
    check("requested B after leave" in control && "late B took over Home" in control)
    check("window after leave" in control)
    val failed = search(false)
    check(failed.isEmpty()) { failed }
}

private enum class Icon {
    Create,
    NewIntent,
    StopWindow,
    Start,
    Enter,
    StopRoom,
    Resume,
    Fallback,
    Compose,
}

// Two launcher paths: a new Activity or an Intent to the existing one. Count only windows
// that have not been told to finish. A return for a covered guide can precede composition.
internal fun windowOrders() {
    fun search(control: Boolean) =
        explore(if (control) "Keep old window and fallback" else "Icon", Icon.entries) { path, fail
            ->
            val rooms = RoomRequests()
            var windows = 1
            var shown = true
            var request: RoomRequests.Opening? = null
            var plain = false
            var front = false
            var room = false
            var stale = false
            fun busy() = plain || request?.active(room, front) == true
            for (e in path) {
                when (e) {
                    Icon.Create,
                    Icon.NewIntent -> {
                        if (e == Icon.Create) {
                            windows++
                            if (!control || busy()) windows--
                        }
                        if (!busy()) request = null
                        shown = true
                        if (room && !front && request != null) fail("Start unavailable")
                    }
                    Icon.StopWindow -> {
                        if (!shown) return@explore null
                        stale = control && request?.inWindow == true
                        shown = false
                        request = null
                        plain = false
                    }
                    Icon.Start -> {
                        if (!shown || busy() || front) return@explore null
                        val old = rooms.visit
                        if (room) rooms.leave(old, back = false)
                        room = false
                        val id = rooms.ask()
                        request = RoomRequests.Opening(if (stale) null else id)
                        if (rooms.enter(1, old)) fail("old Stage took the new visit")
                    }
                    Icon.Enter -> {
                        val id = rooms.visit ?: return@explore null
                        if (room) return@explore null
                        check(rooms.enter(0, id))
                        front = true
                        room = true
                    }
                    Icon.StopRoom -> {
                        if (!front) return@explore null
                        front = false
                    }
                    Icon.Resume -> {
                        if (!room || front) return@explore null
                        front = true
                    }
                    Icon.Fallback -> {
                        if (!front) return@explore null
                        val id = checkNotNull(rooms.visit)
                        rooms.leave(id)
                        check(rooms.arrived(id))
                        front = false
                        room = false
                        shown = true
                        request = RoomRequests.Opening(null)
                    }
                    Icon.Compose -> {
                        if (request?.inWindow != true) return@explore null
                        request = null
                        plain = true
                    }
                }
                if (windows > 1) {
                    fail("two windows")
                    return@explore null
                }
                if (plain && rooms.visit != null) fail("two guides")
            }
            listOf(shown, request?.inWindow, plain, front, room, rooms.visit != null, stale)
        }
    check(search(true).keys.containsAll(listOf("two windows", "two guides")))
    val failed = search(false)
    check(failed.isEmpty()) { failed }
}

private enum class Door {
    StartA,
    StartB,
    HintB,
    StopA,
    StopB,
    EnterB,
    CoverB,
    Off,
    Wake,
    Return,
    Start,
    Timer,
}

// After the first request for B. onStart and composition can arrive in either order.
// Let the timers run to their end at every prefix. A screen that stays dark may wait for wake.
internal fun doorOrders() {
    fun search(control: Boolean) =
        explore(if (control) "Any Stage can draw" else "Doors", Door.entries) { path, fail ->
            val rooms = RoomRequests()
            val id = rooms.ask()
            check(rooms.enter(0, id) && rooms.transfer(false))
            val started = booleanArrayOf(true, false)
            var on = true
            var moving = true
            var seen = false
            var window = false
            for (e in path) {
                val front = started.any { it }
                val here = started[rooms.door]
                when (e) {
                    Door.StartA -> started[0] = true
                    Door.StartB -> started[1] = true
                    Door.HintB -> {
                        // B can pause before its first composition takes the guide from A.
                        if (!on || !started[1] || rooms.door != 0) return@explore null
                        check(rooms.hold(1, id, on = true) && rooms.enter(1, id))
                        check(!rooms.enter(0, id))
                        check(rooms.handoff(12.0, true, 3) == RoomRequests.Step.WAIT)
                        check(rooms.hold(1, id, on = false))
                        check(rooms.handoff(12.0, true, 3) == RoomRequests.Step.OPEN)
                        return@explore null
                    }
                    Door.StopA -> started[0] = false
                    Door.StopB -> started[1] = false
                    Door.EnterB -> {
                        if (rooms.door == 1) return@explore null
                        check(rooms.enter(1, id))
                        seen = false
                        moving = false
                    }
                    Door.CoverB -> {
                        if (moving || rooms.door != 1) return@explore null
                        moving = true
                        seen = false
                    }
                    Door.Off -> on = false
                    Door.Wake -> on = true
                    Door.Return -> {
                        check(!rooms.arrived("old"))
                        if (!front) window = true
                    }
                    Door.Start -> {
                        if (!window || front) return@explore null
                        rooms.leave(id, back = false)
                        val next = rooms.ask()
                        check(!rooms.arrived(id) && !rooms.enter(0, id) && !rooms.enter(1, id))
                        check(rooms.enter(0, next))
                        return@explore null
                    }
                    Door.Timer -> {
                        if (!on) return@explore null
                        when (rooms.watch(front, if (control) front else here, moving, seen)) {
                            RoomRequests.Watch.AWAY -> {
                                if (front) fail("silent exit in foreground")
                                rooms.leave(id, back = false)
                                check(!rooms.returning(id))
                                return@explore null
                            }
                            RoomRequests.Watch.STAGE -> {
                                if (!here) fail("closed the only visible Stage")
                                started[1 - rooms.door] = false
                                seen = true
                                if (rooms.mayHideWindow(null, seen)) window = false
                                if (window) fail("idle window over guide")
                            }
                            RoomRequests.Watch.WINDOW -> {
                                if (!front) fail("opened over another app")
                                if (here) fail("lost the guide")
                                return@explore null
                            }
                            RoomRequests.Watch.NONE -> {
                                if (moving) {
                                    if (rooms.handoff(12.0, front, 0) != RoomRequests.Step.WINDOW)
                                        fail("handoff has no exit")
                                    return@explore null
                                }
                                if (!seen || !here) fail("no watcher")
                            }
                        }
                    }
                }
                if (!started[rooms.door]) seen = false
            }
            listOf(rooms.door, started.toList(), on, moving, seen, window)
        }
    check("closed the only visible Stage" in search(true))
    val failed = search(false)
    check(failed.isEmpty()) { failed }
}
