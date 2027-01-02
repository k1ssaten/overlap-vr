package io.github.haor.overlap

import io.github.haor.overlap.core.Glimpse
import io.github.haor.overlap.core.ImageSize
import io.github.haor.overlap.core.TrackedFit
import io.github.haor.overlap.core.Known
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Pose
import io.github.haor.overlap.core.Rig
import io.github.haor.overlap.core.Shape
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.add
import io.github.haor.overlap.core.facing
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.unit
import io.github.haor.overlap.core.vec

internal fun stationLookChecks() {
    val head = Move.NONE.p
    val front = vec(.0, .0, -2.0)
    val bodies = listOf(vec(-2.0, .0, .0), vec(2.0, .0, .0), front).map { facing(it, head) }
    val shape = Shape("box", doubleArrayOf(-.04, -.04, .0, .04, -.04, .0, .04, .04, .0, -.04, .04, .0))
    val list = bodies.mapIndexed { i, at -> Station("s$i", 2, at, if (i == 2) 0 else 12) }
    val fit = Found("home", list, margin = 99.0, list = list, at = .0)
    val known = Known(Rig.design(ImageSize.PICO), shape, bodies, DoubleArray(3), .0, listOf(0, 1), .0001, .012)
    val k = TrackedFit(fit, known, .0, head)
    val pose = Pose(16.0, Move.NONE.r, head, head, head)
    fun from(x: Double): Pose {
        val eye = vec(x, .0, .0)
        return Pose(16.0, facing(eye, front).r, eye, head, head)
    }
    val side = from(.35)
    fun step(i: Int) = if (i % 2 == 0) pose else side
    fun views(move: Double, bias: Double = .0) =
        listOf(-.2, -.18, .2).map { x ->
            val eye = vec(x, .0, .0)
            val p = add(front, vec(.0, .0, -move))
            val at = add(p, unit(sub(p, eye)), bias)
            Glimpse(2, eye, .0, at, bodies.last().r, .0, .2)
        }
    val session = StationSession(list)
    val idle = StationLooks()
    check(idle.plan(k, fit, StationSession(list.take(2)), pose, 16.0) == null)
    check(idle.plan(k, fit, StationSession(list, provisional = true), pose, 16.0) == null)
    check(2 !in k.due(k.indices) { 16.0 })
    val before = k.keep.next
    fun checkLook(d: Double, bias: Double = .0): StationMarks {
        val looks = StationLooks()
        check(looks.plan(k, fit, session, pose, 1.0) == null)
        val first = checkNotNull(looks.plan(k, fit, session, pose, 16.0))
        check(!first.begin(16.0, 3, pose) && first.begin(16.0, 2, pose))
        val g = views(d, bias)
        check(first.finish(g.take(2)) == StationMarks())
        check(looks.plan(k, fit, session, side, 75.9) == null)
        check(looks.plan(k, fit, session, from(-.2), 76.0) == null)
        val second = checkNotNull(looks.plan(k, fit, session, side, 76.0))
        check(!second.begin(76.0, 1, from(-.18)))
        check(second.begin(76.0, 1, side))
        check(!second.newView(from(-.18)) && second.newView(side))
        val marks = second.finish(g.takeLast(1))
        if (marks != StationMarks()) check(looks.plan(k, fit, session, pose, 137.0) == null)
        return marks
    }
    val correct = checkLook(.0)
    check(correct.confirmed == setOf("s2") && fit.forWindow(correct).count.done == 3)
    check(fit.count.done == 2 && known.seen == listOf(0, 1) && k.keep.next == before)
    for (move in listOf(.1, .2, .5)) check(checkLook(move).mismatched == setOf("s2"))
    // The outline range alone would put the displaced station only 10 mm from the list.
    check(checkLook(.1, -.09) == StationMarks())
    val missing = StationLooks()
    repeat(10) { i ->
        val now = 16.0 + i * 60
        val look = checkNotNull(missing.plan(k, fit, session, step(i), now))
        check(look.begin(now, 1, step(i)) && look.finish(emptyList()) == StationMarks())
    }
    check(missing.plan(k, fit, session, side, 700.0) == null)
    val later = checkNotNull(missing.plan(k, fit, session, pose, 700.0))
    check(later.begin(700.0, 1, pose) && "s2" in later.finish(views(.0)).confirmed)
    // The PC can correct an already aligned list without the headset solving it again.
    fun shifted(dx: Double) =
        list.mapIndexed { i, station ->
            if (i == 1) Station(station.id, station.kind, Move(station.at.r, add(station.at.p, vec(dx, .0, .0))))
            else station
        }
    val saved = RetainedSweep("home", Sightings(known.rig), until = 120.0, tried = list)
    val budget = StationLooks()
    var live = session
    var starts = 0
    repeat(12) { i ->
        val now = 16.0 + i * 5
        live = live.received(if (i % 2 == 0) list else shifted(.004), now = now)
        check(!saved.retry(live, "home", fit, confirmed = true))
        val attempt = budget.plan(k, fit, live, pose, now)
        if (attempt != null && attempt.begin(now, 2, pose)) {
            starts++
            attempt.finish(emptyList())
        }
    }
    check(starts == 1) { "A correction renewed the camera budget: $starts starts in 55 s" }

    // A fresh fit of the same list must not inherit a judgement or even a partial bearing.
    val fresh = Found("new", list, margin = 99.0, list = list, at = 70.0)
    val replacement = TrackedFit(fresh, known, 70.0, head)
    check(fresh.forWindow(correct).count.done == 2)
    val revised = StationLooks()
    fun see(now: Double, tracker: TrackedFit<Found>, shots: List<Glimpse>): StationMarks {
        val at = from(shots.first().eye[0])
        val attempt = checkNotNull(revised.plan(tracker, tracker.first, session, at, now))
        check(attempt.begin(now, 2, at))
        return attempt.finish(shots)
    }
    val g = views(.0)
    check(see(16.0, k, g).confirmed.size == 1)
    revised.listChanged(shifted(.004))
    check(revised.marks.confirmed.size == 1)
    check(see(100.0, replacement, g.take(2)) == StationMarks())
    check(see(160.0, k, g.takeLast(1)) == StationMarks())
    check(see(220.0, k, g).confirmed.size == 1)
    revised.listChanged(shifted(.008))
    check(revised.marks == StationMarks())

    // SteamVR finds the stations one by one. A verdict cannot be repeated.
    val four = list + Station("s3", 2, facing(vec(.0, .0, 2.0), head), 12)
    val full = Found("home", four, margin = 99.0, list = four, at = .0)
    val measured = Known(known.rig, shape, four.map { it.at }, DoubleArray(4), .0, listOf(0, 1, 3), .0001, .012)
    val tracker = TrackedFit(full, measured, .0, head)
    // A look can finish before the PC lists the last mount of the same survey.
    val grown = Found("home", four, margin = 99.0, list = four, at = .0, surveyId = fit.surveyId)
    for (moved in listOf(false, true)) {
        val looks = StationLooks()
        repeat(10) { i ->
            val now = 16.0 + i * 60
            val trial = checkNotNull(looks.plan(k, fit, session, step(i), now))
            check(trial.begin(now, 2, step(i)))
            trial.finish(if (i == 9) views(if (moved) .1 else .0) else emptyList())
        }
        looks.listChanged(four)
        val verdict = looks.marks.forFit(grown)
        check(("s2" in verdict.confirmed) == !moved && ("s2" in verdict.mismatched) == moved)
        check(grown.forWindow(verdict).count.done == if (moved) 3 else 4)
        check(verdict.forFit(full) == StationMarks())
        check(verdict.forList(four.takeLast(2)) == StationMarks())
        looks.listChanged(listOf(four[3], four[1], four[0]))
        check(looks.marks.confirmed.isEmpty() && looks.marks.mismatched.isEmpty())
        looks.listChanged(four)
        check(looks.marks == verdict)
        looks.listChanged(shifted(.008) + four.last())
        check(looks.marks == StationMarks())
    }

    // Two verdicts of one survey, earned before and after the PC has listed the last mount.
    val both = StationMarks().confirm("s2", fit).confirm("s3", grown)
    val corrected = four.last().let { Station(it.id, it.kind, Move(it.at.r, add(it.at.p, vec(.012, .0, .0)))) }
    check(both.forFit(grown) == both && both.forList(four) == both)
    check(both.forList(list + corrected).confirmed == setOf("s2"))
    check(both.forList(shifted(.008) + four.last()) == StationMarks())

    for (tries in listOf(1, 10)) for (moved in listOf(false, true)) {
        val looks = StationLooks()
        repeat(tries) { i ->
            val now = 16.0 + i * 60
            val trial = checkNotNull(looks.plan(tracker, full, StationSession(four), step(i), now))
            check(trial.begin(now, 2, step(i)))
            trial.finish(if (i + 1 == tries) views(if (moved) .1 else .0) else emptyList())
        }
        fun display(live: List<Station>) {
            looks.listChanged(live)
            val present = live.any { it.id == "s2" }
            val marks = looks.marks.forFit(full)
            check(("s2" in marks.confirmed) == (present && !moved))
            check(("s2" in marks.mismatched) == (present && moved))
            check(full.forWindow(marks).count.done == if (present && !moved) 4 else 3)
        }
        for (size in listOf(0, 1, 2, 3, 4, 2, 4)) display(four.take(size))
        display(listOf(four[3], four[2]))
        display(shifted(.004).take(2))
        display(four)
        check(looks.plan(tracker, full, StationSession(four), pose, 700.0) == null)
        looks.listChanged(shifted(.008).take(2))
        looks.listChanged(four)
        check(looks.marks == StationMarks())
    }

    // A common change of tracking frame keeps the verdict. A partly seen outline
    // must collect new rays in that frame before it can earn a verdict.
    val by = Move(Move.NONE.r, vec(.05, .0, .0))
    val slipped = fit.moved("home", by)
    val movedBodies = bodies.map { by * it }
    val placed = Known(known.rig, shape, movedBodies, DoubleArray(3), .0, known.seen, .0001, .012)
    val returned = TrackedFit(slipped, placed, 40.0, head)
    val ticked = StationLooks()
    val partial = StationLooks()
    fun observeAtStart(looks: StationLooks, views: List<Glimpse>) {
        val attempt = checkNotNull(looks.plan(k, fit, session, pose, 16.0))
        check(attempt.begin(16.0, 1, pose))
        attempt.finish(views)
    }
    observeAtStart(ticked, g)
    observeAtStart(partial, g.take(2))
    check(slipped.forWindow(ticked.marks).count.done == 3)
    check(ticked.plan(returned, slipped, session, pose, 100.0) == null)
    check(slipped.forWindow(ticked.marks).count.done == 3)
    val after = checkNotNull(partial.plan(returned, slipped, session, pose, 100.0))
    check(after.begin(100.0, 1, pose))
    val last = g.last()
    val shiftedRay = Glimpse(2, by.at(last.eye), .0, by.at(last.at), last.start, .0, .2)
    check(after.finish(listOf(shiftedRay)) == StationMarks())

    // Another list cannot bypass the pause, and a competing plan goes stale after the start.
    budget.listChanged(emptyList())
    val again = StationSession().received(list.toList(), now = 70.0)
    check(budget.plan(replacement, fresh, again, side, 75.9) == null)
    val first = checkNotNull(budget.plan(replacement, fresh, again, pose, 100.0))
    val competing = checkNotNull(budget.plan(replacement, fresh, again, pose, 100.0))
    check(!first.begin(100.0, null, pose) && first.begin(100.0, 2, pose))
    check(!competing.begin(100.0, 2, side) && !competing.begin(160.0, 2, side))
    val turn = Pose(160.0, facing(head, vec(.3, .0, -2.0)).r, head, head, head)
    check(budget.plan(replacement, fresh, again, turn, 160.0) == null)
    check(budget.plan(replacement, fresh, again, from(.05), 160.0) == null)
    check(budget.plan(replacement, fresh, again, side, 160.0) != null)

    val interrupted = StationLooks()
    val look = checkNotNull(interrupted.plan(k, fit, session, pose, 16.0))
    check(look.begin(16.0, 1, pose))
    k.recheck(16.1)
    check(!look.valid() && look.finish(views(.0)) == StationMarks())
}
