package io.github.haor.overlap

import io.github.haor.overlap.core.Backdrop
import io.github.haor.overlap.core.Backing
import io.github.haor.overlap.core.Aim
import io.github.haor.overlap.core.Cue
import io.github.haor.overlap.core.Gaze
import io.github.haor.overlap.core.Glimpse
import io.github.haor.overlap.core.Guide
import io.github.haor.overlap.core.Hint
import io.github.haor.overlap.core.ImageSize
import io.github.haor.overlap.core.TrackedFit
import io.github.haor.overlap.core.Known
import io.github.haor.overlap.core.Live
import io.github.haor.overlap.core.Measured
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Progress
import io.github.haor.overlap.core.Rig
import io.github.haor.overlap.core.Shape
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.Spotted
import io.github.haor.overlap.core.Step
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.Way
import io.github.haor.overlap.core.add
import io.github.haor.overlap.core.cross
import io.github.haor.overlap.core.facing
import io.github.haor.overlap.core.inView
import io.github.haor.overlap.core.rot
import io.github.haor.overlap.core.unit
import io.github.haor.overlap.core.vec
import java.util.concurrent.ArrayBlockingQueue
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

private fun recallSight() {
    val interrupted = RecallSight()
    interrupted.tried(.0, 8, false)
    check(interrupted.at(.0) == null)
    interrupted.tried(6.0, 8, true)
    interrupted.tried(12.0, 8, true)
    check(interrupted.at(19.0) == "seen")
    interrupted.tried(27.0, 8, false)
    check(interrupted.at(27.0) == "seen") // One miss between sightings.
    interrupted.tried(31.0, 8, true)
    interrupted.tried(35.0, 1, false)
    check(interrupted.at(42.0) == "seen")
    check(interrupted.at(45.0) == "seen")
    interrupted.tried(46.0, 1, false)
    check(interrupted.at(46.0) == null) // It was in view before.
    interrupted.tried(52.0, 8, true)
    check(interrupted.at(52.0) == "seen")

    val waiting = RecallSight()
    waiting.tried(.0, 8, false)
    waiting.tried(8.0, 8, false)
    check(waiting.at(8.0) == "none")
    waiting.tried(9.0, 1, true)
    check(waiting.at(9.0) == "none")
    waiting.tried(10.0, 5, true)
    check(waiting.at(11.0) == "none" && waiting.at(13.0) == "seen")
    waiting.tried(15.0, 1, false)
    waiting.tried(21.0, 8, true)
    check(waiting.at(21.0) == "seen" && waiting.at(34.0) == "seen")
    waiting.tried(39.0, 0, false)
    check(waiting.at(41.0) == null)
    waiting.tried(43.0, 1, true)
    check(waiting.at(43.0) == null)

    val restarted = RecallSight()
    restarted.tried(.0, 0, false)
    restarted.tried(6.0, 0, false)
    restarted.tried(10.0, 1, false)
    check(restarted.at(10.0) == null)
    restarted.tried(19.0, 8, true)
    restarted.tried(28.0, 8, true)
    check(restarted.at(37.0) == "seen")
    restarted.clear()
    check(restarted.at(37.0) == null)
}

private fun sharedExposure() {
    val early = SharedExposure()
    val late = SharedExposure()
    val station = SharedExposure()
    val accepted = mutableListOf<String>()
    early.finished(false, "early")
    station.fallback { error("a station or a failed search cannot release a detail") }
    station.finished(true, "station without a fix")
    late.fallback { accepted += it }
    check(accepted.isEmpty())
    early.fallback { accepted += it }
    check(accepted == listOf("early"))
    late.finished(false, "late")
    check(accepted == listOf("early", "late"))
}

private fun finderBurst() {
    val burst = FinderBurst()
    val pictures = ArrayBlockingQueue<Int>(4)
    check(!burst.exhausted()) // A missing timestamp produces no copy.
    check(burst.poll(pictures, false) { error("still capturing") } == null)
    repeat(4) {
        check(!burst.exhausted())
        pictures.add(it)
    }
    check(burst.exhausted())
    repeat(4) { failed ->
        val picture = burst.poll(pictures, false) { error("lost the last copy") }
        check(picture == failed)
    }
    fun drained() {
        burst.poll(pictures, false) { return }
        error("waiting for a picture that cannot arrive")
    }
    drained()
    check(burst.poll(pictures, true) { error("an outline resumed capture") } == null)
    val wrapped = IllegalStateException("private", Exception("private errorCode=-23"))
    check(pictureFailure(wrapped) == "type=IllegalStateException code=-23")
}

/** Run on the JVM with synthetic mounts. No Android clock or camera is needed. */
fun main() {
    answerPublication()
    recallSight()
    finderBurst()
    sharedExposure()
    waitingChecks()
    stationLookChecks()
    val head = DoubleArray(3)
    val all = List(3) { Station("s$it", 0, Move(Move.NONE.r, vec(it.toDouble(), 1.0, -2.0))) }
    fun moved(by: Move) = all.map { Station(it.id, it.kind, by * it.at) }
    val leaning = moved(Move(rot(1.4 * Math.PI / 180, .0, .0), head))
    val early =
        leaning.dropLast(1) + Station("s2", 0, Move(leaning.last().at.r, vec(2.65, 1.0, -2.0)))
    unlistedStation()
    resurvey(all, leaning)
    sessions(all, early, leaning)
    restoredPlaces(all)
    check(!sameSurvey(early, all) && sameSurvey(early, early.toList()))
    check(sameLayout(leaning, all) && !sameSurvey(leaning, all))
    check(sameSurvey(moved(Move(rot(.0, 1.0, .0), vec(.0, .5, .0))), all))
    // The third mount matches at 40 s. The fourth arrives at 60 s and settles a minute later.
    val until = correctionDeadline(40.0, Double.POSITIVE_INFINITY, 3)
    check(until > 120.0 && correctionDeadline(60.0, until, 4) == until)
    check(correctionDeadline(40.0, Double.POSITIVE_INFINITY, 2) == 100.0)
    fun fit(list: List<Station>) = Found("room", list, list = list, at = .0)
    val observed =
        all.mapIndexed { i, s -> Station(s.id, s.kind, s.at, if (i < 2) 10 else 0) }
    check(completedParts(observed) == listOf("s0" to 1.0, "s1" to 1.0, "s2" to .0))
    // The calculation nearly always lists another order. Only one that fits as well is a doubt.
    fun order(margin: Double) = Found("room", all, listOf(all.reversed()), margin, all, at = .0)
    check(order(5.0).uncertain && !order(40.0).uncertain && !fit(all).uncertain)
    val previous = fit(all)
    val pictures = RetainedSweep("room", Sightings(Rig.design(ImageSize.PICO)), tried = all)
    check(previous.canUndo(pictures, all))
    check(!previous.canUndo(pictures, leaning)) { "Undo would publish the fit from before levelling" }
    check(!previous.canUndo(pictures, all.reversed()))
    check(!previous.canUndo(pictures, emptyList()))
    check(previous.canUndo(pictures, moved(Move(rot(.0, 1.0, .0), vec(.0, .5, .0)))))
    val pair = all.take(2)
    val reduced = Found("room", pair, list = pair, at = .0, misplaced = all.last().id)
    check(reduced.canUndo(pictures, all)) { "Undo lost a fit which had rejected one listed station" }
    check(!reduced.canUndo(pictures, early))
    val two = fit(all.drop(1))
    check(!two.anotherWorld(previous, head, .01))
    check(!previous.anotherWorld(two, head, .01))
    check(two.unmoved(previous, head) == .0)
    check(previous.unmoved(two, head) == .0)
    val known =
        Known(
            Rig(DoubleArray(33), 1.0, image = ImageSize.PICO),
            Shape("2.box", DoubleArray(0)),
            all.map { it.at },
            DoubleArray(3),
            .0,
        )
    val survey = Survey(previous, known, .0, 1.5, List(3) { emptyList() })
    cancelledMeasurement(survey)
    check(survey.matches(all.drop(1)))
    check(!survey.matches(all.map { Station(it.id, 1, it.at) }))
    // The PC has another order now, and one station less. A name still follows its place.
    val places = listOf(vec(2.03, 1.0, -2.0), vec(.0, 1.02, -2.0))
    check(fit(all.reversed()).namesAt(places) == listOf("s2", "s0"))
    check(fit(all.drop(1)).namesAt(places) == listOf("s2"))
    check(order(40.0).namesAt(places).isEmpty())
    counts()
    pushedMount()
    third()
    offlinePause()
}

/** A station moves sideways while the wall behind it and all other mounts stay put. */
private fun pushedMount() {
    val head = vec(.0, 1.6, .0)
    val basis = Move(rot(.0, .6, .0), vec(.8, .0, .4))
    for (n in 2..6) for (k in 0 until n) {
        val bodies =
            List(n) { i ->
                val a = i * 2 * PI / n
                facing(vec(2 * cos(a), 2.0 + .04 * i, 2 * sin(a)), head)
            }
        val stations = bodies.mapIndexed { i, at -> Station("m$i", 2, at, 12) }
        val fit = Found("room", stations, list = stations, at = .0)
        val shape = Shape("2.box", DoubleArray(0))
        val known = Known(Rig.design(ImageSize.PICO), shape, bodies, DoubleArray(n) { it * .001 }, .0)
        val views = List(n) { ArrayList<Backdrop>() }
        val room = Survey(fit, known, .0, head[1], views)
        val kept = TrackedFit(fit, known, .0, head)
        val old = bodies[k]
        val side = unit(cross(old.p, vec(.0, 1.0, .0)))
        val pushed = add(old.p, side, .15)
        val seen = List(3) { Glimpse(k, head, .0, pushed, old.r, .0, .2) }
        val wall = k to Backing(.0, old.p, 80, .003, .012)
        check(!kept.glance(1.0, seen, head, wall, known).rollback)
        check(kept.glance(2.0, seen, head, wall, known).rollback)
        val moved = kept.keep.pushedIn(known)
        check(moved == k)
        val live = stations.reversed().map { Station(it.id, 2, basis * it.at) }
        val reduced = room.afterPush(moved, live)
        if (n == 2) {
            check(reduced == null)
            continue
        }
        checkNotNull(reduced)
        val keep = bodies.indices.filter { it != k }
        check(reduced.fit.stations == keep.map { stations[it] })
        check(reduced.known.seen == keep.indices.toList())
        for ((i, j) in keep.withIndex()) {
            check(reduced.known.bodies[i] === bodies[j] && reduced.backdrops[i] === views[j])
            check(reduced.known.fat[i] == known.fat[j])
        }
        check(reduced.matches(live) && reduced.excluded(live) == stations[k].id)
        // A corrected listing can be measured again, even under the same ID.
        fun changed(i: Int) =
            Station(stations[i].id, 2, basis * Move(bodies[i].r, add(bodies[i].p, side, .15)))
        val corrected = live.map { if (it.id == stations[k].id) changed(k) else it }
        check(reduced.matches(corrected) && reduced.excluded(corrected) == null)
        check(reduced.fit.stations.none { it.id == stations[k].id })
        val second = keep.first()
        val twice = corrected.map { if (it.id == stations[second].id) changed(second) else it }
        check(room.afterPush(k, twice) == null && !reduced.matches(twice))
        check(room.afterPush(null, live) == null && room.afterPush(k, null) == null)
        check(room.afterPush(k, live.filter { it.id == stations[second].id }) == null)
        check(reduced.afterPush(0, live) == null)
        if (n == 3) {
            val partial = Known(known.rig, shape, bodies, known.fat, .0, listOf(k, second))
            check(Survey(fit, partial, .0, head[1], views).afterPush(k, live) == null)
            val tied = Found("room", stations, listOf(stations.reversed()), .0, stations, at = .0)
            check(Survey(tied, known, .0, head[1], views).afterPush(k, live) == null)
        }
    }
}

/** The window, the card and the ticks take their number from the answer: one look, one meaning. */
private fun counts() {
    val shape = Shape("box", DoubleArray(0))
    fun at(x: Double) = Move(Move.NONE.r, vec(x, 2.0, -2.0))
    fun fit(vararg seen: Int, off: Double = .0) =
        Progress(
            Live.Phase.ALIGNED,
            emptyList(),
            seen.mapIndexed { i, n -> Measured(at(i * 2.0 + off), n, .3) },
            true,
            shape = shape,
        )
    fun found(p: Progress, bodies: List<Target>) =
        Found(
            "",
            p.stations.mapIndexed { i, s -> Station("$i", 2, s.at, s.seen) },
            list = p.stations.mapIndexed { i, s -> Station("$i", 2, s.at) },
            at = .0,
            bodies = bodies,
        )
    // The pictures of a passing look help the answer. The guide has not called it complete.
    val p = fit(13, 14, 12)
    val parts = listOf(1.0, 1.0, .92)
    val targets = p.stations.zip(parts) { s, part -> Target(s.body, part, true, shape) }
    val cue = Cue(Step.DONE, targets, Way.AHEAD, null, Hint.NONE)
    val guided = found(p, bodiesOf(p, cue.targets, emptyList()))
    check(guided.bodies.map { it.part } == parts && guided.bodies.all { it.outlined })
    check(guided.count == Count(2, 3, true) && guided.shown.map { it.seen } == listOf(13, 14, 0))
    check(
        GuideState().forPC("new", StationSession(), guided.moved("new", at(1.0))).places.size == 2
    )
    check(guided.moved("", at(1.0)).count == Count(2, 3, true))
    // The last calculation of a first visit moves all stations. The looks stay what they were.
    val better = fit(13, 14, 12, off = .03)
    check(bodiesOf(better, cue.targets, emptyList()).map { it.part } == parts)
    val listed = better.stations.mapIndexed { i, s -> Station("$i", 2, s.at) }
    check(partsOf(cue, listed, better).map { it.second } == parts)
    // The PC still gets every picture.
    check(guided.stations.map { it.seen } == listOf(13, 14, 12))
    // An answer after the guide: a pair is complete, also with the few pictures it needs.
    fun late(vararg seen: Int, done: List<Station> = emptyList()) =
        fit(*seen).let { found(it, bodiesOf(it, null, done)).count }
    check(late(8, 8) == Count(2, 2, true))
    check(late(8, 8, 3) == Count(2, 3, true))
    check(late(12, 12, 10) == Count(3, 3, true))
    val sparse = fit(12, 0, 12, 12)
    val original = found(sparse, bodiesOf(sparse, null, emptyList()))
    val stations = original.stations
    check(stations.confirmedViews(null).isEmpty() && original.count.done == 3)
    val saved = mapOf("1" to 14, "2" to 14, "other" to 14)
    val restored =
        Found(
            "",
            stations,
            list = original.list,
            at = .0,
            confirmed = stations.confirmedViews(saved::get),
        )
    check(restored.count == Count(4, 4, true))
    check(restored.moved("new", at(.4)).shown.map { it.seen } == listOf(12, 14, 12, 12))
    check(restored.stations.map { it.seen } == listOf(12, 0, 12, 12))
    check(late(12, 12, 0, 0) == Count(2, 4, true))
    // The guide has called the third one measured with fewer pictures, before the PC had a list.
    check(late(12, 12, 7, done = listOf(Station("", 0, at(4.1)))) == Count(3, 3, true))
}

/** With two of three, a new look can start at once. No button is needed. */
private fun third() {
    val shape = Shape("box", DoubleArray(0))
    val places = listOf(vec(-2.0, 2.0, -2.0), vec(2.0, 2.0, -2.0), vec(.0, 2.0, 2.5))
    val mounts = places.map { Move(Move.NONE.r, it) }
    val guide = Guide(layoutOf(mounts.mapIndexed { i, m -> Station("$i", 2, m) }))
    val seen = IntArray(3)
    val last = DoubleArray(3) { Double.NEGATIVE_INFINITY }
    var now = .0
    /** Looks at one station and moves from side to side. The other ones get no pictures. */
    fun look(k: Int): Cue {
        now += .1
        val side = .2 * sin(1.5 * now)
        val yaw = atan2(-places[k][0], -places[k][2])
        val head = Move(rot(.0, yaw, .0), vec(side, 1.6, .0))
        check(inView(head, places[k]))
        if (now - last[k] > .25) {
            seen[k]++
            last[k] = now
        }
        val stations =
            mounts.mapIndexed { i, m ->
                Measured(m, seen[i], .3, last = last[i], found = last[i])
            }
        val steady = seen.count { it >= Guide.PICTURES } >= 2
        val p = Progress(Live.Phase.ALIGNED, emptyList(), stations, steady, shape = shape)
        val cue = guide.next(now, head, p)
        return cue
    }
    fun until(k: Int, end: (Cue) -> Boolean): Cue {
        repeat(300) { look(k).let { if (end(it)) return it } }
        error("station $k is never complete")
    }
    until(0) { c -> c.targets.count { it.part >= 1 } == 1 }
    val done = until(1) { it.step == Step.MORE }
    check(countOf(done.targets, 3) == Count(2, 3, true)) { "the third one must not hold up the others" }
    repeat(20) { check(look(1).step == Step.MORE) }
    val begun = look(2)
    check(begun.step == Step.MORE && begun.targets.first().at === mounts[2])
    check(WindowState(guide = cueWords(begun)).page().main == WindowAction.FINISH)
    check(countOf(until(2) { it.step == Step.DONE }.targets, 3) == Count(3, 3, true))

    val more = MoreProgress()
    val third = Target(mounts[2], .4, true)
    fun fourth(part: Double) = Target(Move(Move.NONE.r, vec(1.5, 2.0, 2.0)), part, true)
    check(more.advanced(listOf(third)))
    check(!more.advanced(listOf(fourth(.0), third)))
    check(more.advanced(listOf(fourth(.1), third)))
    check(!more.advanced(listOf(third, fourth(.1))))
    check(more.advanced(listOf(fourth(.2))))
    check(!more.advanced(listOf(third)))
}

/** Each false box gets a bounded look, but the next one is already in view when it ends. */
private fun offlinePause() {
    val guide = Guide(null)
    val pair =
        listOf(-1.5, 1.5).map { x ->
            val at = vec(x, .0, 1.0)
            Spotted(at, 7.0, .4, .0, Move(Move.NONE.r, at))
        }
    val more = MoreProgress()
    check(!more.idle(60.0, emptyList()))
    val prior =
        listOf(-.35, .35).map { x ->
            val at = vec(x, .0, -2.0)
            Spotted(at, 7.0, .4, 59.0, Move(Move.NONE.r, at))
        }
    guide.next(59.0, Move.NONE, Progress(Live.Phase.LOOKING, pair + prior, emptyList(), false))
    more.saved(60.0)
    var checks = 0
    var checking = false
    for (i in 0..250) {
        val now = 60.0 + i * .1
        val boxes =
            (i / 50..(i + 10) / 50).map { k ->
                val x = if (k % 2 == 0) -.35 else .35
                Spotted(vec(x, .0, -2.0), if (x < 0) 7.0 else .6, .4, now, picture = i)
            }
        val p = Progress(Live.Phase.LOOKING, pair + boxes, emptyList(), false)
        val cue = guide.next(now, Move.NONE, p)
        check(cue.canFinish)
        // A new box must earn its own look. Neither the waiting interval nor a second
        // look at a rejected box can extend the saved pair's deadline.
        val active = guide.aim.state == Aim.State.CHECKING
        if (active && !checking) checks++
        checking = active
        if (active) check(cue.step == Step.HOLD && cue.targets.first().part == .0)
        else check(cue.step == Step.MORE && cue.targets.size == 2)
        check(cue.targets.count { it.known && it.part == 1.0 } == 2)
        check(more.idle(now, cue.targets) == (i == 250))
    }

    check(checks >= 2)

    val sweep = MoreProgress()
    sweep.saved(.0)
    val third = Target(Move.NONE, .4, true)
    check(!sweep.idle(24.0, listOf(third)))
    check(!sweep.idle(48.9, listOf(third)))
    check(sweep.idle(49.0, listOf(third)))
}

/** Recovery can finish before a PC connects. Only complete looks belong in the picture. */
private fun restoredPlaces(list: List<Station>) {
    val stations = list.mapIndexed { i, s -> Station(s.id, s.kind, s.at, if (i == 0) 12 else 0) }
    val fit = Found("now", stations, list = list, at = .0, confirmed = mapOf(list[1].id to 8))
    val idle = GuideState()
    val live = StationSession(list)
    val offline = live.ended()
    for (session in listOf(StationSession(), offline)) {
        val places = idle.forPC("now", session, fit).places
        check(places.map { it.at } == list.take(2).map { it.at }) { "missing restored stations" }
        check(places.all { it.id.isEmpty() }) { "the new PC has not supplied any IDs" }
    }
    val preview = GuideState(places = listOf(Station("", 0, list[0].at, number = 2), list[2]))
    val restored = preview.forPC("now", offline, fit).places
    check(restored.map { it.number } == listOf(2, 0))
    check(preview.forPC(null, offline, fit).places.isEmpty())
    check(preview.forPC("another", offline, fit).places.isEmpty())
    check(preview.forPC("now", live, fit) == preview)
    check(idle.forPC("now", offline, null).places.isEmpty())
    val active = preview.copy(step = "hold")
    check(active.forPC("now", offline, fit) == active)
    check(active.forPC("now", offline, null) == active)
}

/** A finished look remains visible after the PC list identifies the other three stations. */
private fun unlistedStation() {
    val shape = Shape("box", DoubleArray(0))
    fun mount(x: Double, z: Double) = Move(Move.NONE.r, vec(x, .0, z))
    val fourth = mount(.0, -2.0)
    val bodies = listOf(mount(-2.0, .0), mount(2.0, .0), mount(.0, 2.0), fourth)
    val all = bodies.mapIndexed { k, body -> Station("s$k", 2, body) }
    val list = all.take(3)
    val guide = Guide(layoutOf(list))
    val gaze = Gaze(unit(fourth.p))
    fun seen(body: Move, clear: Boolean = true) =
        Spotted(body.p, 6.6, .4, .0, body, shape, full = true, confirmed = clear)
    val first = Progress(Live.Phase.LOOKING, listOf(seen(fourth)), emptyList(), false)
    val before = guide.next(.0, Move.NONE, first)
    check(before.targets.single().part == 1.0)
    fun fit(n: Int, clear: Boolean = true, steady: Boolean = true, time: Double? = null) =
        Progress(
            Live.Phase.ALIGNED,
            bodies.take(3).map { seen(it) } + seen(fourth, clear),
            bodies.take(n).mapIndexed { k, m ->
                Measured(m, if (time == null) 12 else listOf(0, 14, 11)[k], .4)
            },
            steady,
            shape = shape,
            extraFinds =
                if (time == null) emptyList()
                else {
                    val id = (time * 100).toInt()
                    listOf(Spotted(fourth.p, 6.6, .4, time, fourth, shape, picture = id))
                },
        )
    fun picture(now: Double, p: Progress): Pair<Cue, Picture> {
        val cue = guide.next(now, Move.NONE, p, emptyList(), gaze)
        val draw = guide.display(cue, Move.NONE)
        return cue to Picture(Move.NONE, draw.targets, unlisted = guide.unlisted(Move.NONE, p))
    }
    repeat(8) { i ->
        val now = .1 + i * .1
        val (partial, view) = picture(now, fit(3, steady = false, time = now))
        check(view.unlisted.single().at === fourth && guide.aim.at == null)
        check(countOf(partial.targets, 3) == Count(2, 3, true))
    }
    val checking = fit(3, steady = false)
    val (cue, drawing) = picture(1.0, checking)
    check(drawing.unlisted.any { it.at === fourth && it.outlined && it.part == 1.0 }) {
        "matching the other three stations erased a finished independent outline"
    }
    check(countOf(cue.targets, list.size) == Count(3, 3, true))
    check(partsOf(cue, list, checking).size == 3)
    check(drawing.targets.none { it.at === fourth })
    check(drawing.with(Move.NONE).unlisted.single().at === fourth)
    val focus = StationFocus()
    val marks = drawing.targets + drawing.unlisted
    check(focus.next(1.0, Move.NONE, marks, gaze) == null)
    val remove = checkNotNull(focus.next(2.0, Move.NONE, marks, gaze))
    check(remove.selected(marks) === drawing.unlisted.single())
    check(picture(2.1, fit(3, clear = false, steady = false)).second.unlisted.isEmpty())
    val complete = fit(3)
    val (done, last) = picture(3.0, complete)
    check(done.step == Step.DONE && last.unlisted.single().at === fourth)
    check(countOf(done.targets, list.size) == Count(3, 3, true))
    check(done.finishedPlaces(list, complete).size == 3)
    check(answerOf(list, complete).map { it.at.p } == bodies.take(3).map { it.p })
    // The fourth station now has a name. Its retained views count on the first solve.
    guide.layout = layoutOf(all)
    val (grown, four) = picture(3.1, fit(4))
    check(grown.step == Step.DONE && four.unlisted.isEmpty())
    check(four.targets.count { it.at === fourth } == 1)
    check(countOf(grown.targets, all.size) == Count(4, 4, true))
}

/** A provisional SteamVR list between two settled OpenHouse readings of the same mounts. */
private fun resurvey(all: List<Station>, leaning: List<Station>) {
    fun shift(metres: Double): List<Station> {
        val last = all.last()
        return all.dropLast(1) +
            Station(last.id, last.kind, Move(last.at.r, add(last.at.p, vec(metres, .0, .0))))
    }
    val ready = StationSession().received(all, from = "openhouse")
    val raw = ready.received(shift(.0049), pending = true, from = "steamvr")
    check(raw.guide.isEmpty() && raw.measurement == null)
    check(raw.forVisit(all) == null && raw.forVisit(null)?.isEmpty() == true)
    check(raw.ended().forVisit(all)?.isEmpty() == true)
    val back = raw.received(all.toList(), from = "openhouse")
    check(back.measurement === ready.measurement) { "the same confirmed list restarted the solver" }
    check(back.forVisit(all) === all && back.needsSolve(raw.live))
    check(raw.received(shift(.004)).measurement !== ready.measurement)
    check(raw.ended().received(all.toList()).measurement !== ready.measurement)
    val replacement = all.dropLast(1) + Station("new", all.last().kind, all.last().at)
    for (other in listOf(shift(.006), leaning, all.dropLast(1), replacement)) {
        val changed = raw.received(other, pending = true)
        check(changed.forVisit(all)?.isEmpty() == true)
        check(changed.received(all.toList()).measurement !== ready.measurement)
    }
}

/** The guide never inherits a list from storage or the previous PC session. */
private fun sessions(all: List<Station>, old: List<Station>, leaning: List<Station>) {
    check(stationCheck(false, false, false) == "")
    check(stationCheck(true, false, true) == "busy")
    check(stationCheck(false, true, false) == "failed")
    check(stationCheck(false, true, true) == "again")
    val start = StationSession()
    check("source=none" in start.summary(3.0))
    val pending = start.received(old, true, "openhouse", 10.0)
    check("confirmed=false count=3 used=0" in pending.summary(20.0))
    val live = pending.received(old, false, "steamvr", 30.0)
    val line = live.summary(32.5)
    check("source=steamvr confirmed=true count=3 used=3" in line && "age=2500ms" in line)
    check(old.none { it.id in line })
    fun key(s: StationSession) = s.summary(40.0).substringAfter("hash=").take(8)
    check(key(live) == key(pending) && key(live.received(all)) != key(live))
    check("age=3000ms" in live.received(old.toList(), false, "steamvr", 32.0).summary(33.0))
    check("source=none" in live.ended().summary(33.0))
    check(start.forRecovery(old) === old && start.guide.isEmpty())
    check(!start.needsSolve(null) && start.deadline(.0, .0, 4).isInfinite())
    val single = start.received(old.take(1))
    check(single.guide.size == 1 && single.measurement == null)
    check(!single.needsSolve(null) && single.deadline(20.0, 120.0, 4).isInfinite())
    check(single.received(all).measurement === all)
    val early = start.received(old, pending = true)
    check(early.guide.isEmpty() && early.needsSolve(null))
    check(start.status("moved") == "no_steamvr" && early.status("remeasure") == "early")
    check(early.deadline(180.0, Double.POSITIVE_INFINITY, 4).isInfinite())
    check(!early.received(old.toList(), pending = true).needsSolve(early.live))
    // Even unchanged poses need an answer that is safe to remember.
    val stable = early.received(old.toList())
    check(stable.guide.isNotEmpty() && stable.needsSolve(early.live))
    check(stable.status("moved") == "moved")
    val next = stable.received(leaning)
    check(next.needsSolve(stable.live))
    val final = next.received(all)
    check(final.needsSolve(next.live) && !final.needsSolve(final.live))
    check(final.deadline(600.0, Double.POSITIVE_INFINITY, 4) == 720.0)
    check(final.ended().guide.isEmpty() && !final.ended().needsSolve(null))
    // A restarted app needs the list from the new connection.
    val restarted = StationSession()
    check(restarted.forRecovery(old) === old && restarted.guide.isEmpty())
    check(restarted.received(all).guide === all)

    val answers = Replies { true }
    check(!answers.newLink())
    check(answers.publish(Tell.MEASURED, true))
    val published = answers.revision
    check(answers.confirms(published.toDouble()))
    answers.disconnected()
    check(!answers.confirms(published.toDouble()))
    check(!answers.publish(Tell.MEASURED, true) && answers.answerDue)
    check(live.ended().guide.isEmpty())
    // A withdrawal while offline must be the first answer on the next link.
    check(!answers.publish(Tell.MEASURED, false))
    check(answers.revision > published && answers.newLink())
    check(answers.publish(Tell.MEASURED, false))
    check(answers.revision > published)
    check(answers.publish(Tell.MEASURED, true))
    answers.disconnected()
    check(!answers.newLink() && !answers.confirms(published.toDouble()))
}

private fun cancelledMeasurement(room: Survey) {
    val visit = VisitStart(WindowAction.AGAIN)
    val original = room.fit
    val tracker = TrackedFit(original, room.known, 2.0, DoubleArray(3))
    val old = RetainedSweep(original.room, Sightings(room.known.rig), until = 80.0)
    Numbers.clear()
    val places = original.list.map { Station(it.id, it.kind, it.at, number = Numbers.of(it.at.p)) }
    val last =
        PreviousMeasurement(
            visit,
            original.room,
            Measurement(3, 2.0, original),
            tracker,
            room,
            old,
            SweepStorage.NONE,
            false,
            places = places,
            numbers = Numbers.snapshot(),
        )
    val fresh = Sightings(room.known.rig)
    check(visit.take(Unfinished(original.room, old.sight, 3.0), original.room, 5.0) == null)
    // Exit, tracking loss and an unsuccessful guide all release the same camera slot.
    val back = checkNotNull(last.restore(original.room, 10.0))
    check(back.result.fit === original && back.tracker === tracker && back.pictures === old)
    val second = back.places[1]
    check(Numbers.of(second.at.p) == 1)
    Numbers.restore(back.numbers)
    check(second.number == 2 && Numbers.of(second.at.p) == second.number)
    val resume = VisitStart(WindowAction.RESUME)
    check(resume.take(Unfinished(original.room, fresh, 10.0), original.room, 11.0) === fresh)
    // A display pause can move the world. Only the remembered survey may cross it.
    val awake = checkNotNull(last.restore("after sleep", 12.0))
    check(awake.result.fit == null && awake.tracker == null && awake.pictures == null)
    check(awake.places.isEmpty() && awake.numbers.isEmpty())
    check(awake.remembered === room && awake.result.count == 0)
    visit.complete = true
    check(last.restore(original.room, 13.0) == null && last.restore("elsewhere", 14.0) == null)
    // Closing the card and the disk callback can run in either order.
    val writing = last.copy(closed = true, writes = 1)
    check(writing.restore(original.room, 14.0) == null)
    val earlier = writing.copy(writes = 2)
    check(earlier.capture === writing.capture && earlier.restore(original.room, 14.0) == null)
    val withdrawn =
        last.copy(
            capture = Any(),
            result = Measurement(),
            pictures = null,
            tracker = null,
            remembered = null,
            closed = true,
        )
    check(withdrawn.restore(original.room, 14.0) == null)
    val failed = writing.copy(writes = 0)
    check(failed.restore(original.room, 15.0)?.result?.fit === original)
    check(failed.restore("elsewhere", 15.0)?.remembered === room)
    check(failed.restore("elsewhere", 15.0)?.result?.fit == null)
    val readLate = withdrawn.copy(remembered = room)
    check(readLate.restore("elsewhere", 15.0)?.remembered === room)
    check(readLate.capture !== earlier.capture)
}
