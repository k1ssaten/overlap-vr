package io.github.haor.overlap.core

/** The values do not matter for the rules. */
internal val REST = CameraRest(display = 2.5, poses = 1.0)

/**
 * One visit on a clock of its own; the display and the sleep are scripts. Gives all times when the
 * cameras may open.
 */
private fun opens(
    until: Double,
    on: (Double) -> Boolean,
    slept: (Double) -> Double = { 0.0 },
    runs: (Double) -> Boolean = { true },
    poses: (Double) -> Boolean = on,
): List<Double> {
    val w = Wake(REST)
    val out = ArrayList<Double>()
    for (k in 0..(until / .01).toInt()) {
        val t = 1000 + k * .01
        val s = k * .01
        if (!runs(s)) continue
        if (poses(s)) w.pose(t)
        if (k % 5 == 0) w.look(t, on(s), slept(s))
        if (w.mayOpen(t)) {
            check("never while the display is off", on(s)) { "at $s" }
            out += s
        }
    }
    return out
}

internal fun cameras() {
    delayedClock()
    fun first(name: String, want: Double, got: List<Double>, after: Double = 0.0) {
        val t = got.firstOrNull { it >= after } ?: Double.NaN
        check(name, t >= want - 1e-9 && t < want + .2) { "$t, not $want" }
    }
    first("the start of the app counts as waking", 2.5, opens(9.0, { true }))
    // Off from 10 to 70 s, as when the headset is taken off.
    val night = opens(90.0, { it < 10 || it >= 70 })
    first("after a sleep", 72.5, night, 10.0)
    check("closed all the time before", night.none { it in 10.0..72.49 })
    // On for 2 s, off again, on again.
    val short = opens(60.0, { it < 10 || it in 20.0..22.0 || it >= 25 })
    first("a short wake does not count", 27.5, short, 10.0)
    // The headset slept while nobody looked: this app stood still, or only the clocks tell it.
    val still = opens(60.0, { it < 10 || it >= 40 }, runs = { it < 9.9 || it >= 41 })
    first("the app stood still", 43.5, still, 10.0)
    val clock = opens(30.0, { true }, slept = { if (it < 10) 0.0 else 35.0 })
    first("the clocks show a sleep", 12.5, clock, 10.0)
    // The display is on, but the tracking is not back.
    val late = opens(40.0, { it < 10 || it >= 20 }, poses = { it < 10 || it >= 27 })
    first("head poses for 1 s first", 28.0, late, 10.0)
    val jump = Wake(REST)
    for (k in 0..100) {
        jump.look(k * .1, true, 0.0)
        jump.pose(k * .1, jumped = k == 60)
        check("a jump is not lost", !jump.lost(k * .1)) { "$k" }
        check("a jump holds them back", jump.mayOpen(k * .1) == (k in 25..59 || k >= 70)) { "$k" }
    }
    for (k in 101..140) jump.look(k * .1, true, 0.0)
    check("lost without head poses", jump.lost(14.0))
    val new = Wake(REST)
    new.look(1.0, true, 5.0)
    check("a new app loads at once, without cameras", new.mayLoad(1.0, true) && !new.mayOpen(1.0))
    check("but only when a user sees it", !new.mayLoad(1.0, false))
    check("and not on old news", !new.mayLoad(2.5, true))
    new.look(1.2, false, 5.0)
    check("never while the display is off", !new.mayLoad(1.2, true))
    new.look(1.3, true, 5.0)
    check("a wake is not a new app", !new.mayLoad(1.3, true))
    val dark = Wake(REST)
    dark.look(1.0, false, 5.0)
    dark.look(1.1, true, 5.0)
    check("nor is a start in the dark", !dark.mayLoad(1.1, true))
    // The display goes off for a moment after 6 s. The tracking has a gap 0.5 s after the start.
    fun byHand(opened: Boolean): List<Double> {
        val wake = Wake(REST)
        if (opened) wake.openedByHand()
        return (0..140).map { it * .1 }.filter { t ->
            wake.look(t, t !in 6.0..6.3, 0.0)
            if (t !in .05..1.0) wake.pose(t)
            wake.mayOpen(t)
        }
    }
    val inUse = byHand(true)
    check("opened by hand: one second of steady tracking", inUse.first() in 2.0..2.2) { "$inUse" }
    check("a sleep ends that", inUse.first { it > 6 } in 8.8..9.1) { "$inUse" }
    check("else the headset may have just woken up", byHand(false).first() in 2.5..2.6)
    check("no poses, no cameras", opens(60.0, { true }, poses = { false }).isEmpty())
}

/** The worker can lose a time slice between clock reads while the poses keep coming. */
private fun delayedClock() {
    var awake = 0L
    var slept = 2_000_000_000L
    fun sample(vararg delays: Long): SleepTime {
        var i = 0
        return SleepTime.read({ awake }) {
            val boot = awake + slept
            if (i < delays.size) awake += delays[i++] * 1_000_000
            boot
        }
    }
    val wake = Wake(REST)
    fun look(on: Boolean, time: SleepTime) {
        val now = (awake + slept) * 1e-9
        wake.pose(now)
        wake.look(now, on, time.seconds)
    }
    repeat(101) {
        awake += 50_000_000
        look(true, sample())
    }
    val epoch = wake.epoch
    look(true, sample(35))
    awake += 110_000_000
    look(true, sample())
    check(wake.epoch == epoch) { "a delayed clock and its return counted as two sleeps" }
    val wide = sample(80, 45, 60)
    check(wide.width == 45_000_000L && wide.seconds == null)
    look(true, wide)
    val now = (awake + slept) * 1e-9
    check(!wake.current(epoch, now) && !wake.mayOpen(now) && !wake.mayLoad(now, true))
    look(true, sample())
    check(wake.current(epoch, now) && wake.mayOpen(now))
    slept += 21_000_000
    look(true, sample(35))
    look(true, sample())
    check(wake.epoch == epoch + 1 && !wake.paused(epoch))
    check(!wake.mayOpen((awake + slept) * 1e-9))
    look(false, sample(70, 50, 40))
    check(wake.epoch == epoch + 2 && !wake.current(wake.epoch, (awake + slept) * 1e-9))
}

/** A loop once opened the cameras 1200 times in a second. */
internal fun openings() {
    // Each press can make a new look due before the last retry timer runs out.
    val asked = AskedLook()
    val manual = Openings()
    val starts = ArrayList<Double>()
    for (tick in 0..110) {
        val now = tick * .09
        asked.begin(now)
        if (asked.due(now) && manual.begin(now)) {
            starts += now
            manual.end(now)
            asked.tried(now)
        }
    }
    check("no burst after repeated requests", starts.zipWithNext().all { (a, b) -> b - a >= 1 }) {
        "$starts"
    }

    val slow = Openings()
    check(slow.begin(.0))
    check("one owner even during a slow close", !slow.begin(12.0))
    slow.end(12.0)
    check("wait after close, not after the start", !slow.begin(12.1) && slow.begin(13.2))

    val o = Openings()
    val storm =
        (0 until 24_000).count {
            val now = it / 1200.0
            if (!o.begin(now)) return@count false
            o.end(now)
            true
        }
    check("a loop opens the cameras a few times only", storm <= 20) { "$storm" }
    val calm = Openings()
    for (i in 0 until 600) {
        val now = i * 1.2
        check("normal use never waits", calm.begin(now))
        calm.end(now)
    }
}
