package io.github.haor.overlap.core

// Replay from the start so the search never needs to clone the production objects.
internal fun <E> explore(
    name: String,
    events: List<E>,
    replay: (List<E>, (String) -> Unit) -> List<Any?>?,
): Map<String, List<E>> {
    val paths = ArrayDeque<List<E>>()
    val seen = mutableSetOf<List<Any?>>()
    val failures = mutableMapOf<String, List<E>>()
    paths.add(emptyList())
    while (paths.isNotEmpty()) {
        val path = paths.removeFirst()
        val state = replay(path) { failures.putIfAbsent(it, path) } ?: continue
        if (seen.add(state)) for (e in events) paths.add(path + e)
    }
    println("$name: ${seen.size} reachable states")
    return failures
}

private enum class RoomEvent {
    EnterA,
    EnterB,
    OldIntent,
    MissingId,
    StartAgain,
    Covered,
    Retry,
    Back,
    Window,
    Timeout,
    Seen,
}

// The first request is from the window. Each handoff sends up to three requests.
// Count outstanding callbacks separately from the two singleTask activities.
private fun rooms(path: List<RoomEvent>, fail: (String) -> Unit): List<Any?>? {
    val requests = RoomRequests()
    var id = requests.ask()
    var previous: String? = null
    val pending = intArrayOf(1, 0)
    val live = mutableSetOf<Int>()
    var left = false
    var active = false
    var attempts = 0
    var window = false
    fun leave() {
        live.remove(requests.leave())
        live.remove(requests.door)
        if (live.isNotEmpty()) fail("previous Stage still open")
        active = false
        attempts = 0
        left = true
    }
    for (event in path) {
        val other = 1 - requests.door
        when (event) {
            RoomEvent.EnterA,
            RoomEvent.EnterB -> {
                val d = if (event == RoomEvent.EnterA) 0 else 1
                if (pending[d] == 0) return null
                pending[d]--
                if (!requests.enter(d, id)) {
                    if (!left) fail("rejected a requested Stage")
                    continue
                }
                if (left) {
                    fail("late Stage restarted the guide")
                    return null
                }
                live.add(d)
                attempts = 0
                active = true
            }
            RoomEvent.OldIntent,
            RoomEvent.MissingId -> {
                val stale =
                    if (event == RoomEvent.MissingId) null else previous ?: "previous process"
                if (requests.enter(other, stale)) fail("stale Intent took over")
            }
            RoomEvent.StartAgain -> {
                if (!left || previous != null) return null
                previous = id
                id = requests.ask()
                pending[0] = 1
                pending[1] = 0
                left = false
                window = false
            }
            RoomEvent.Covered -> {
                if (!active || attempts != 0) return null
                attempts = 1
                if (!requests.transfer(false)) {
                    leave()
                    window = true
                } else {
                    live.remove(other)
                    pending[other]++
                }
            }
            RoomEvent.Retry -> {
                if (attempts !in 1..2) return null
                pending[other]++
                attempts++
            }
            RoomEvent.Back -> {
                if (!active) return null
                leave()
            }
            RoomEvent.Window -> {
                if (attempts != 3) return null
                leave()
                window = true
            }
            RoomEvent.Timeout -> {
                if (!window && (active || left)) return null
                if (!window) requests.leave(id)
                left = true
                window = false
            }
            RoomEvent.Seen -> {
                if (!active || attempts != 0) return null
                live.remove(other)
            }
        }
    }
    return listOf(
        requests.door,
        requests.accepts(id),
        previous != null,
        requests.moves,
        pending.toList(),
        live,
        left,
        active,
        attempts,
        window,
    )
}

private enum class ExitEvent {
    Button,
    Back,
    GiveUp,
    Error,
    Dispose,
    CancelCaller,
    CloseStage,
    CloseFailed,
    WindowArrives,
    OldSeen,
    LateRoom,
    StartAgain,
}

// Start after three transfers. The window is requested before the Stage closes, so a close that
// fails or a cancelled composition cannot lose it. The OS must deliver a requested window. When
// the system itself closes the Stage, the user is in another app and no window may come.
private fun window(path: List<ExitEvent>, fail: (String) -> Unit): List<Any?>? {
    val rooms = RoomRequests()
    val id = rooms.ask()
    check(rooms.enter(0, id))
    repeat(3) { check(rooms.transfer(false) && rooms.enter(1 - rooms.door, id)) }
    var left = false
    var cancelled = false
    var closing = false
    var requested = false
    var visible = false
    var next = false
    var away = false
    for (event in path) {
        when (event) {
            ExitEvent.Button,
            ExitEvent.Back,
            ExitEvent.GiveUp,
            ExitEvent.Error,
            ExitEvent.Dispose -> {
                if (left) return null
                away = event == ExitEvent.Dispose
                rooms.leave(id, back = !away)
                left = true
                closing = event != ExitEvent.GiveUp && !away
                requested = rooms.returning(id)
            }
            ExitEvent.CancelCaller -> {
                if (!left) return null
                cancelled = true
            }
            ExitEvent.CloseStage,
            ExitEvent.CloseFailed -> {
                if (!closing) return null
                closing = false
            }
            ExitEvent.WindowArrives -> {
                if (!requested) return null
                requested = false
                if (rooms.arrived(id)) visible = true
            }
            ExitEvent.OldSeen -> {
                if (left && rooms.mayHideWindow(id, true)) fail("old timer can finish the window")
            }
            ExitEvent.LateRoom -> {
                if (!left) return null
                if (rooms.enter(0, id)) fail("late room can cover the window")
            }
            ExitEvent.StartAgain -> {
                if (!left || next) return null
                rooms.ask()
                next = true
                if (rooms.returning(id) || rooms.arrived(id)) fail("return crossed a new Start")
            }
        }
        if (left && !next && !away && !visible && !(requested && rooms.returning(id)))
            fail("no way back to the window")
        if (away && (requested || visible)) fail("the window comes up over another app")
    }
    return listOf(left, cancelled, closing, requested, visible, next, away, rooms.returning(id))
}

private enum class CameraEvent {
    Open,
    Loaded,
    Failed,
    Gap,
    Resume,
    Ready,
    Submit,
    Disconnect,
    Jump,
    Tracked,
    Off,
    On,
    Leave,
    Close,
    Revoked,
    ServiceGone,
}

// Start a measurement in a warm world. Sleep invalidates that entire measurement, even
// after the display and poses have recovered. The network can load or fail independently.
private fun camera(
    path: List<CameraEvent>,
    fail: (String) -> Unit,
    skipFinalCheck: Boolean = false,
): List<Any?>? {
    val wake = Wake(REST)
    var t = 0.0
    fun tick(dt: Double, on: Boolean, pose: Boolean) {
        t += dt
        wake.look(t, on, 0.0)
        if (pose) wake.pose(t)
    }
    fun warm() = repeat(24) { tick(.5, true, true) }
    warm()
    val epoch = wake.epoch
    var on = true
    var sameWorld = true
    var loaded = false
    var service = true
    var permission = true
    var left = false
    var alive = true
    var session: Exposure? = null
    var hadPicture = false
    var opened = false
    var ready = false
    var signal = CameraEvent.Tracked
    fun active() =
        alive && !left && service && on && !wake.lost(t) && wake.epoch == epoch && sameWorld
    fun permitted() = service && on && permission
    fun poseReady(opened: Boolean) = wake.poseReady(t, opened)
    for (event in path) {
        when (event) {
            CameraEvent.Open -> {
                if (session != null || !active() || !permitted() || !poseReady(false)) return null
                session = Exposure(epoch, { wake.epoch }, ::active, ::permitted, ::poseReady)
                opened = false
            }
            CameraEvent.Loaded -> loaded = true
            CameraEvent.Failed -> loaded = false
            CameraEvent.Ready -> {
                val current = session ?: return null
                if (ready || !active()) return null
                if (current.waitForPicture(hadPicture, 0, false, { loaded }, { false }) == 0L)
                    ready = true
            }
            CameraEvent.Submit -> {
                if (!ready) return null
                // Ml.Graph writes the pipeline seed between Ready and this last check.
                var sent = false
                if (skipFinalCheck) sent = active()
                else {
                    val accepted = checkNotNull(session).submit { sent = true }
                    check(accepted == sent)
                }
                ready = false
                val fault =
                    when {
                        !on || epoch != wake.epoch -> "request across sleep"
                        !permission -> "request after permission withdrawal"
                        left -> "request after Back"
                        !alive || !service || !sameWorld -> "request after the task ended"
                        signal == CameraEvent.Tracked || opened && signal == CameraEvent.Resume ->
                            null
                        opened -> "expired later picture"
                        else -> "expired first picture"
                    }
                if (sent && fault != null) {
                    fail(fault)
                    return null
                }
                if (!sent) {
                    if (fault == null) fail("refused an eligible picture")
                    continue
                }
                hadPicture = true
                opened = true
            }
            CameraEvent.Disconnect -> {
                if (session == null) return null
                session = null
                ready = false
                opened = false
            }
            CameraEvent.Gap -> {
                tick(.6, on, false)
                signal = event
            }
            CameraEvent.Resume -> {
                if (!on || signal != CameraEvent.Gap) return null
                wake.pose(t)
                signal = event
            }
            CameraEvent.Jump -> {
                sameWorld = false
                wake.pose(t, jumped = true)
                signal = event
            }
            CameraEvent.Tracked -> {
                if (!on) return null
                warm()
                signal = event
            }
            CameraEvent.Off -> {
                on = false
                tick(0.0, false, false)
            }
            CameraEvent.On -> {
                if (on) return null
                on = true
                warm()
                signal = CameraEvent.Tracked
            }
            CameraEvent.Leave -> left = true
            CameraEvent.Close -> alive = false
            CameraEvent.Revoked -> permission = false
            CameraEvent.ServiceGone -> service = false
        }
    }
    return listOf(
        session != null,
        opened,
        hadPicture,
        loaded,
        ready,
        on,
        epoch == wake.epoch,
        sameWorld,
        signal,
        wake.lost(t),
        service,
        permission,
        left,
        alive,
    )
}

fun main() {
    pcReplies()
    positionCheck()
    wakeOrders()
    pauseOrders()
    recoveryOrders()
    absenceOrders()
    transferOrders()
    doorOrders()
    windowOrders()
    roomRegressions()
    cameraRegressions()
    calmPictures()
    val rejected =
        explore(
            "Control without the final check",
            listOf(CameraEvent.Open, CameraEvent.Ready, CameraEvent.Gap, CameraEvent.Submit),
        ) { path, fail ->
            camera(path, fail, skipFinalCheck = true)
        }
    check("expired first picture" in rejected) { "the search missed an expired submission" }
    val visits = explore("Visit", RoomEvent.entries, ::rooms)
    val windows = explore("Window", ExitEvent.entries, ::window)
    val pictures = explore("Exposure", CameraEvent.entries) { path, fail -> camera(path, fail) }
    for ((why, path) in visits + windows + pictures) println(
        "FAILED $why: " + path.joinToString(" -> ")
    )
    check(visits.isEmpty() && windows.isEmpty() && pictures.isEmpty()) {
        "callback order checks failed"
    }
}

/** The head turns when the cameras open. The display can go off at any moment of the wait. */
private fun calmPictures() {
    class Look(
        /** The head turns until then, or from time to time. */
        val turning: (Double) -> Boolean,
        val off: Double = 99.0,
        val firstPicture: Double = .0,
    ) {
        val wake = Wake(REST)
        var now = .0
        var asked = Double.NaN
        var pictures = 0

        fun tick(dt: Double) {
            now += dt
            wake.look(now, now < START + off, .0)
            if (now < START + off) wake.pose(now)
        }

        fun run(): String? {
            repeat(120) { tick(.1) }
            now = START
            val epoch = wake.epoch
            val session =
                Exposure(epoch, { wake.epoch }, { true }, { true }, { wake.poseReady(now, it) })
            fun may() = wake.current(epoch, now) && wake.mayOpen(now)
            return calmPicture(
                { now },
                { tick(it / 1000.0) },
                ::may,
                { turning(now - START) },
            ) {
                check(may()) { "a picture after the display went off" }
                check(session.submit { pictures++ })
                asked = now
                tick(.03)
                when {
                    now < START + firstPicture -> Shot.NONE
                    turning(asked - START) -> Shot.TURNING
                    else -> Shot.CALM
                }
            }
        }

        val lasted
            get() = now - START
    }
    val calm = Look({ false })
    check(calm.run() == null && calm.pictures == 1 && calm.lasted < .05)
    val dark = Look({ false }, firstPicture = 9.0)
    check(dark.run() == "clock" && dark.lasted in .6..0.7)
    // The usual case: a short turn. One session is enough, and no picture is wasted meanwhile.
    val short = Look({ it < .9 })
    check(short.run() == null && short.lasted in .9..1.0 && short.pictures == 2)
    val steady = Look({ it > -1 })
    check(steady.run() == "motion" && steady.lasted in 2.0..2.1 && steady.pictures == 1)
    // Many short turns must not extend the wait: calm between the pictures, never during one.
    var flips = 0
    val restless = Look({ flips++ % 2 == 0 })
    check(restless.run() == "motion" && restless.lasted in 2.0..2.1) { "${restless.lasted} s" }
    // Screen-off at each moment of the wait ends it within one pause.
    for (i in 1..199) {
        val off = i * .01
        val sleeping = Look({ true }, off = off)
        check(sleeping.run() == "blocked" && sleeping.lasted <= off + .05) {
            "off after $off s: ended after ${sleeping.lasted} s"
        }
        check(sleeping.pictures == 1)
    }
}

private const val START = 12.0

private fun cameraRegressions() {
    val wake = Wake(REST)
    var now = 12.0
    for (i in 0..120) {
        wake.look(i * .1, true, .0)
        wake.pose(i * .1)
    }
    var wanted = true
    var permission = true
    fun session(active: () -> Boolean = { wanted }) =
        Exposure(
            wake.epoch,
            { wake.epoch },
            active,
            { permission },
            { opened -> wake.poseReady(now, opened) },
        )
    val open = session()
    var requests = 0
    fun take(s: Exposure) = s.submit { requests++ }
    check(take(open))
    // The new session has to wait for the finder. Its first permission expires meanwhile.
    val retry = session()
    var loaded = false
    fun waiting() = retry.waitForPicture(true, 0, false, { loaded }, { false }) > 0
    check(waiting())
    now += .6
    wake.look(now, true, .0)
    loaded = true
    check(waiting() && !take(retry) && requests == 1)
    wake.pose(now)
    check(!take(retry) && take(open))
    repeat(5) {
        now += .5
        wake.look(now, true, .0)
        wake.pose(now)
    }
    check(!waiting() && take(retry))

    // An open session skips only expired poses. Do not warm up for two seconds after a gap.
    for (gap in listOf(.3, .8)) {
        val start = now
        for (i in 1 until (10 * gap).toInt()) {
            now = start + i * .1
            wake.look(now, true, .0)
            check(take(retry) == (i <= 5)) { "gap $gap at tick $i" }
        }
        now = start + gap
        wake.look(now, true, .0)
        wake.pose(now)
        check(take(retry)) { "first pose after $gap" }
    }
    permission = false
    check(!take(retry))
    permission = true
    wanted = false
    check(!take(retry))
    repeat(5) {
        now += .5
        wake.look(now, true, .0)
        wake.pose(now)
    }
    val background = session { true }
    check(take(background))
    // The final display query can finish after the last pose expired.
    var slow = false
    fun display(): Boolean {
        if (slow) {
            now += .6
            wake.look(now, true, .0)
        }
        return true
    }
    val first = session(::display)
    val later = session(::display)
    check(take(later))
    slow = true
    check(!take(later))
    wake.pose(now)
    repeat(5) {
        now += .5
        wake.look(now, true, .0)
        wake.pose(now)
    }
    check(!take(first))
    slow = false
    wake.pose(now)
    check(!take(first) && take(later))
    val sleeping = session {
        wake.look(now, false, .0)
        wake.look(now, true, .0)
        true
    }
    check(!take(sleeping) && !take(background))

    // The app can resume inside the owner's last display check, before any new display report.
    repeat(10) {
        now += .5
        wake.look(now, true, .0)
        wake.pose(now)
    }
    check(session { true }.allowed())
    val afterPause = session {
        now += 5
        !wake.lost(now)
    }
    check(!afterPause.allowed()) { "session created on the old display report" }
}

private fun roomRegressions() {
    val r = RoomRequests()
    val id = r.ask()
    check(r.enter(0, id))
    val live = mutableSetOf(0)
    repeat(8) {
        check(r.transfer(false))
        val next = 1 - r.door
        live.add(next)
        check(r.enter(next, id))
    }
    check(!r.transfer(false))
    live.remove(r.leave())
    live.remove(r.door)
    check(live.isEmpty())

    // Two requests for B. Its first arrival beats Back, its second arrives later.
    val first = r.ask()
    check(r.enter(0, first) && r.transfer(false) && r.enter(1, first))
    r.leave()
    check(!r.enter(1, first) && !r.enter(1, first))

    // All retries time out. The guide continues in the window. B still cannot enter.
    val second = r.ask()
    check(r.enter(0, second) && r.transfer(false))
    r.leave()
    r.leave(second) // The overdue window timer cannot authorize any Stage.
    check(!r.enter(1, second))

    // A fresh Start can reuse a singleTask Activity, but cannot revive the previous Intent.
    val third = r.ask()
    r.leave(second)
    check(!r.enter(0, second) && !r.enter(1, first) && !r.enter(0, null))
    check(r.enter(0, third) && r.enter(0, third))
    val restarted = RoomRequests()
    check(!restarted.enter(0, third))
    val fourth = restarted.ask()
    check(!restarted.enter(0, third) && restarted.enter(0, fourth))

    // A sleep in the middle of a recovery: the window comes after waking, and only in place of the
    // room that it interrupted.
    check(r.waking(.0, true) == RoomRequests.Waking.WAIT)
    check(r.waking(.1, true) == RoomRequests.Waking.WINDOW)
    check(r.waking(9.0, false) == RoomRequests.Waking.WAIT)
    check(r.waking(10.0, false) == RoomRequests.Waking.END)
}

private fun positionCheck() {
    val stage = Move(Move.NONE.r, vec(1.0, .0, .0))
    val last = listOf(Device(1, "left", Move.NONE, 100.0))
    check(rings(last, stage, 100.49).single().p[0] == 1.0)
    check(rings(last, stage, 100.51).isEmpty()) { "a ring survived a stalled connection" }
    check(rings(last, stage, 102.0).isEmpty())
    val current = Device(2, "right", stage, 102.0)
    check(rings(last + current, stage, 102.01).single().p[0] == 2.0)
    check(rings(emptyList(), stage, 102.02).isEmpty())
    check(rings(listOf(current), stage, 102.03).size == 1)
}
