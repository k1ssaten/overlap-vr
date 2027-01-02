package io.github.haor.overlap.core

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

/** Script both visits, including a PC that names the stations during the first one. */
internal fun guidedSweeps() {
    earlyMovement()
    val first = Move(Move.NONE.r, vec(.0, .0, -3.0))
    val second = Move(Move.NONE.r, vec(.0, .0, 3.0))
    val layout = Layout(listOf(Listed("a", first.r, first.p), Listed("b", second.r, second.p)))
    val shape = Shape("test", DoubleArray(0))
    fun visit(pcAt: Int, move: Boolean, firstLens: Boolean = false): Double {
        val guide = Guide(if (pcAt == 0) layout else null, firstLens = firstLens)
        var station = 0
        var started = .0
        var drawn = Double.NaN
        var last = .0
        for (i in 0..360) {
            if (i == pcAt && pcAt > 0) guide.layout = layout
            val now = .1 * i
            val elapsed = now - started
            val wide = if (firstLens) .35 else .2
            val x = if (move) wide * kotlin.math.sin(2.1 * elapsed) else .0
            val p = vec(x, .0, .0)
            val target = if (station == 0) first else second
            val head =
                Move(mm(facing(p, target.p).r, rot(.0, .2 * kotlin.math.sin(elapsed), .0)), p)
            val count = min(14, 1 + (elapsed * 5).toInt())
            val measured =
                listOf(
                    Measured(
                        first,
                        if (station == 0) count else 14,
                        .0,
                        last = if (station == 0) now else started,
                    ),
                    Measured(second, if (station == 0) 0 else count, .0, last = now),
                )
            val spotted =
                measured
                    .filter { it.seen > 0 }
                    .map { Spotted(it.at.p, 1.3 + it.seen * .5, .0, it.last!!, it.body, shape) }
            val listed = guide.layout != null
            val cue =
                guide.next(
                    now,
                    head,
                    Progress(
                        if (listed) Live.Phase.ALIGNED else Live.Phase.LOOKING,
                        spotted,
                        if (listed) measured else emptyList(),
                        listed,
                        shape = shape,
                    ),
                )
            check(
                "neither path needs a warning or a walk",
                cue.hint == Hint.NONE && cue.step != Step.WALK,
            )
            val t = cue.targets.first { it.at === target }
            check("one forward bar per station", t.part >= last)
            last = t.part
            if (!move && elapsed < 6) check("a turn is no movement", t.part <= Sweep.OUTLINE + .01)
            check("first the outline, then the movement", (t.reach == null) == (t.outline < 1))
            if (t.outline >= 1 && drawn.isNaN()) {
                check("the outline fills at the speed of the pictures", elapsed in 1.1..1.6) {
                    "$elapsed"
                }
                drawn = now
            }
            if (t.part < 1) continue
            val time = now - drawn
            if (firstLens && move) check("the first lens needs a longer way", time > 1.5) { "$time" }
            check(
                "the way of the head fills the bar, never a turn or the clock",
                if (move) time in 1.0..3.0 else time in 12.0..13.2,
            ) {
                "$pcAt $move $station $time"
            }
            if (station == 1) {
                check(
                    "finish with or without the PC",
                    cue.step == if (listed) Step.DONE else Step.MORE,
                )
                return now
            }
            check("turn after the first bar", cue.step == Step.OTHER)
            station++
            started = now + .1
            drawn = Double.NaN
            last = .0
        }
        error("guide did not finish")
    }
    for (pcAt in listOf(-1, 0, 19)) {
        val moving = visit(pcAt, true)
        val still = visit(pcAt, false)
        check("somebody who cannot move gets there as well", still - moving in 20.0..28.0)
        check("the first visit takes hardly longer", visit(pcAt, true, true) - moving in .0..3.0)
        check("and waits no longer for them", visit(pcAt, false, true) - still in -.2..0.2)
    }

    val guide = Guide(null)
    // A slow movement to one side, with a rest while the outline is missing.
    fun walker(t: Double) =
        Move(Move.NONE.r, vec(.02 * (if (t < 2.5) min(t, 2.1) else t - .4), .0, .0))
    fun see(t: Double, at: Move? = first): Target? {
        val spots = if (at == null) emptyList() else listOf(Spotted(at.p, 3.0, .0, t, at, shape))
        return guide
            .next(t, walker(t), Progress(Live.Phase.LOOKING, spots, emptyList(), false))
            .targets
            .firstOrNull()
    }
    see(.0)
    val jump = Move(first.r, add(first.p, vec(.06, .0, .0)))
    check("a jump hardly fills the outline", see(.1, jump)!!.outline < .05)
    for (i in 2..20) see(i * .1)
    val saved = see(2.1)!!.part
    check("a missing outline pauses the bar", saved > .0 && see(2.3, null)?.part == saved)
    check("a short gap ends without a step back", see(2.5)!!.let { it.known && it.part >= saved })
    check("a complete outline waits for the networks", see(4.6, null)!!.known)
    check("a lost outline goes away", see(5.1, null) == null)
    val back = see(5.2)!!
    check("the complete outline returns at once", back.known && back.outline == 1.0)
    for (i in 53..59) see(i * .1)
    val resumed = see(6.0)!!.part
    check("continue after the outline returns", resumed > saved)
    see(12.0, null)
    check("a longer absence also preserves the bar", see(12.1)!!.part >= resumed)

    val fresh = Guide(layout)
    fun fitted(now: Double, stamp: Double, count: Int): Target {
        val p =
            Progress(
                Live.Phase.ALIGNED,
                emptyList(),
                listOf(Measured(first, count, .0, last = stamp), Measured(second, 0, .0)),
                false,
                shape = shape,
            )
        return fresh.next(now, Move.NONE, p).targets.first()
    }
    for (i in 0..6) fitted(i * .1, i * .1, 5)
    val partial = fitted(.7, .7, 5).part
    check("the outline is on its way", partial in .1..<Sweep.OUTLINE)
    check("repeated polling is not another view", fitted(1.2, .7, 5).part == partial)
    check("discarding an outlier never reverses the bar", fitted(1.3, 1.3, 2).part >= partial)
    check("a stale fit cannot ask for movement", fitted(2.2, 1.3, 2).let { !it.known && it.reach == null })
}

/** The network can confirm a place before, during or after the user moves. */
private fun earlyMovement() {
    val body = Move(Move.NONE.r, vec(.0, .0, -2.0))
    val shape = Shape("box", DoubleArray(0))
    val other = Move(Move.NONE.r, vec(.0, .0, 2.0))
    val done = Spotted(other.p, 7.0, .4, .0, other, shape)
    fun run(confirm: Int, sideways: Boolean, gap: Boolean = false): Cue {
        val guide = Guide(null)
        var place: Place? = null
        var cue: Cue? = null
        for (i in 0..10) {
            val t = i * .2
            val step = .08 * (i - 3).coerceIn(0, 4)
            val head = if (sideways) vec(step, .0, .0) else vec(.0, step, .0)
            val pose = Pose(t, Move.NONE.r, head, DoubleArray(3), DoubleArray(3))
            val ray = sub(body.p, head)
            val shot = Sight(i, pose, emptyList(), .9)
            val spot = Spot(.9, head, unit(ray), norm(ray), shot, emptyList())
            val p = place?.also { it.take(spot) } ?: Place(spot).also { place = it }
            if (i == confirm) p.measured(Judge.Seen(.2, body, shape))
            val missing = gap && i in 4..7
            val seen = if (missing) Spotted(body.p, .6, .0, t, picture = i) else p.spotted()
            val progress = Progress(Live.Phase.LOOKING, listOf(done, seen), emptyList(), false)
            cue = guide.next(t, Move(pose.r, head), progress)
            if (missing || !seen.enoughAlone)
                check(!cue.canFinish && cue.targets.count { it.part >= 1 } == 1)
            if (i == 8 && sideways)
                check(
                    "the full movement is visible on confirmation",
                    cue.targets.first { it.at.p[2] < .0 }.reach?.full == true,
                )
        }
        return checkNotNull(cue)
    }
    for (confirm in listOf(1, 5, 8)) {
        val cue = run(confirm, true)
        check("use the earlier head positions at frame $confirm", cue.canFinish)
        check(cue.targets.count { it.known && it.part >= 1 } == 2)
        check("vertical motion is not a sweep", !run(confirm, false).canFinish)
    }
    check("movement across a finder-only gap counts", run(1, true, gap = true).canFinish)

    // The solver can publish in short batches with long gaps between looks.
    val slow = Sweep(body.p, Move.NONE.p, outlined = true)
    var group: Place? = null
    for (i in 0..80) {
        val t = .2 * i + (i / 10) * 12.0
        val head = vec(.065 * min(4, i), .0, .0)
        val ray = sub(body.p, head)
        val pose = Pose(t, Move.NONE.r, head, DoubleArray(3), DoubleArray(3))
        val spot = Spot(.9, head, unit(ray), norm(ray), Sight(i, pose, emptyList(), .9), emptyList())
        val p = group?.also { it.take(spot) } ?: Place(spot).also { group = it }
        if (i == 1) p.measured(Judge.Seen(.2, body, shape))
        if (i % 10 == 9) slow.captured(p.spotted())
        if (i == 29) check("absence earns no time", slow.part in .85..<1.0)
        if (i == 49) check("short looks still add up", slow.part == 1.0)
    }
}

/** A station left behind with enough usable pictures need not come back into view. */
internal fun completedSweep() {
    val front = Move(Move.NONE.r, vec(.0, .0, -2.0))
    val back = Move(Move.NONE.r, vec(.0, .0, 2.0))
    val guide = Guide(Layout(listOf(Listed("a", front.r, front.p), Listed("b", back.r, back.p))))
    fun show(
        t: Double,
        count: Int,
        steady: Boolean,
        last: Double = t,
        moved: Boolean = false,
    ): Cue {
        val stations =
            listOf(Measured(front, count, .0, last = .0), Measured(back, 12, .0, last = last))
        val centres =
            listOf(front, if (moved) Move(back.r, vec(.0, .0, 2.2)) else back).map {
                Spotted(it.p, 4.0, .0, t, it)
            }
        return guide.next(t, Move.NONE, Progress(Live.Phase.ALIGNED, centres, stations, steady))
    }
    show(.0, 3, false)
    check("let the current sweep finish", show(.3, 8, true).step == Step.HOLD)
    check("idle time alone cannot confirm a fit", show(1.0, 8, true, .3).step != Step.DONE)
    check("wait for the solve to settle", show(1.0, 8, false).step != Step.DONE)
    check("both halves still need four pictures", show(1.1, 7, true).step != Step.DONE)
    check("a stale list needs more views", show(1.1, 8, true, moved = true).step != Step.DONE)
    val ready = show(1.2, 8, true)
    check(
        "the bar catches up with a steady fit",
        ready.step == Step.DONE && ready.targets.all { it.part == 1.0 },
    )
    val lost = show(1.3, 7, true)
    check("a discarded view invalidates completion", lost.step != Step.DONE)
    check("the completed look survives a discarded view", lost.targets.all { it.part == 1.0 })
}

/** A far station jumps in the first pictures, and a dim one gives few of them. Both must end. */
internal fun roughLooks() {
    val at = vec(.0, .4, -5.0)
    val other = Move(Move.NONE.r, vec(.0, .4, 5.0))
    val shape = Shape("test", DoubleArray(0))
    val layout = Layout(listOf(Listed("a", Move.NONE.r, at), Listed("b", Move.NONE.r, other.p)))
    /** Times of the lock and of the full bar. Every second picture shows the station at [odd]. */
    fun look(listed: Boolean, odd: DoubleArray, every: Double): Pair<Double, Double> {
        val guide = Guide(if (listed) layout else null)
        var locked = Double.NaN
        var last = .0
        var picture = -1.0
        var n = 0
        for (i in 0..300) {
            val now = .1 * i
            if (now - picture >= every - 1e-6) {
                picture = now
                n++
            }
            val p = Move(Move.NONE.r, if (n % 2 == 0) odd else at)
            val seen = min(14, n)
            val cue =
                guide.next(
                    now,
                    Move(Move.NONE.r, vec(.15 * sin(now), .0, .0)),
                    Progress(
                        if (listed) Live.Phase.ALIGNED else Live.Phase.LOOKING,
                        listOf(Spotted(p.p, 1.3 + seen * .5, .0, picture, p, shape)),
                        if (listed)
                            listOf(Measured(p, seen, .0, last = picture), Measured(other, 0, .0))
                        else emptyList(),
                        false,
                        shape = shape,
                    ),
                )
            val t = cue.targets.first { it.at === p }
            check("the bar of a rough look never goes back", t.part >= last)
            last = t.part
            if (locked.isNaN() && t.outline >= 1) locked = now
            if (t.part >= 1) return locked to now
        }
        return locked to Double.NaN
    }
    for (listed in listOf(false, true)) {
        val side = add(at, vec(.1, .0, .0))
        for ((odd, every) in listOf(side to .2, at to 1.0, side to 1.0)) {
            val (_, full) = look(listed, odd, every)
            check("a rough look ends", full < if (every > .5) 22.0 else 10.0) {
                "$listed $every $full"
            }
        }
    }
    // Without the list a 2.0 can pass for a 1.0 that is farther away on the same ray.
    val (locked, full) = look(false, mul(at, 1.15), .2)
    check("two readings of the distance do not hold up the outline", locked < 1.6 && full < 8) {
        "$locked $full"
    }
}

/** Only the whole way counts. To which side it goes is up to the user. */
internal fun eitherSide() {
    val at = vec(.0, .0, -2.0)
    fun sweep(way: (Double) -> Double, seconds: Double): Sweep {
        val s = Sweep(at, Move.NONE.p)
        var i = 0
        while (i * .1 < seconds && s.part < 1) {
            val t = i++ * .1
            s.see(t, at, vec(way(t), .0, .0), .0)
        }
        return s
    }
    fun after(t: Double, x: (Double) -> Double) = if (t < 1.5) .0 else x(t - 1.5)
    val still = sweep({ .0 }, 5.0)
    check("the outline alone is not enough", still.part == Sweep.OUTLINE && still.reach!!.width == .0)
    val ways =
        listOf<(Double) -> Double>(
            { min(.31, .2 * it) },
            { -min(.31, .2 * it) },
            { .16 * sin(1.8 * it) },
            // Near the left end the user turns round and goes past the middle.
            { if (it < .5) -.2 * it else -.1 + min(.31, .2 * (it - .5)) },
        )
    for ((k, way) in ways.withIndex()) {
        val s = sweep({ t -> after(t, way) }, 6.4)
        val r = s.reach!!
        check("way $k is long enough", s.part == 1.0 && r.full && r.width >= Sweep.SIDEWAYS)
        check("the ring is closed on way $k", r.covered.run { endInclusive - start } >= 1.0)
    }
    val half = sweep({ t -> after(t) { min(.15, .2 * it) } }, 5.0)
    check("half of the way is half of the ring", abs(half.reach!!.part - .5) < .01) { "${half.part}" }
    check("the ring shows the side", half.reach!!.covered.start == .0)
    // The head already sways while the outline fills. That must not cost a part of the way.
    for (phase in 0..5) {
        val s = sweep({ .16 * sin(2.2 * it + phase) }, 6.5)
        check("somebody who sways from the start gets there", s.part == 1.0) { "$phase ${s.part}" }
    }
    // Who cannot move that far is not stuck.
    val seated = sweep({ t -> after(t) { .05 * sin(2 * it) } }, 16.0)
    check("a small movement is enough in the end", seated.part == 1.0)
}

/**
 * Measured on the headset: the first fit and its first check took seven seconds, while the user
 * still looked at the second station. Its pictures were all there in the end, but the guide had
 * begun the outline and the movement a second time.
 */
internal fun busySolver() {
    val poses = listOf(vec(.0, .6, -2.0), vec(.0, .6, 2.2)).map { Move(Move.NONE.r, it) }
    val shape = Shape("test", DoubleArray(0))
    val guide = Guide(Layout(poses.mapIndexed { k, m -> Listed("s$k", m.r, m.p) }))
    var station = 0
    var since = .0
    var seen = 0
    val drawn = BooleanArray(2)
    val outline = DoubleArray(2)
    var second = Double.NaN
    for (i in 0..300) {
        val now = .1 * i
        val elapsed = now - since
        val head = vec(if (elapsed < 1.4) .0 else -.14 * sin(1.8 * (elapsed - 1.4)), .0, .0)
        val look = Move(facing(head, poses[station].p).r, head)
        if (station == 1 && second.isNaN()) second = now
        val waited = if (second.isNaN()) .0 else now - second
        // Points for the second station stop when the fit begins. The finder goes on.
        val worth = if (station == 0) 1.3 + elapsed * 3 else if (waited < .5) 1.3 + waited else 1.8
        val spots =
            (0..station).map { k ->
                val last = if (k == station) now else since
                Spotted(poses[k].p, if (k == station) worth else 6.0, .1, last, poses[k], shape)
            }
        if (waited > 7) seen = min(14, seen + 1)
        val stations =
            if (waited < 3) emptyList()
            else
                poses.mapIndexed { k, m ->
                    val count = if (k == 0) 12 else if (waited > 7) 13 else 3
                    // The answer still speaks of the pictures from before the calculation.
                    val used = if (k == 0) since else if (waited > 7) now else second + .4
                    val found = if (k == station) now else null
                    Measured(m, count, .24, last = used, found = found)
                }
        val phase = if (stations.isEmpty()) Live.Phase.LOOKING else Live.Phase.ALIGNED
        val cue =
            guide.next(now, look, Progress(phase, spots, stations, seen >= 5, shape = shape))
        for (t in cue.targets) {
            val k = poses.indexOf(t.at)
            check("a complete outline stays", !drawn[k] || t.known && t.outline >= 1) { "$now $k" }
            check("no outline goes back", t.outline >= outline[k]) { "$now $k" }
            outline[k] = t.outline
            if (t.outline >= 1) drawn[k] = true
        }
        if (cue.step == Step.DONE) {
            check("done as soon as the answer rests", waited in 7.0..8.0) { "$waited" }
            return
        }
        if (station == 1 && drawn[1]) {
            check("stay with the second station", cue.step == Step.HOLD && cue.way == Way.AHEAD) {
                "$now ${cue.step} ${cue.way}"
            }
            check("no warning while it calculates", cue.hint == Hint.NONE)
        }
        if (station == 0 && cue.step == Step.OTHER) {
            station = 1
            since = now
        }
    }
    error("the guide did not finish")
}
