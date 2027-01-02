package io.github.haor.overlap.core

internal fun head(at: DoubleArray, yaw: Double, pitch: Double = 0.0) =
    Move(mm(rot(0.0, yaw, 0.0), rot(pitch, 0.0, 0.0)), at)

internal fun directions() {
    val h = head(vec(1.0, 1.6, 2.0), 0.0)
    check("ahead", way(h, vec(1.2, 1.8, 0.0)) == Way.AHEAD)
    check("right", way(h, vec(3.0, 1.6, 1.5)) == Way.RIGHT)
    check("left", way(h, vec(-1.0, 1.6, 1.5)) == Way.LEFT)
    check("behind", way(h, vec(1.2, 1.6, 4.0)) == Way.BEHIND)
    check("up", way(h, vec(1.0, 3.6, .5)) == Way.UP)
    for (x in listOf(-.001, .0, .001)) {
        check("above the head", way(h, add(h.p, vec(x, 1.0, .0))) == Way.UP)
        check("below the head", way(h, add(h.p, vec(x, -1.0, .0))) == Way.DOWN)
    }
    check("high behind the head", way(h, add(h.p, vec(.0, 1.0, .2))) == Way.BEHIND)
    val f = facing(vec(0.0, 2.4, 0.0), h.p)
    val front = mv(f.r, vec(0.0, 0.0, -1.0))
    check("facing", angle(front, sub(h.p, f.p)) < .01) { "${angle(front, sub(h.p, f.p))} deg" }
}

internal fun readingTime() {
    val words = ReadingTime<String>()
    check("first instruction at once", words.show(.0, "look") == "look")
    check("a glimpse cannot clear the words", !words.framing(.05, true))
    repeat(13) { tick ->
        val next = if (tick % 2 == 0) "move" else "look"
        check("time to read", words.show(.09 * (tick + 1), next) == "look")
    }
    check("latest instruction only", words.show(1.26, "nearer") == "nearer")
    check("no delay at the end", words.show(1.27, "done", interrupt = true) == "done")
    check("fresh after an interruption", words.show(1.28, "start") == "start")
    words.clear()
    check("stop moving now", words.show(1.29, "stop") == "stop")
    check(
        "repetition does not renew the timer",
        words.show(2.45, "stop") == "stop" && words.show(2.52, "look") == "look",
    )
    words.clear()
    check("brackets alone", words.framing(3.0, true) && words.framing(3.18, false))
    check("the first bar is visible", !words.framing(3.27, false))
    check(
        "move before the first bar",
        words.framing(4.0, true) && words.show(4.09, "move") == "move",
    )
    words.show(7.0, "move")
    check("brief loss of the lock", words.recent(8.17) && !words.recent(8.26))
    check("a new turn can start at once", words.show(8.26, "turn") == "turn")
    check("a turn needs time to read", words.show(9.43, "move") == "turn")
    words.clear()
    check("no previous move after a question", !words.recent(9.44) && words.shown == null)
}

/** Without a station the guide says so, and does not go on. */
internal fun lost() {
    val g =
        Guide(
            Layout(
                listOf(
                    Listed("a", rot(0.0, 0.0, 0.0), vec(0.0, 0.0, 0.0)),
                    Listed("b", rot(0.0, 3.0, 0.0), vec(3.0, 0.0, 3.0)),
                )
            )
        )
    var c = g.next(0.0, Move.NONE, Progress(Live.Phase.LOOKING, emptyList(), emptyList(), false))
    check("no hint at once", c.hint == Hint.NONE && c.step == Step.FIND)
    c = g.next(16.0, Move.NONE, Progress(Live.Phase.LOOKING, emptyList(), emptyList(), false))
    check("a hint after a while", c.hint == Hint.FAR && c.targets.isEmpty())
}

internal fun briefGlimpse() {
    val guide = Guide(null)
    fun step(now: Double, last: Double): Step {
        val glimpse = Spotted(vec(0.0, 0.0, -2.0), 2.5, 0.0, last)
        val p = Progress(Live.Phase.LOOKING, listOf(glimpse), emptyList(), false)
        return guide.next(now, Move.NONE, p).step
    }
    check("wait through a short interruption", step(3.0, 1.0) == Step.HOLD)
    check("look elsewhere after a glimpse", step(8.0, 1.0) == Step.FIND)
    check("look again when it returns", step(9.0, 9.0) == Step.HOLD)
}

internal fun changedList() {
    val ahead = Move(Move.NONE.r, vec(0.0, 0.0, -2.0))
    val behind = Move(Move.NONE.r, vec(0.0, 0.0, 2.0))
    fun layout(id: String) =
        Layout(listOf(Listed(id, ahead.r, ahead.p), Listed("b", behind.r, behind.p)))
    val guide = Guide(layout("a"))
    fun step(t: Double, count: Int) =
        guide.next(
            t,
            Move.NONE,
            Progress(
                Live.Phase.ALIGNED,
                emptyList(),
                listOf(Measured(ahead, count, .4), Measured(behind, 10, .4)),
                true,
            ),
        )
    for (i in 0..12) step(.5 * i, 0)
    guide.layout = layout("c")
    check(
        "a new name at a missing index gets a look",
        step(7.0, 0).targets.firstOrNull()?.at === ahead,
    )
    check("enough on the new list", step(8.0, 10).step == Step.DONE)
    guide.next(9.0, Move.NONE, Progress(Live.Phase.LOOKING, emptyList(), emptyList(), false))
    check("a new solve needs its own pictures", step(10.0, 4).step == Step.HOLD)
}

/** Four stronger places are behind the user. The one in front is still open. */
internal fun fifthTarget() {
    val ahead = vec(0.0, 0.0, -2.0)
    val found =
        List(4) { Spotted(vec(it - 1.5, 0.0, 2.0), 5.0, .0, 2.0) } + Spotted(ahead, 2.0, .0, 2.0)
    val cue =
        Guide(null).next(2.0, Move.NONE, Progress(Live.Phase.LOOKING, found, emptyList(), false))
    check(
        "show the station the user should hold",
        cue.step == Step.HOLD && cue.targets.first().at.p === ahead,
    )
}

internal fun otherTarget() {
    val seen = vec(0.0, 0.0, -2.0)
    val left = vec(-2.0, 0.0, -1.0)
    val right = vec(2.0, 0.0, 1.0)
    val guide =
        Guide(Layout(listOf(Listed("a", Move.NONE.r, seen), Listed("b", Move.NONE.r, left))))
    fun progress(vararg spotted: Spotted) =
        Progress(Live.Phase.LOOKING, spotted.toList(), emptyList(), false)
    val full = Spotted(seen, 6.0, .0, 1.0, facing(seen, Move.NONE.p))
    val next =
        guide.next(
            2.0,
            Move.NONE,
            progress(full, Spotted(right, 3.0, .0, 2.0), Spotted(left, 2.0, .0, 1.8)),
        )
    check(
        "the first target agrees with the turn",
        next.step == Step.OTHER && next.way == Way.LEFT && next.targets.first().at.p === left,
    )
    val both = progress(full, Spotted(left, 6.0, .0, 3.0, facing(left, Move.NONE.p)))
    guide.next(4.0, Move.NONE, both)
    check(
        "ask for a steady look while waiting for the solver",
        guide.next(12.0, Move.NONE, both).let { it.step == Step.HOLD && it.hint == Hint.STILL },
    )
    guide.next(17.0, Move.NONE, both)
    check(
        "two measured stations do not fit the list",
        guide.next(43.0, Move.NONE, both).hint == Hint.UNSURE,
    )
    val finished = Progress(both.phase, both.spotted, emptyList(), false, surveyed = true)
    val stalled = Guide(guide.layout)
    stalled.next(1.0, Move.NONE, both)
    check(
        "an active camera fit is not a stalled guide",
        stalled.next(25.0, Move.NONE, both).step != Step.RETRY,
    )
    check(stalled.next(26.0, Move.NONE, finished).step != Step.RETRY)
    check(
        "two seen stations without progress must end the wait",
        stalled.next(47.0, Move.NONE, finished).let {
            it.step == Step.RETRY && it.hint == Hint.UNSURE
        },
    )
    val single = Guide(guide.layout)
    val one = Progress(both.phase, listOf(full), emptyList(), false, surveyed = true)
    single.next(1.0, Move.NONE, one)
    check(
        "the second station can take longer to find",
        single.next(32.0, Move.NONE, one).step != Step.RETRY,
    )
}

internal fun equalTurns() {
    val at = listOf(vec(-2.0, .0, -1.0), vec(2.0, .0, -1.0))
    val guide = Guide(Layout(at.mapIndexed { i, p -> Listed("s$i", Move.NONE.r, p) }))
    val progress =
        Progress(
            Live.Phase.ALIGNED,
            emptyList(),
            at.map { Measured(Move(Move.NONE.r, it), 3, .0) },
            false,
        )
    fun look(t: Double, yaw: Double) = guide.next(t, head(Move.NONE.p, yaw), progress).way
    check("small sways keep one direction", look(.0, .01) == Way.LEFT && look(.1, -.01) == Way.LEFT)
    check("turning towards the other station switches the target", look(.2, -.2) == Way.RIGHT)
}

internal fun completedStep() {
    val pair = listOf(vec(.0, .0, -2.0), vec(.0, .0, 2.0))
    val layout = Layout(pair.mapIndexed { i, p -> Listed("s$i", Move.NONE.r, p) })
    val guide = Guide(layout)
    fun step(t: Double, side: Double) =
        guide
            .next(
                t,
                Move.NONE,
                Progress(
                    Live.Phase.ALIGNED,
                    emptyList(),
                    pair.map { Measured(Move(Move.NONE.r, it), 12, side) },
                    false,
                ),
            )
            .step
    step(.0, .02)
    check("an unsettled pair needs a step", step(6.0, .02) == Step.WALK)
    check("the step ends when the views span enough", step(7.0, .31) == Step.HOLD)
    check("a lost picture does not request the same step again", step(8.0, .29) == Step.HOLD)
    guide.layout = layout
    step(9.0, .02)
    check("a new layout may need a new step", step(15.0, .02) == Step.WALK)
}

/** A completed diagonal must not close the cameras before the next look. */
internal fun optionalStations() {
    missingOutline()
    val positions = listOf(vec(-2.0, .0, .0), vec(.0, .0, -2.0), vec(2.0, .0, .0), vec(.0, .0, 2.0))
    val layout = Layout(positions.mapIndexed { k, at -> Listed("s$k", Move.NONE.r, at) })
    firstSweep(layout, positions)
    interruptedLook(layout, positions.map { Move(Move.NONE.r, it) })
    val guide = Guide(layout)
    fun step(time: Double, next: Int, last: Double? = null): Cue {
        val n = listOf(14, next, 12, 0)
        val stations =
            positions.mapIndexed { i, p ->
                Measured(Move(Move.NONE.r, p), n[i], .4, last = if (i == 1) last else time)
            }
        return guide.next(
            time,
            Move.NONE,
            Progress(Live.Phase.ALIGNED, emptyList(), stations, true),
        )
    }
    check("can finish with a diagonal", step(.0, 0).step == Step.MORE)
    check("looking at the same pair is not a third look", step(11.0, 0).step == Step.MORE)
    check("a new look keeps Finish available", step(11.1, 1, 11.1).step == Step.MORE)
    check("the new look buys time", step(13.0, 1).step == Step.MORE)
    check("a short pause still offers Finish", step(22.0, 1).step == Step.MORE)
    check("an idle pair does not wait forever", step(24.0, 1).step == Step.DONE)
    guide.layout = layout
    check("a changed list gets its own pause", step(25.0, 0).step == Step.MORE)
    val pair = positions.take(2).map { Move(Move.NONE.r, it) }
    val offline = Guide(null)
    val spots = pair.map { Spotted(it.p, 7.0, .4, 26.0, it) }
    val alone = Progress(Live.Phase.LOOKING, spots, emptyList(), false)
    check("no total is inferred from a pair", offline.next(26.0, Move.NONE, alone).step == Step.MORE)
    val extra = Spotted(vec(.2, .0, -3.0), 2.0, .0, 27.0)
    val more = Progress(Live.Phase.LOOKING, spots + extra, emptyList(), false)
    val third = offline.next(27.0, Move.NONE, more)
    check("a third station keeps Finish", third.step == Step.MORE && third.targets.first().part < 1)
    offline.layout = Layout(pair.mapIndexed { i, m -> Listed("s$i", m.r, m.p) })
    val complete =
        Progress(Live.Phase.ALIGNED, emptyList(), pair.map { Measured(it, 12, .4) }, true)
    check(
        "a confirmed pair still ends at once",
        offline.next(28.0, Move.NONE, complete).step == Step.DONE,
    )
    guide.layout = layout
    check("a growing list reopens the guide", step(29.0, 0).step == Step.MORE)
}

private fun firstSweep(layout: Layout, positions: List<DoubleArray>) {
    fun placement(steady: Boolean, full: Int) =
        Progress(
            Live.Phase.ALIGNED,
            emptyList(),
            positions.mapIndexed { k, at ->
                Measured(Move(Move.NONE.r, at), if (k < full) 12 else 0, .4)
            },
            steady,
            surveyed = true,
        )
    fun stalled(): Guide {
        val guide = Guide(layout, firstLens = true)
        val first = placement(false, 4)
        guide.next(.0, Move.NONE, first)
        val stop = guide.next(45.0, Move.NONE, first)
        check(stop.step == Step.RETRY && stop.hint == Hint.UNSURE)
        return guide
    }
    val complete = stalled().reconsider(50.0, Move.NONE, placement(true, 4))
    check(complete?.step == Step.DONE && complete.targets.count { it.part >= 1 } == 4)
    check(
        "a partial placement still needs the user's choice to finish",
        stalled().reconsider(50.0, Move.NONE, placement(true, 3)) == null,
    )
    check(
        "one station cannot rescue a visit",
        stalled().reconsider(50.0, Move.NONE, placement(true, 1)) == null,
    )
    check(
        "full bars alone cannot rescue a visit",
        stalled().reconsider(50.0, Move.NONE, placement(false, 4)) == null,
    )
}

/** A new look can cost the solver its order and all five stable updates. */
private fun interruptedLook(layout: Layout, bodies: List<Move>) {
    fun fit(third: Int, fourth: Int, steady: Boolean, sd: Double = .01): Progress {
        val counts = listOf(12, third, 12, fourth)
        val known =
            Known(
                Rig.design(ImageSize.PICO),
                Shape("box", DoubleArray(24)),
                bodies,
                DoubleArray(4),
                .0,
                counts.indices.filter { counts[it] > 0 },
                handSpread = sd,
            )
        return Progress(
            Live.Phase.ALIGNED,
            emptyList(),
            bodies.mapIndexed { k, body -> Measured(body, counts[k], .4) },
            steady,
            known = known,
            surveyed = true,
        )
    }
    val guide = Guide(layout)
    val pair = fit(0, 0, true)
    val triple = fit(12, 0, true, .005)
    val lost = Progress(Live.Phase.UNSURE, emptyList(), emptyList(), false, surveyed = true)
    fun show(t: Double, p: Progress) = guide.next(t, Move.NONE, p)
    show(.0, fit(0, 0, false))
    check(show(18.0, pair).canFinish)
    check("a brief loss after Finish must not end the visit", show(21.0, lost).step != Step.RETRY)
    check(show(25.0, triple).canFinish)
    check(show(30.0, fit(12, 0, true, .035)).canFinish)
    val end = show(46.0, lost)
    check(
        "finish with the most accurate confirmed fit and its own looks",
        end.step == Step.DONE && end.targets.count { it.part >= 1 } == 3 &&
            guide.finish?.progress === triple,
    )
    guide.layout = layout
    show(50.0, fit(0, 0, false))
    for (i in 1..4) {
        val next = show(50.0 + i * 11, fit(0, i, false))
        check("new views at another station buy time", next.step != Step.RETRY)
    }
    check("a changed list cannot inherit an answer", show(115.0, lost).step == Step.RETRY)
    check(show(116.0, pair).canFinish)
    val incompatible =
        Progress(Live.Phase.LOOKING, emptyList(), emptyList(), false, incompatible = true)
    check(show(117.0, incompatible).hint == Hint.CAMERA && guide.finish == null)
}

/** A completed sweep loses its outline while two other stations remain clear. */
private fun missingOutline() {
    val guide = Guide(null)
    val first = Move(Move.NONE.r, vec(.0, .0, -2.0))
    val pair =
        listOf(-2.0, 2.0).map { x ->
            val at = vec(x, .0, 1.0)
            Spotted(at, 7.0, .4, .0, Move(Move.NONE.r, at))
        }
    fun see(i: Int, body: Move?, worth: Double, x: Double = .0): Cue {
        val t = i * .1
        val station = Spotted(first.p, worth, .4, t, body, picture = i)
        val p = Progress(Live.Phase.LOOKING, pair + station, emptyList(), false, unverified = true)
        return guide.next(t, Move(Move.NONE.r, vec(x, .0, .0)), p)
    }
    for (i in -14..-1) {
        val fresh = see(i, null, .6)
        check("a new box cannot make the pair wait", fresh.canFinish && fresh.step == Step.MORE)
    }
    for (i in 0..18) see(i, first, 2.0)
    val complete = see(19, first, 7.0, .4)
    check(complete.targets.count { it.known && it.part >= 1 } == 3)
    // The preview exposes only the current finder picture until the network confirms it.
    for (i in 20..30) see(i, null, .6)
    val again = see(31, null, .6)
    val target = again.targets.first()
    check("a lost outline gets a ring", !target.known && target.part == .0 && target.reach == null)
    check("ask for a steady look", again.step == Step.HOLD && again.way == Way.AHEAD)
    check("the other pair can still finish", again.canFinish)
    check(again.targets.count { it.part >= 1 } == 2)
    val back = see(32, first, 7.0)
    check(back.step == Step.MORE && back.targets.count { it.part >= 1 } == 3)
    // A high score and an earlier sweep cannot confirm an object by themselves.
    for (i in 500..510) see(i, null, 7.0)
    check(see(511, null, 7.0).step == Step.HOLD)
    for (i in 512..600) see(i, null, 7.0)
    val waiting = see(601, null, 7.0)
    check("a false box must let go", waiting.step == Step.MORE && waiting.targets.size == 2)
}
