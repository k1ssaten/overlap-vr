package io.github.haor.overlap

import io.github.haor.overlap.core.Accuracy
import io.github.haor.overlap.core.BackdropMemory
import io.github.haor.overlap.core.Backdrops
import io.github.haor.overlap.core.Cutter
import io.github.haor.overlap.core.Gaze
import io.github.haor.overlap.core.Glimpse
import io.github.haor.overlap.core.Guide
import io.github.haor.overlap.core.ImageSize
import io.github.haor.overlap.core.TrackedFit
import io.github.haor.overlap.core.Known
import io.github.haor.overlap.core.LensSurvey
import io.github.haor.overlap.core.Live
import io.github.haor.overlap.core.Measured
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.PH
import io.github.haor.overlap.core.Pause
import io.github.haor.overlap.core.PW
import io.github.haor.overlap.core.Patch
import io.github.haor.overlap.core.PendingSweep
import io.github.haor.overlap.core.Pose
import io.github.haor.overlap.core.Progress
import io.github.haor.overlap.core.Recall
import io.github.haor.overlap.core.Rig
import io.github.haor.overlap.core.RoomRequests
import io.github.haor.overlap.core.RoomRequests.Waking
import io.github.haor.overlap.core.STRETCH
import io.github.haor.overlap.core.SelfCal
import io.github.haor.overlap.core.Shape
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.Spotted
import io.github.haor.overlap.core.Step
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.Wake
import io.github.haor.overlap.core.add
import io.github.haor.overlap.core.mm
import io.github.haor.overlap.core.mv
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.rot
import io.github.haor.overlap.core.settle
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.vec
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin

/**
 * What stays when a visit ends in each of the ways that a user has: Finish at once or a minute
 * later, another look, or the headset taken off. The pictures come from a painted room, and the
 * features, the fit and the surroundings are the real ones. Run on the JVM.
 */
fun main() {
    interruptions()
    takeOff()
    stages()
    val worker = Executors.newSingleThreadExecutor()
    try {
        visits { work -> worker.submit(work).get() }
        closingOrders()
        firstVisit()
        numbers()
        stationRemoval()
        eyeSamples()
        optionalEyes()
    } finally {
        worker.shutdownNow()
    }
}

private fun interruptions() {
    val sight = Sightings(Rig.design(ImageSize.PICO))
    val left = Unfinished("room", sight, 5.0)
    for (action in listOf(WindowAction.AGAIN, WindowAction.START)) {
        Numbers.clear()
        Numbers.of(stations[0])
        val start = VisitStart(action)
        check(start.fresh)
        check(start.take(left, "room", 7.0) == null) { "$action reused an unfinished visit" }
        check(!start.fresh && Numbers.of(stations[1]) == 1)
        val rooms = RoomRequests()
        val id = rooms.ask()
        check(rooms.enter(0, id) && rooms.transfer(false) && rooms.enter(1, id))
        check(Numbers.of(stations[1]) == 1 && Numbers.of(stations[0]) == 2)
        // The same request can restart its cameras in the room or in the window.
        val next = Sightings(Rig.design(ImageSize.PICO))
        check(start.take(Unfinished("room", next, 10.0), "room", 11.0) === next)
        check(Numbers.of(stations[0]) == 2)
    }
    check(!VisitStart(WindowAction.RESUME).fresh)
    fun resume(room: String, at: Double) = VisitStart(WindowAction.RESUME).take(left, room, at)
    check(resume("room", 184.9) === sight)
    check(resume("room", 185.0) == null && resume("room", 186.0) == null)
    check(resume("another", 7.0) == null)

    val done = Spotted(stations[0], 7.0, .4, 5.0, mounts[0], shape)
    val p = Progress(Live.Phase.LOOKING, listOf(done), emptyList(), false)
    val head = Move(Move.NONE.r, vec(.3, 1.5, .0))
    val cue = Guide(null).next(7.0, head, p)
    check(cue.step == Step.OTHER && cue.targets.single().outlined)
    check(countOf(cue.targets, 2) == Count(1, 2, true))
    check(cueWords(cue, showCount = true) == Say(R.string.other_more, R.string.locked, 1))
    val stageHead = Move(rot(.0, .8, .0), vec(.1, 1.6, .0))
    val frame = checkNotNull(cue.resumedFrame(stageHead, head))
    val mark = stageHead.back() * frame * cue.targets.single().at
    check(norm(sub(mark.p, head.back().at(stations[0]))) < 1e-9)
}

/** The world changes while one Stage takes the place of another: the picture shows the drawing that the new one fills. */
private fun stages() {
    val drawings = Drawings("before")
    val first = drawings.current
    val moved = checkNotNull(drawings.follow(first, "after"))
    check(drawings.current === moved && moved.world == "after")
    drawings.begin("after")
    val second = drawings.current
    check(second !== moved)
    check(drawings.follow(moved, "later") == null)
    check(drawings.current === second)
    check(drawings.follow(second, "later") === drawings.current)
}

/** Vary both the length of the interruption and when the Stage gets focus back. */
private fun takeOff() {
    val rooms = RoomRequests()
    for (same in listOf(true, false)) {
        for (duration in listOf(.1, 2.49, 2.5, 2.51, 60.0)) {
            val id = rooms.ask()
            check(rooms.enter(0, id))
            val wake = Wake(Device.rest)
            val map = Pause()
            val old = RoomDrawing("before")
            wake.look(.0, true, .0)
            map.pose(.0)
            map.watched()
            check(old.current("before", wake.current(0, .0)))
            wake.look(.1, false, .0)
            wake.pose(.1)
            check(!wake.mayOpen(.1) && !old.current("before", wake.current(0, .1)))
            check(rooms.waking(.0, true, duration) == Waking.WAIT)
            val on = .1 + duration
            wake.look(on, true, .0)
            check(!old.current("after", wake.current(wake.epoch, on)))
            if (duration <= 2.5) {
                check(rooms.waking(.1, true, duration) == Waking.CONTINUE && rooms.accepts(id))
                continue
            }
            check(rooms.waking(.1, false, duration) == Waking.WAIT)
            check(rooms.waking(.2, true, duration) == Waking.WINDOW)
            rooms.leave(id)
            check(rooms.arrived(id) && !rooms.arrived(id))
            map.pose(on)
            wake.pose(on + .1)
            map.pose(on + .1, map = Pause.Comparison(same, .0, .0))
            val back = map.afterSleep(on + .15, .15)
            check(back == if (same) Pause.Room.FOUND else Pause.Room.OTHER)
            check(!wake.mayOpen(on + .15))
        }
    }
    val unfinished = WindowState(unfinished = true)
    check(
        unfinished.page() ==
            WindowPage(R.string.window_resume, R.string.again_text, WindowAction.AGAIN)
    )
    val restored = unfinished.copy(locked = 2).page()
    check(restored.title == R.string.unsaved_now && restored.lead == R.string.previous_open)
    check(WindowState(locked = 2).page().lead == R.string.saved_lead)
}

/** A station keeps its number for the whole visit, and the next visit begins anew. */
private fun numbers() {
    Numbers.clear()
    val first = vec(1.0, 2.0, .0)
    val second = vec(-1.0, 2.0, .0)
    check(Numbers.of(first) == 1 && Numbers.of(second) == 2)
    // A better fit moves the outline a little.
    check(Numbers.of(vec(-1.1, 2.1, .1)) == 2 && Numbers.of(first) == 1)
    Numbers.clear()
    check(Numbers.of(second) == 1)
}

private val stations = listOf(vec(-1.9, 2.0, -1.8), vec(1.9, 2.0, -1.8))
private val mounts = stations.map { Move(Move.NONE.r, it) }
/** Behind the user: the first two do not show what stands around it. */
private val third = vec(.6, 2.0, 2.0)

/** The cameras of this headset differ from the design by as much as those of real ones. */
private val truth =
    Rig(
        Rig.design(ImageSize.PICO).n.copyOf().also {
            for (i in listOf(0, 1)) it[i] *= 1.006
            for (i in listOf(9, 10)) it[i] *= 1.016
            it[11] += 3.0
            it[19] += .004
        },
        1.0,
        image = ImageSize.PICO,
    )

private fun paint(x: Double, y: Double, wall: Int): Double {
    fun tile(size: Double): Double {
        var h = floor(x / size).toInt() * 374761393 + floor(y / size).toInt() * 668265263
        h += wall * 1274126177 + (1000 * size).toInt()
        h = (h xor (h ushr 13)) * 1274126177
        return ((h xor (h ushr 16)) and 255) / 255.0
    }
    return .5 * tile(.31) + .3 * tile(.11) + .2 * tile(.043)
}

/** A room of 5 x 2.6 x 4.4 m with a painted cabinet in front of one wall. */
private fun picture(pose: Pose) = Cutter { eye, x, y, w, h ->
    val cam = truth.camera(pose, eye, null, 0)
    val low = doubleArrayOf(-2.5, .0, -2.2)
    val top = doubleArrayOf(2.5, 2.6, 2.2)
    val rgb = ByteArray(3 * w * h)
    for (r in 0 until h step 2) for (c in 0 until w step 2) {
        val d = mv(cam.r, truth.ray(x + c + .5, (y + r + .5) * STRETCH, eye))
        var near = 99.0
        var face = 0
        for (axis in 0..2) {
            if (abs(d[axis]) < 1e-9) continue
            val t = ((if (d[axis] > 0) top[axis] else low[axis]) - cam.o[axis]) / d[axis]
            if (t in .0..near) {
                near = t
                face = 2 * axis + if (d[axis] > 0) 1 else 0
            }
        }
        val cabinet = (-1.3 - cam.o[2]) / d[2]
        val p = add(cam.o, d, cabinet)
        if (cabinet > 0 && abs(p[0]) < .7 && p[1] < 2.3) {
            near = cabinet
            face = 9
        }
        val q = add(cam.o, d, near)
        val axis = if (face == 9) 2 else face / 2
        val b = (255 * paint(q[(axis + 1) % 3], q[(axis + 2) % 3], face)).toInt().toByte()
        for (i in 0..1) for (j in 0..1) if (r + i < h && c + j < w)
            rgb.fill(b, 3 * ((r + i) * w + c + j), 3 * ((r + i) * w + c + j) + 3)
    }
    Patch(x, y, w, h, rgb)
}

private fun look(at: DoubleArray, side: Double, t: Double): Pose {
    val eye = vec(side, 1.55 + .05 * sin(9 * side), .9 + .3 * side)
    val d = doubleArrayOf(at[0] - eye[0], at[1] - eye[1], at[2] - eye[2])
    val yaw = atan2(-d[0], -d[2]) + .05 * sin(5 * t)
    val pitch = asin(d[1] / hypot(hypot(d[0], d[1]), d[2])) - .12 * abs(sin(2 * t))
    return Pose(t, rot(pitch, yaw, .1 * sin(3 * t)), eye, DoubleArray(3), DoubleArray(3))
}

/** Looks at each station from [n] places and lets the worker take the features at once. */
private fun LensSurvey.watch(
    n: Int,
    from: Double,
    at: List<DoubleArray> = stations,
    work: (() -> Unit) -> Unit,
) {
    var t = from
    for (s in at) for (i in 0 until n) {
        val pose = look(s, -.25 + .5 * i / maxOf(n - 1, 1), t++)
        val before = count
        capture(s, pose, picture(pose))
        if (count != before) extraction().let { extract -> work { extract() } }
    }
}

private val shape = Shape("2.box", DoubleArray(0))

private fun answer(rig: Rig, error: Double): Progress {
    val known =
        Known(
            rig,
            shape,
            mounts,
            DoubleArray(2),
            .0,
            initialVariance = error * error,
            handSpread = error,
            accuracy = Accuracy(error, error),
        )
    val seen = mounts.map { Measured(it, 12, .35) }
    return Progress(Live.Phase.ALIGNED, emptyList(), seen, true, shape = shape, known = known)
}

private fun BackdropMemory.views() = around(mounts).map { it.size }

private fun full(m: BackdropMemory, what: String) =
    check(m.views().all { it >= 3 }) { "$what: ${m.views()}" }

private lateinit var stored: SelfCal.Estimate

/** A headset with a stored lens: its answer comes at once, and the fit follows. */
private fun visits(work: (() -> Unit) -> Unit) {
    // A first visit gives the lens that later ones begin with.
    val first = LensSurvey(Sightings(Rig.design(ImageSize.PICO)))
    first.watch(7, .0, work = work)
    full(first.surroundings, "before any fit")
    val from = System.nanoTime()
    stored = checkNotNull(first.finish(null, true) { true }) { "no lens from the painted room" }
    println(
        "lens ${stored.decision}, spread %.1f mm, %.1f s"
            .format(1000 * stored.spread, (System.nanoTime() - from) * 1e-9)
    )
    check(abs(stored.rig.n[9] / stored.rig.n[0] - truth.n[9] / truth.n[0]) < .002)

    val sight = Sightings(Rig.design(ImageSize.PICO), calibration = stored)
    val views = LensSurvey(sight)
    views.watch(7, 100.0, work = work)
    // The room is stored with the answer, while the cameras are still open.
    full(views.surroundingsWith(sight), "at the answer")
    check(sight.backdrops.views().all { it == 0 }) { "the cameras may not miss any view for this" }

    // The headset is taken off while the new placement is calculated.
    var on = true
    val kept = ArrayList<SelfCal.Estimate>()
    val job = ClosedSurvey(SurveyVisit("home", 1), views, sight, kept::add, { on }) { null }
    full(job.surroundings(), "when the visit closes")
    val opposite = look(vec(2.3, 1.5, 1.8), .22, 115.0)
    views.capture(null, opposite, picture(opposite))
    work(views.extraction())
    val saved = PendingSweep(sight, 2, .0, 1.55, job.surroundings())
    val waiting = RetainedSweep("home", sight, pending = job, offline = saved)
    var placed = 0
    val result =
        job.review({
            placed++
            check(kept.size == 1) { "the lens must not wait for the placement" }
            on = false
            null
        }) {
            true
        }
    check(result == null && placed == 1)
    val awake = checkNotNull(waiting.afterWorldChange())
    check(awake.pending == null && awake.needsPlacement("new frame"))
    full(awake.surroundings, "sleep during the final camera fit")
    afterTwoSleeps(awake, opposite)
    check(kept.single() !== stored && kept.single().spread < stored.spread)

    // The same visit without a sleep. The better lens makes the surroundings again.
    on = true
    val again = LensSurvey(sight)
    again.watch(7, 100.0, work = work)
    kept.clear()
    val whole = ClosedSurvey(SurveyVisit("home", 1), again, sight, kept::add, { on }) { null }
    val better = checkNotNull(whole.review({ answer(it.rig, .01) }) { true })
    check(better.sight !== sight && better.sight.calibration === kept.single())
    full(better.sight.backdrops, "through the new lens")

    // Asleep before the job begins: nothing new, and nothing stored is touched.
    on = false
    kept.clear()
    check(ClosedSurvey(SurveyVisit("home", 1), again, sight, kept::add, { on }) { null }
        .review({ error("asleep") }) { true } == null)
    check(kept.isEmpty())
}

/** Repeated changes of world preserve the survey, never the old placement. */
private fun afterTwoSleeps(first: RetainedSweep, opposite: Pose) {
    var saved = first
    repeat(2) { sleep ->
        saved = saved.freshRetry(placing = true, tried = listOf(Station("new", 2, Move.NONE)))
        repeat(3) { change ->
            saved = checkNotNull(saved.afterWorldChange())
            check(
                saved.needsPlacement("wake-$sleep-$change") && saved.tried == null && !saved.placing
            )
        }
    }
    val known = checkNotNull(answer(saved.sight.rig, .01).known)
    val recall = Recall(known, .0, saved.surroundings.around(mounts))
    val reader = Backdrops(recall.rig)
    val change = Move(rot(.0, -.48, .0), vec(.82, .15, -.43))
    for ((i, view) in listOf(look(stations[0], -.25, 100.0), opposite).withIndex()) {
        val next = Pose(200.0 + i, mm(change.r, view.r), change.at(view.p), view.w, view.v)
        if (recall.room(reader.read(next, picture(view)), Double.NaN) != null) break
    }
    val result = checkNotNull(recall.result)
    check(result.byRoom)
    val survey =
        Survey(Found("home", emptyList(), at = .0), known, .0, 1.5, saved.surroundings.around(mounts))
    val search = ReturnSearch()
    val revisit = search.begin(survey, false, null)
    search.observed(revisit, recall, result.paired)
    search.foundByRoom(revisit, recall)
    check(revisit.checkingRoom && revisit.search.result === result)
    // The room can only be refined by a fresh look, never by the same wall again.
    check(survey.updated(result, Move.NONE) == null)
    val next = revisit.search.resume()
    check(next.result == null && !next.canPlace && revisit.checkingRoom)
    lateStations(result)
    val back = recall.placed(result)
    for (i in mounts.indices) {
        val miss = norm(sub(back.bodies[i].p, change.at(mounts[i].p)))
        check(miss < .035) { "recovered station $i off by $miss m" }
    }
}

/** SteamVR starts with two mounts. The room match already places all four. */
private fun lateStations(result: Recall.Result) {
    val bodies = mounts + listOf(third, vec(-1.6, 2.0, 1.8)).map { Move(Move.NONE.r, it) }
    val seen = listOf(0, 1, 3)
    val known = Known(truth, shape, bodies, DoubleArray(4), .0, seen, .0001, .01)
    val list = bodies.mapIndexed { i, p -> Station("s$i", 2, p, if (i in seen) 12 else 0) }
    val fit = Found("saved", list, list = list, at = .0)
    val survey = Survey(fit, known, .0, 1.6, List(4) { emptyList() })
    val head = vec(.0, 1.6, .0)
    val hand = vec(.4, 1.2, -.5)
    val placed = Recall(known).placed(result)
    fun start(n: Int): TrackedFit<Found> {
        val first = checkNotNull(survey.place("wake", result, list.take(n), at = 5.0))
        return TrackedFit(first, placed, 5.0, head, result)
    }
    fun atHand(f: Found, live: List<Station> = f.list) =
        settle(live.map { it.at }, f.stations.map { it.at }, .3).at(hand)
    val correction = Move(rot(.0, .12, .0), vec(.22, .01, -.35))
    for (steps in listOf(listOf(4), listOf(3, 4))) {
        val k = start(2)
        val keep = k.keep
        keep.leap(6.0, correction)
        val before = atHand(k.first.moved("current", keep.move))
        for (n in steps) {
            val session = StationSession(list.take(n))
            check(survey.grow(k, session))
            val now = k.first.moved("current", k.keep.move)
            check(k.keep === keep && now.at == 5.0 && now.list === session.live)
            check(now.count.all == n && now.count.done == seen.count { it < n })
            check(norm(sub(atHand(now), before)) < 1e-9)
            check(norm(sub(now.stations.last().at.p, correction.at(placed.bodies[n - 1].p))) < 1e-9)
        }
    }
    // The PC can correct a shared mount at the same time as it adds two more.
    val shifted = Station("s0", 2, Move(rot(.0, .006, .0), add(bodies[0].p, vec(.01, .0, .0))))
    val corrected = listOf(shifted) + list.drop(1)
    val active = start(2)
    val before = atHand(active.first, corrected.take(2))
    check(survey.grow(active, StationSession(corrected)))
    check(norm(sub(atHand(active.first), before)) < 1e-9)
    val full = start(4)
    val original = full.first
    check(!survey.grow(full, StationSession(list.take(2))))
    check(!survey.grow(full, StationSession(list)) && full.first === original)
    val pair = start(2)
    val early = pair.first
    check(!survey.grow(pair, StationSession(list, provisional = true)))
    val moved = list.take(3) + Station("s3", 2, Move.NONE)
    check(!survey.matches(moved) && !survey.grow(pair, StationSession(moved)))
    check(!survey.grow(pair, StationSession(list.take(2) + Station("other", 2, Move.NONE))))
    // A mount that was moved, but is still listed at its old place, must not hold back the last one.
    val reduced = checkNotNull(survey.afterPush(2, list))
    val short = checkNotNull(reduced.place("wake", result, list.take(2), at = 5.0))
    val without = TrackedFit(short, Recall(reduced.known).placed(result), 5.0, head, result)
    check(!reduced.grow(without, StationSession(list.take(3))))
    check(reduced.grow(without, StationSession(list)) && without.first.misplaced == "s2")
    check(without.first.stations.map { it.id } == listOf("s0", "s1", "s3"))
    check(!reduced.grow(without, StationSession(list)))
    pair.recheck(7.0)
    val hidden = List(2) { Glimpse(it, head, .1, head, Move.NONE.r, .0, Double.POSITIVE_INFINITY) }
    repeat(3) { pair.keep.take(8.0 + it, hidden, head) }
    check(pair.keep.lost && !survey.grow(pair, StationSession(list)) && pair.first === early)
}

/** A headset without a stored lens. The cameras are closed, and the answer waits. */
private fun firstVisit() {
    val worker = Executors.newSingleThreadExecutor()
    var now = 50.0
    val kept = ArrayList<SelfCal.Estimate>()
    class Visit(qualified: Boolean = true, place: (Sightings) -> Progress?) {
        val sight = Sightings(Rig.design(ImageSize.PICO))
        val views = LensSurvey(sight)
        val first = if (qualified) answer(sight.rig, .03) else null
        val end: FirstLens

        init {
            views.watch(7, .0) { worker.submit(it).get() }
            end = FirstLens(first, sight, worker, { true }, kept::add, place, { now }, {}) { throw it }
            check(end.answer(views.surroundings) == null && !end.ready)
        }

        var lens: SelfCal.Estimate? = null

        fun fit() =
            worker
                .submit {
                    val all = views.snapshot(whole = true)
                    lens = all.read(true) { true }?.takeIf { it.verified }
                    end.fitted(all, lens, null)
                }
                .get()

        fun close(sight: Sightings, refine: (Sightings) -> Progress?) =
            ClosedSurvey(SurveyVisit("home", 1), views, sight, kept::add, { true }) { lens }
                .review(refine) { true }
    }
    try {
        val done = Visit { answer(it.rig, .01) }
        done.fit()
        // Taken off now, before the new placement: the lens is stored already.
        check(done.end.ready && kept.single() === done.lens)
        done.end.solve()
        val final = checkNotNull(done.end.answer(null))
        val sight = checkNotNull(final.sight)
        check(final.progress !== done.first && sight.calibration === done.lens)
        // Taken off now, with the answer on the screen: the room has its surroundings.
        full(done.views.surroundingsWith(sight), "at the first answer")
        full(sight.backdrops, "through the first lens")

        // Finish, at once or after the last second of the offer.
        val finished = checkNotNull(done.close(sight) { error("the lens is in the answer") })
        check(finished.corrected == null && finished.sight === sight)
        check(kept.all { it === done.lens }) { "one visit is one piece of evidence" }
        full(finished.sight.backdrops, "after Finish")

        // Another look: a new session goes on with the pictures and the lens of the answer.
        kept.clear()
        val before = sight.backdrops.views()
        val next = LensSurvey(sight)
        next.watch(1, 200.0) { worker.submit(it).get() }
        val both = next.surroundingsWith(sight).views()
        check(both.zip(before).all { (a, b) -> a >= b }) { "$before -> $both" }
        val job = ClosedSurvey(SurveyVisit("home", 1), next, sight, kept::add, { true }) { null }
        val further = checkNotNull(job.review({ null }) { true })
        check(kept.none { it === done.lens })
        full(further.sight.backdrops, "after another look")

        // The same way leads to a third station. Its look gives new evidence and new views.
        kept.clear()
        val on = LensSurvey(sight)
        on.watch(7, 300.0, listOf(third)) { worker.submit(it).get() }
        val all = mounts + Move(Move.NONE.r, third)
        val seen = on.surroundingsWith(sight).around(all).map { it.size }
        check(seen.all { it >= 3 }) { "at the answer with a third one: $seen" }
        val last = ClosedSurvey(SurveyVisit("home", 1), on, sight, kept::add, { true }) { null }
        val three = checkNotNull(last.review({ answer(it.rig, .01) }) { true })
        val views = three.sight.backdrops.around(all).map { it.size }
        check(views.all { it >= 3 }) { "after a third one: $views" }
        check(kept.none { it === done.lens })
        println("a third station: ${if (kept.isEmpty()) "the same lens" else "a new lens"}, $views")

        // The new placement is not better.
        kept.clear()
        val refused = Visit { null }
        refused.fit()
        refused.end.solve()
        val old = checkNotNull(refused.end.answer(null))
        check(old.progress === refused.first && old.sight === refused.sight)
        check(kept.single() === refused.lens)
        full(refused.sight.backdrops, "with the first placement")

        // Without a qualified placement there is no answer to send on a slow headset.
        val unsure = Visit(false) { answer(it.rig, .01) }
        now += 21
        check(unsure.end.answer(null) == null)
        unsure.fit()
        unsure.end.solve()
        val recovered = checkNotNull(unsure.end.answer(null))
        check(recovered.progress != null && recovered.sight?.calibration === unsure.lens)

        val wrong = Visit(false) { null }
        wrong.fit()
        wrong.end.solve()
        check(checkNotNull(wrong.end.answer(null)).progress == null)

        // Too late: the first answer goes out, and the closed visit still does the rest.
        kept.clear()
        val late = Visit { answer(it.rig, .01) }
        now += 19.9
        check(late.end.answer(late.views.surroundings) == null)
        now += .2
        val early = checkNotNull(late.end.answer(late.views.surroundings))
        check(early.progress === late.first && early.sight === late.sight && kept.isEmpty())
        full(late.sight.backdrops, "too late")
        val rest = checkNotNull(late.close(late.sight) { answer(it.rig, .01) })
        check(rest.corrected != null && rest.sight.calibration === kept.single())
        full(rest.sight.backdrops, "after the rest")
    } finally {
        worker.shutdownNow()
    }
    println("all ways out of a visit keep the lens and the surroundings")
}

/**
 * Insert the next request at every handoff of the serial helper. Capture can enter only on exit.
 */
private fun closingOrders() {
    fun run(request: Int): Int {
        val old = SurveyVisit.begin("room", 1)
        val sight = Sightings(Rig.design(ImageSize.PICO))
        var step = 0
        var asked = false
        fun handoff() {
            if (step++ == request) {
                SurveyVisit.requested()
                asked = true
                check(!old.current(old, "room", 1))
            }
        }
        var kept = false
        val job =
            ClosedSurvey(
                old,
                LensSurvey(sight),
                sight,
                {
                    check(!asked)
                    kept = true
                    handoff()
                },
                { true },
            ) {
                check(!asked)
                handoff()
                stored
            }
        handoff()
        val result =
            job.review({
                check(!asked && kept)
                // Between batches of the camera-free solve.
                repeat(3) { if (old.current(old, "room", 1)) handoff() }
                answer(it.rig, .01)
            }) {
                true
            }
        if (asked) check(result == null) else check(result?.corrected != null && kept)
        handoff()
        val next = SurveyVisit.begin("room", 1)
        check(next.current(next, "room", 1) && !old.current(next, "room", 1))
        check(sight.calibration == null)
        return step
    }
    repeat(run(-1)) { run(it) }
}

private var lastChoice: StationChoice? = null

private fun stationRemoval() {
    Numbers.clear()
    val focus = StationFocus()
    val first = Move(Move.NONE.r, vec(.0, .25, -2.0))
    val second = Move(Move.NONE.r, vec(.0, .25, 2.0))
    val shape = Shape("box", DoubleArray(0))
    val pair = listOf(Target(first, .2, true, shape), Target(second, 1.0, true, shape))
    val a = Move.NONE
    val b = Move(rot(.0, Math.PI, .0), a.p)
    check(focus.next(.0, a, pair) == null && focus.next(.8, a, pair) == null)
    val partial = checkNotNull(focus.next(1.0, a, pair))
    check(partial.number == 1 && partial.inStage(b).p.contentEquals(b.at(first.p)))
    val nearby = Target(Move(a.r, vec(.11, .3, -2.55)), 1.0, true, shape)
    check(partial.selected(listOf(nearby) + pair) === pair.first())
    check(partial.selected(listOf(nearby)) == null)
    check(focus.next(1.1, b, pair) == null)
    val full = checkNotNull(focus.next(2.1, b, pair.reversed()))
    focus.remove(partial)
    check(focus.request == null)
    focus.remove(full)
    check(focus.request === full && full.number == 2)
    focus.clear()
    focus.remove(full)
    check(focus.request == null)
    val side = Move(a.r, vec(.7, .25, -2.0))
    val together = pair + Target(side, 1.0, true, shape)
    val gaze = Gaze(io.github.haor.overlap.core.unit(side.p))
    check(focus.next(2.5, a, together, gaze) == null)
    check(focus.next(3.5, a, together, gaze)?.place === side)
    val far = Move(a.r, vec(.15, .31, -3.1))
    val close = Move(a.r, vec(.0, .25, -2.5))
    val nearPair = listOf(Target(close, 1.0, true, shape), Target(far, 1.0, true, shape))
    fun look(t: Double, at: Move) =
        focus.next(t, a, nearPair, Gaze(io.github.haor.overlap.core.unit(at.p)))
    check(look(4.0, close) == null)
    val old = checkNotNull(look(5.0, close))
    check(look(5.1, far) == null) { "the other station inherited the old removal button" }
    focus.remove(old)
    check(focus.request == null)
    check(look(6.1, far)?.place === far)
    // The cross is out. It is farther from the station than a look at the station may be.
    focus.clear()
    val desk = Move(a.r, vec(.0, .0, -.8))
    val other = Move(a.r, vec(-.2, .0, -.8))
    val both = listOf(Target(desk, 1.0, true, shape), Target(other, 1.0, true, shape))
    // 40 mm to the edge of the station, the line, and then 150 dp of words with the cross at their end.
    val wide = 75 * PX * .8
    val offset = .04 + 35 * PX * .8 + wide
    var pointed = false
    fun aim(t: Double, x: Double, y: Double = .0, seen: List<Target> = both): StationChoice? {
        val open = lastChoice?.let { OpenName(it, Move(a.r, vec(offset, .0, -.8)), wide, 23 * PX * .8) }
        return focus.next(t, a, seen, Gaze(io.github.haor.overlap.core.unit(vec(x, y, -.8))), open, pointed).also { lastChoice = it }
    }
    check(aim(7.0, .0) == null)
    val handle = checkNotNull(aim(8.0, .0))
    val cross = offset + wide - 23 * PX * .8
    check(Math.toDegrees(kotlin.math.atan(cross / .8)) > 7.4)
    for (k in 0..30) check(aim(8.1 + k * .1, cross) === handle) { "looking at the cross disabled it" }
    focus.remove(handle)
    check(focus.request === handle)
    // Past the name, or without a picture of this station, nothing is kept.
    check(aim(11.3, cross + .1) == null)
    aim(12.0, .0)
    val next = checkNotNull(aim(13.0, .0))
    check(next !== handle && aim(13.1, cross, seen = both.drop(1)) == null) { "the station is gone, and its cross is not" }
    aim(14.0, .0)
    checkNotNull(aim(15.0, .0))
    // A hand points at the name while the eyes are somewhere else.
    pointed = true
    val kept = checkNotNull(aim(15.1, .0, .3))
    check(aim(15.2, .1, .4) === kept)
    // Another station: at once, also when the hand is still there.
    check(aim(15.3, -.2) == null) { "the other station inherited the cross" }
    focus.remove(kept)
    check(focus.request !== kept)
    pointed = false
    // A distant station falls behind the open name. The text beside it still belongs to A.
    focus.clear()
    lastChoice = null
    val behind = Move(a.r, vec(2 * offset, .0, -1.6))
    val corner = Shape("box", doubleArrayOf(-.04, .04, .0, .04, -.04, .0))
    val overlap = both + Target(behind, 1.0, true, corner)
    check(aim(16.0, .0, seen = overlap) == null)
    val front = checkNotNull(aim(17.0, .0, seen = overlap))
    check(aim(17.1, offset - .03, seen = overlap) === front)
    check(aim(17.2, offset - .01, seen = overlap) == null) { "a name covered another outline" }
    focus.remove(front)
    check(focus.request == null)
    check(aim(18.2, offset, seen = overlap)?.place === behind)
    // Both centres can pass the tolerance of the previous handle.
    focus.clear()
    val distant = Move(a.r, vec(.0, .0, -3.0))
    val adjacent = Move(a.r, vec(.16, .0, -3.3))
    val tight = listOf(distant, adjacent).map { Target(it, 1.0, true, corner) }
    fun gazeAt(place: Move) = Gaze(io.github.haor.overlap.core.unit(place.p))
    check(focus.next(19.0, a, tight, gazeAt(distant)) == null)
    val firstOpen = checkNotNull(focus.next(20.0, a, tight, gazeAt(distant)))
    val tag = OpenName(firstOpen, Move(a.r, vec(.29, .0, -3.0)), .18, .05)
    check(tag.covers(a.p, gazeAt(adjacent).ray))
    check(focus.next(20.1, a, tight, gazeAt(adjacent), tag) == null)
    check(focus.next(21.1, a, tight, gazeAt(adjacent))?.place === adjacent)
    val removal = Removal(full.number, 3.0)
    check(removal.canUndo(7.999) && !removal.canUndo(8.0))
    check(focus.next(8.0, a, listOf(Target(first, .0, false))) == null)
    check(focus.next(9.0, a, listOf(Target(first, .0, false))) == null)
    Numbers.clear()
}

private fun eyeSamples() {
    for (unit in listOf(1L, 1_000_000L)) {
        val time = EyeClock()
        check(!time.fresh(.0, 0L))
        check(!time.fresh(.1, unit))
        check(time.fresh(.2, 2 * unit))
        check(time.fresh(.3, 2 * unit))
        check(!time.fresh(.41, 2 * unit))
        check(!time.fresh(.5, unit) && time.samples == 2)
        // An occasional fresh sample must not keep restarting the head fallback.
        for (i in 1L..5L) check(!time.fresh(.5 + i * .4, unit * i))
    }
    val h = Move(Move.NONE.r, vec(.0, 1.6, .0))
    val q = doubleArrayOf(.0, .0, .0, 1.0)
    check(eyeRay(h, h.p, q)!!.contentEquals(vec(.0, .0, -1.0)))
    check(eyeRay(h, Move.NONE.p, q) == null)
    check(eyeRay(h, h.p, doubleArrayOf(.0, 1.0, .0, .0)) == null)
    check(eyeRay(h, h.p, DoubleArray(4)) == null)
    check(eyeRay(h, vec(Double.NaN, .0, .0), q) == null)
}

private fun optionalEyes() {
    class Source(override val unsupported: String? = null) : EyeSource {
        var starts = 0
        var stops = 0
        override var ready = false
        var stamp = 0L
        var calibrated = true
        var broken = false

        override fun start() {
            starts++
        }

        override fun stop() {
            stops++
        }

        override fun read(clock: EyeClock, now: Double, head: Move): DoubleArray? {
            check(ready && !broken)
            if (!clock.fresh(now, stamp)) return null
            val turn = if (calibrated) doubleArrayOf(.0, .0, .0, 1.0) else DoubleArray(4)
            return eyeRay(head, head.p, turn)
        }
    }
    fun headOnly(eyes: EyeReader) {
        val guide = Guide(null)
        val head = Move.NONE
        val at = vec(.0, .2, -2.0)
        for (i in 0..10) {
            val now = i * .1
            check(eyes.read(now, head) == null)
            val spot = Spotted(at, .6, .0, now)
            guide.next(now, head, Progress(Live.Phase.LOOKING, listOf(spot), emptyList(), false))
        }
        check(guide.aim.at === at)
    }
    EyeReader({ false }, { error("refused") }, {}).use(::headOnly)
    for (reason in listOf("DEVICE_NOT_SUPPORTED", "WITHOUT_PERMISSION")) {
        val unsupported = Source(reason)
        var calls = 0
        EyeReader({ true }, { unsupported.also { calls++ } }, {}).use(::headOnly)
        check(calls == 1 && unsupported.starts == 0 && unsupported.stops == 0)
    }
    val live = Source().apply { ready = true }
    var attempts = 0
    fun connect(): Source =
        when (++attempts) {
            1 -> error("service unavailable")
            2 -> Source("NOT_IN_FULL_SPACE")
            else -> live
        }
    EyeReader({ true }, ::connect, {}).use { reader ->
        fun read(now: Double): DoubleArray? {
            live.stamp++
            return reader.read(now, Move.NONE)
        }
        check(read(.0) == null && read(.1) == null && attempts == 1)
        check(read(1.0) == null && read(2.0) == null && read(2.1) != null)
        live.broken = true
        check(read(2.2) == null && live.stops == 1)
        live.broken = false
        live.stamp = 0
        check(read(2.3) == null && attempts == 3)
        check(read(3.3) == null && read(3.4) != null && live.starts == 2)
    }
    check(live.stops == 2)
    val source = Source()
    val notes = mutableListOf<String>()
    var permission = true
    EyeReader({ permission }, { source }, { notes += it }).use { reader ->
        headOnly(reader)
        check(source.starts == 1 && source.stops == 0) { "pending keeps the registration" }
        source.ready = true
        source.calibrated = false
        fun sample(i: Int, fresh: Boolean = true): DoubleArray? {
            if (fresh) source.stamp++
            return reader.read(i * .1, Move.NONE)
        }
        for (i in 11..14) check(sample(i) == null)
        source.calibrated = true
        check(sample(15) != null && source.starts == 1)
        check(sample(18, fresh = false) == null)
        check(sample(19) == null && sample(20) != null)
        permission = false
        check(sample(21) == null && source.stops == 1)
    }
    check(source.stops == 1 && notes.single() == "eye support=WITHOUT_PERMISSION samples=7")
}
