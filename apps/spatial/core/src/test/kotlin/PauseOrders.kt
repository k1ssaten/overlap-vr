package io.github.haor.overlap.core

private enum class Display {
    Look,
    Stall,
    Off,
    On,
    Sleep,
    Pose,
    Buffered,
    Poll,
}

// The reader, worker and screen receiver can each run first. Check the decision between events,
// too, before the first look has changed the epoch. Five steps include two intervening breaks.
internal fun wakeOrders() {
    fun search(control: Boolean) =
        explore(if (control) "Last break only" else "Display", Display.entries) { path, fail ->
            val wake = Wake(REST)
            var now = 8.0
            var on = true
            var slept = 0.0
            var since = .0
            var look = now
            var sleep = false
            var lastOff = false
            var pending = false
            var epoch = 0L
            for (i in 0..16) {
                wake.look(i * .5, true, .0)
                wake.pose(i * .5)
            }
            var sample = now
            fun look(next: Boolean, clock: Boolean = false) {
                val off = !next || clock
                if (!on || now - look > 1 || off) since = now
                if (on && (off || now - look > 1)) {
                    pending = true
                    lastOff = off
                    sleep = sleep || off
                }
                on = next
                look = now
                wake.look(now, on, slept)
            }
            for (e in path) {
                when (e) {
                    Display.Stall -> now += 1.25
                    Display.Off -> look(false)
                    Display.On -> look(true)
                    Display.Look -> look(on)
                    Display.Sleep -> {
                        if (!on || slept > .0 || sleep) return@explore null
                        slept = 1.0
                        look(true, clock = true)
                    }
                    Display.Pose,
                    Display.Buffered -> {
                        val t = if (e == Display.Buffered) now - .75 else now
                        if (t <= sample) return@explore null
                        sample = t
                        wake.pose(t)
                    }
                    Display.Poll -> {
                        if (!pending || now - look > 1) return@explore null
                        val keep = if (control) !lastOff else wake.paused(epoch)
                        if (keep && sleep) fail("kept across sleep")
                        if (!keep && !sleep) fail("lost a pause")
                        epoch = wake.epoch
                        pending = false
                        sleep = false
                    }
                }
                val current = if (control) epoch == wake.epoch else wake.current(epoch, now)
                if (current && (!on || pending || now - look > 1)) fail("published before decision")
                val open = if (control) current else wake.mayOpen(now)
                if (open && (!on || now - since < 4 || now - look > 1 || now - sample > .5))
                    fail("early camera")
            }
            if (path.size < 5) path else null
        }
    check(
        search(true).keys == setOf("kept across sleep", "published before decision", "early camera")
    )
    val failed = search(false)
    check(failed.isEmpty()) { failed }
}

private enum class Tracking {
    Look,
    Pose,
    Gap,
    Relocate,
    Same,
    Moved,
    Late,
    Timeout,
}

// A stall starts with a known world. The reader can drain its queue before or after the first
// look. Times are in eighths of a second. A second interruption can follow the first comparison.
internal fun pauseOrders() {
    val same = Pause.Comparison(true, .0, .0)
    val moved = Pause.Comparison(true, .005, .0)
    fun search(control: Boolean) =
        explore(if (control) "Unstamped comparison" else "Pause", Tracking.entries) { path, fail ->
            val pause = Pause()
            var at = 0
            var first = -1
            var changes = 0
            var verified = 0
            var movedWorld = false
            var old = -1
            pause.pose(.0)
            pause.watched()
            for (e in path) {
                when (e) {
                    Tracking.Look,
                    Tracking.Timeout -> {
                        if (e == Tracking.Timeout && first < 0) return@explore null
                        val now = if (e == Tracking.Timeout) first + 20 else maxOf(10, at)
                        if (first < 0) first = now
                        val poll = if (control && e == Tracking.Timeout) first else now
                        val room = pause.room(poll / 8.0)
                        val kept = room == Pause.Room.WATCHED || room == Pause.Room.FOUND
                        if (kept && movedWorld) fail("kept a moved world")
                        if (kept && verified < changes) fail("missing comparison")
                        if (kept && at < first) fail("reader behind")
                        if (now - first >= 20 && room != Pause.Room.OTHER) fail("missed deadline")
                        if (room != Pause.Room.UNKNOWN) return@explore null
                    }
                    Tracking.Late -> {
                        if (old < 0 || verified == changes) return@explore null
                        // Replaying a row from the previous gap cannot settle this one.
                        pause.pose((if (control) ++at else old) / 8.0, map = same)
                        old = -1
                    }
                    else -> {
                        if (e == Tracking.Gap || e == Tracking.Relocate) {
                            if (++changes > 2) return@explore null
                        }
                        at += if (e == Tracking.Gap) 10 else 2
                        val map =
                            when (e) {
                                Tracking.Moved -> {
                                    movedWorld = true
                                    moved
                                }
                                Tracking.Same -> {
                                    verified = changes
                                    old = at
                                    same
                                }
                                else -> null
                            }
                        pause.pose(at / 8.0, e == Tracking.Relocate, map)
                        if (control && e == Tracking.Moved) pause.watched()
                    }
                }
            }
            if (path.size < 6) path else null
        }
    check(
        search(true)
            .keys
            .containsAll(listOf("kept a moved world", "missing comparison", "missed deadline"))
    )
    val failed = search(false)
    check(failed.isEmpty()) { failed }
    check(!Pause.Comparison(true, .0, .0017).still)
    check(!Pause.Comparison(false, .0, .0).still)
}
