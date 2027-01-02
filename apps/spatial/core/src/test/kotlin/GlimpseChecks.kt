package io.github.haor.overlap.core

/** The finder can keep reporting the same picture while the guide and solver run. */
private class Search {
    val sight = Sightings(Rig.design(ImageSize.PICO))
    private val guide = Guide(Layout(listOf(Listed("a", Move.NONE.r, Move.NONE.p))))
    private var latest = emptyList<Spot>()

    fun frame(
        i: Int,
        at: DoubleArray? = null,
        score: Double = .9,
        yaw: Double = .0,
        clear: List<Spotted> = emptyList(),
    ): Cue {
        val now = i * .1
        val head = head(Move.NONE.p, yaw)
        if (at != null) {
            val pose = Pose(now, head.r, head.p, DoubleArray(3), DoubleArray(3))
            val s = Sight(i, pose, emptyList(), score)
            latest = listOf(Spot(score, head.p, unit(at), norm(at), s, emptyList()))
            sight.take(latest)
        }
        val spots = sight.preview(latest, now) + clear
        return guide.next(now, head, Progress(Live.Phase.LOOKING, spots, emptyList(), false))
    }
}

internal fun calmSearch() {
    val a = vec(-.6, .0, -2.0)
    val b = vec(.6, .0, -2.0)
    val flicker = Search()
    val alternating = Search()
    val moving = Search()
    for (i in 0..80) {
        val yaw = .1 * (i % 3)
        val single = flicker.frame(i, a.takeIf { i % 3 == 0 }, yaw = yaw)
        val pair = alternating.frame(i, if (i % 2 == 0) a else b)
        val follows = moving.frame(i, mv(rot(.0, yaw, .0), a), yaw = yaw)
        for (cue in listOf(single, pair, follows)) {
            check("no box to draw or steer to", cue.targets.isEmpty() && cue.step == Step.FIND)
            check("no change of direction", cue.way == Way.AHEAD && cue.hint == Hint.NONE)
        }
    }

    // A perfectly stationary object can look just like a station to the finder alone.
    val lasting = Search()
    val lamp = vec(-.2, .0, -2.0)
    var showing = false
    var changes = 0
    for (i in 0..240) {
        val cue = lasting.frame(i, lamp)
        val seen = cue.targets.isNotEmpty()
        if (seen != showing) changes++
        showing = seen
        check("no progress without an outline", cue.targets.all { it.part == .0 && !it.known })
        check("keep searching", cue.step == Step.FIND)
    }
    check("one look, then no more", changes == 2 && !showing)
    check("the solver still has the pictures", lasting.sight.spotted.single().full)
    val station = Move(Move.NONE.r, b)
    fun clear(i: Int, worth: Double = 2.0) = Spotted(b, worth, .0, i * .1, station)
    val next = lasting.frame(241, lamp, clear = listOf(clear(241)))
    check("the real station can take over", next.targets.single().at === station)
    for (i in 242..260) lasting.frame(i, lamp, clear = listOf(clear(i)))
    for (i in 261..290) {
        val cue = lasting.frame(i, lamp)
        check("no return to the box after the station leaves", cue.targets.none { it.at.p[0] < 0 })
    }

    var earlier = 0
    for (z in listOf(-2.0, -7.0)) {
        val turn = Search()
        val at = vec(.0, .0, z)
        val score = if (z == -2.0) .8 else .4
        for (i in 0..2) {
            check(
                "a short turn gives no mark",
                turn.frame(i, at, score, .6 - .1 * i).targets.isEmpty(),
            )
        }
        val held =
            (3..23).first { i ->
                val target = turn.frame(i, at, score).targets.singleOrNull() ?: return@first false
                check("the look stays on the same object", norm(sub(target.at.p, at)) < .001)
                true
            }
        check("a weak box takes longer, but still finishes", held in 6..23 && held > earlier) {
            "bound at $held after $earlier"
        }
        earlier = held
        check(
            "keep the dots through a bad picture",
            turn.frame(held + 1, a).targets.single().at.p[0] == .0,
        )
    }

    val together = Search()
    for (i in 0..10) together.frame(i, a)
    for (i in 11..22) {
        val other = Spotted(a, if (i % 2 == 0) 3.0 else 1.5, .0, i * .1, Move(Move.NONE.r, a))
        val seen =
            when (i) {
                11 -> listOf(clear(i, .6))
                12 -> emptyList()
                else -> listOf(other, clear(i))
            }
        val cue = together.frame(i, a.takeIf { i <= 12 }, clear = seen)
        check("an outline takes priority and keeps it", cue.targets.first().at === station)
        if (i <= 12) check("no second set of dots", cue.targets.size == 1)
    }
}
