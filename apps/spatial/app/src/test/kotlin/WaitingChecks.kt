package io.github.haor.overlap

import io.github.haor.overlap.core.Find
import io.github.haor.overlap.core.ImageSize
import io.github.haor.overlap.core.Known
import io.github.haor.overlap.core.LensSurvey
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Patch
import io.github.haor.overlap.core.Pause
import io.github.haor.overlap.core.PendingSweep
import io.github.haor.overlap.core.Pose
import io.github.haor.overlap.core.Rig
import io.github.haor.overlap.core.Shape
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.Spotted
import io.github.haor.overlap.core.Wake
import io.github.haor.overlap.core.rot
import io.github.haor.overlap.core.vec
import java.nio.file.Files
import kotlin.math.cos
import kotlin.math.sin

/** A stream of small SteamVR corrections must not keep solving the same pictures. */
private fun listCorrections(recent: RetainedSweep, session: StationSession) {
    val list = session.live
    val answer = Found(recent.room, list, list = list, at = .0)
    val saved = recent.freshRetry(tried = list)
    fun shifted(m: Double) =
        listOf(list[0], Station(list[1].id, 2, Move(Move.NONE.r, vec(m, .0, 3.0))))
    val current = session.received(shifted(.004))
    fun aligned(next: StationSession, crops: RetainedSweep = saved) =
        crops.retry(next, recent.room, answer, confirmed = true)
    check(saved.retry(current, recent.room, answer)) // No confirmation yet.
    check(!aligned(current))
    check(aligned(current, saved.freshRetry(rejection = Rejection.ACCURACY)))
    // Another 4 mm from this update is already 8 mm from the accepted measurement.
    check(aligned(current.received(shifted(.008))))
    check(aligned(current.received(list.reversed())))
    check(aligned(current.received(list + Station("another", 2, Move.NONE))))
    check(aligned(StationSession(current.live, true)))
    val lean = Move(rot(.01, .0, .0), DoubleArray(3))
    val levelled = list.map { Station(it.id, it.kind, lean * it.at) }
    check(aligned(current.received(levelled)))
    saved.request()
    check(aligned(current))
}

/**
 * No Android clock, emulator or user data. Use synthetic finder crops and the on-device file
 * format.
 */
internal fun waitingChecks() {
    val sight = Sightings(Rig.design(ImageSize.PICO))
    fun detection(x: Float): Find {
        val points = FloatArray(22)
        for (i in 0..10) {
            points[2 * i] = x + if (i < 3) 0f else (26 * cos(i * Math.PI / 4)).toFloat()
            points[2 * i + 1] = 610f + if (i < 3) 0f else (26 * sin(i * Math.PI / 4)).toFloat()
        }
        return Find(.95f, points)
    }
    repeat(28) { i ->
        val pose = Pose(i * .25, Move.NONE.r, vec(.0, 1.55, .0), DoubleArray(3), DoubleArray(3))
        val spots =
            sight.spots(i, pose, listOf(detection(if (i < 14) 520f else 1070f))) { eye, x, y, w, h
                ->
                Patch(x, y, w, h, ByteArray(3 * w * h) { (it + i + eye).toByte() })
            }
        sight.take(spots, most = 0, lens = false)
    }
    check(sight.groups == 2)
    val snapshot = PendingSweep(sight, 2, .05, 1.55)
    val list = List(2) { Station("s$it", 2, Move(Move.NONE.r, vec(.0, .0, it * 3.0))) }
    val measured = Measurement(list, 7.0)
    // The last preview can lose a station, and a new link clears the preview altogether.
    for (preview in listOf(list.take(1), emptyList())) {
        val shown = measured.windowPlaces(preview)
        check(shown == list && shown.size == measured.count) { "the window lost the saved pair" }
    }
    check(Measurement().windowPlaces(list.take(1)) == list.take(1))
    val later = list.map { Spotted(it.at.p, 7.0, .5, 9.0, it.at) }
    check(measured.updated(later.reversed())?.places?.map { it.at } == list.map { it.at })
    check(measured.updated(later.take(1)) == null)
    check(measured.updated(later.take(1) + later.first()) == null)
    check(measured.updated(later.take(1) + Spotted(list[1].at.p, 8.2, .44, 9.0)) == null)
    val live = StationSession().received(list)
    val first = RetainedSweep("before", sight, offline = snapshot)
    retryLifetime(first, live)
    poseGap(first, live)
    offlineSleep(first, live)
    val interrupted = first.afterSolve(list, 60.0, completed = false, rejection = null, null)
    check(interrupted.retry(live, "before") && !interrupted.rejects(live, 180.0))
    check(!interrupted.due(list, 64.9) && interrupted.due(list, 65.0))
    interrupted.request()
    check(!interrupted.due(list, 60.9) && interrupted.due(list, 61.0))
    var now = 61.0
    for (delay in listOf(10, 20, 40, 60, 60)) {
        interrupted.afterSolve(list, now, completed = false, rejection = null, null)
        check(!interrupted.due(list, now + delay - .1) && interrupted.due(list, now + delay))
        now += delay
    }
    val changed = list.toList()
    check(interrupted.due(changed, now - 1))
    interrupted.afterSolve(changed, now, completed = false, rejection = null, null)
    check(!interrupted.due(changed, now + 4.9) && interrupted.due(changed, now + 5))
    val failed = interrupted.afterSolve(list, now + 5, completed = true, rejection = Rejection.LIST, null)
    val weak = first.afterSolve(list, now, true, Rejection.ACCURACY, null)
    check(weak.rejects(live, now) && !weak.retry(live, "before"))
    check(stationCheck(false, true, false, weak.rejection) == "accuracy")
    check(stationCheck(false, true, true, weak.rejection) == "accuracy_again")
    check(!weak.rejects(StationSession(list, true), now))
    check(!weak.rejects(StationSession(changed, false), now))
    check(weak.retry(StationSession(changed, false), "before"))
    check(failed.rejects(live, .0))
    check(!failed.rejects(StationSession(list, true), 180.0))
    check(!failed.rejects(StationSession(), 180.0))
    check(!failed.freshRetry(rejection = null).rejects(live, 180.0))
    val larger = list + Station("third", 2, Move.NONE)
    val previous = Found("before", larger, list = larger, at = .0)
    check(!failed.retry(live, "before"))
    check(failed.retry(live.received(larger), "before"))
    check(!failed.rejects(live.received(larger), 180.0))
    val four = failed.freshRetry(offline = PendingSweep(sight, 4, .05, 1.55))
    val pair = StationSession().received(list, now = 10.0)
    check(!four.rejects(pair, 129.9))
    check(four.rejects(pair.received(list.toList(), now = 129.0), 130.0))
    val third = pair.received(larger, now = 131.0)
    check(four.retry(third, "before") && !four.rejects(third, 300.0))
    check(!four.freshRetry(tried = larger).rejects(third, 132.0))
    check(failed.reusable("before", 86400.0, previous, larger))
    val recent = RetainedSweep("before", sight, until = 120.0)
    listCorrections(recent, live)
    check(recent.reusable("before", 119.9, previous, list))
    check(!recent.reusable("before", 120.0, previous, list))
    check(!recent.reusable("new", 10.0, previous, list))
    check(
        !recent.reusable("before", 10.0, previous, listOf(list[0], Station("other", 2, Move.NONE)))
    )
    check(!first.retry(StationSession(), "before"))
    check(first.retry(live, "before") && !first.needsPlacement("before"))
    // A long wait, a display pause preserving the frame and a change of world.
    check(first.until > 86400.0 && first.freshRetry(tried = list).retry(live, "before").not())
    val after = checkNotNull(first.afterWorldChange())
    check(after.retry(live, "after") && after.needsPlacement("after"))
    check(!after.retry(StationSession(list, true), "after"))
    val fitting = after.freshRetry(tried = list, placing = true)
    check(fitting.placingIn(live, "after"))
    check(!fitting.placingIn(live.received(larger), "after"))
    check(!fitting.placingIn(StationSession(list, true), "after"))
    check(!failed.placingIn(live, "after"))
    check(fitting.until > 86400.0)
    val placed = fitting.placed(live, 86400.0)
    check(!placed.placingIn(live, "after") && placed.until == 86460.0)
    check(placed.afterWorldChange() == null)
    val partial = fitting.freshRetry(offline = PendingSweep(sight, 3, .05, 1.55))
    check(partial.placed(live, 86400.0).until.isInfinite())
    check(RetainedSweep("before", sight, until = 60.0).afterWorldChange() == null)

    // The guide can continue or lose the pair while the saved sweep waits for a PC.
    sight.clear()
    check(snapshot.sight.groups == 2 && snapshot.sight.nextId == 28) {
        "the late solver lost the saved pair"
    }
    val job = ClosedSurvey(SurveyVisit("before", 1), LensSurvey(sight), sight, {}, { true }) { null }
    val reviewed = checkNotNull(job.review(source = snapshot.sight) { true })
    check(reviewed.sight.groups == 2 && reviewed.sight.nextId == 28)
    val visit = VisitStart(WindowAction.AGAIN)
    val previousSweep =
        PreviousMeasurement(
            visit,
            "before",
            measured,
            null,
            null,
            failed,
            SweepStorage.SAVED,
            false,
        )
    check(previousSweep.restore("before", 6.0)?.pictures === failed)
    check(previousSweep.restore("before", 6.0)?.result?.places == list)
    val asleep = checkNotNull(previousSweep.restore("after", 7.0))
    check(asleep.result.count == 2 && asleep.result.places.isEmpty())
    check(asleep.storage == SweepStorage.SAVED && asleep.pictures?.needsPlacement("after") == true)
    check(asleep.pictures?.retry(live, "after") == true)
    visit.complete = true
    check(previousSweep.restore("before", 8.0) == null)

    val folder = Files.createTempDirectory("offline-room").toFile()
    try {
        val disk = WaitingRoom(folder, "one", ImageSize.PICO)
        disk.save(snapshot)
        val restart = checkNotNull(WaitingRoom(folder, "one", ImageSize.PICO).load())
        check(restart.count == 2 && restart.headY == 1.55 && restart.floor == .05)
        check(restart.sight.groups == 2 && restart.sight.nextId == 28)
        // Never compare timestamps from different boots or use the old world as the current one.
        val cold = RetainedSweep("", restart.sight, offline = restart)
        check(cold.needsPlacement("process") && cold.needsPlacement("new boot"))
        check(cold.retry(live, "new boot"))
        check(!cold.retry(StationSession(), "new boot"))
    } finally {
        folder.deleteRecursively()
    }
}

/** A request must not cancel a solve. A new owner of the pictures starts a fresh attempt. */
private fun retryLifetime(first: RetainedSweep, live: StationSession) {
    val list = live.live
    val fresh = live.ended().received(list.toList())
    val source = first.freshRetry(tried = list)
    val fit = Found(first.room, list, list = list, at = .0)
    fun needsRequest(s: RetainedSweep) = s.retry(fresh, "awake", fit.moved("awake", Move.NONE))
    val foreign = checkNotNull(source.afterWorldChange()).freshRetry(tried = list)
    check(!needsRequest(foreign))
    check(foreign.afterSolve(fresh.live, 2.0, false, null, null) === foreign)
    foreign.request()
    check(needsRequest(foreign) && !foreign.due(fresh.live, 2.5))
    val job =
        ClosedSurvey(SurveyVisit("awake", 1), LensSurvey(first.sight), first.sight, {}, { true }) {
            null
        }
    val queued = foreign.freshRetry(pending = job)
    check(queued.due(fresh.live, 2.5) && !needsRequest(queued))
    queued.afterSolve(fresh.live, 3.0, false, null, null)
    queued.request()
    val taken = queued.freshRetry(pending = null)
    check(taken.due(fresh.live, 3.5) && !needsRequest(taken))
    check(foreign.afterSolve(list, 3.0, true, null, null).due(fresh.live, 3.0))
    check(!live.ended().needsSolve(null) && fresh.needsSolve(list))
}

/** The PC list and the fresh map can arrive in either order after Finish. */
private fun offlineSleep(first: RetainedSweep, live: StationSession) {
    val list = live.live
    val head = vec(.0, 1.55, .0)
    val fit = Found("before", list, list = list, at = 10.0)
    val known =
        Known(
            first.sight.rig,
            Shape("2.box", DoubleArray(0)),
            list.map { it.at },
            DoubleArray(2),
            .0,
        )
    val full = Survey(fit, known, .0, head[1], List(2) { emptyList() })
    val still = Pause.Comparison(true, .0, .0)
    val closing =
        ClosedSurvey(SurveyVisit("before", 0), LensSurvey(first.sight), first.sight, {}, { true }) {
            null
        }

    fun replay(
        duration: Double,
        early: Boolean = false,
        source: RetainedSweep = first,
        comparison: Pause.Comparison? = still,
        disconnect: Boolean = false,
        twice: Boolean = false,
    ): Boolean {
        val wake = Wake(Device.rest)
        val tracking = Pause()
        var now = 10.0
        wake.look(now, true, .0)
        tracking.pose(now)
        tracking.watched()
        var sweep = source
        var world = "before"
        repeat(if (twice) 2 else 1) { round ->
            wake.look(now, false, .0)
            sweep = checkNotNull(sweep.afterWorldChange(world, measuredAt = now))
            check(!wake.mayOpen(now) && sweep.pending == null)
            check(sweep.onMap(fit, full, now, head, tracking) == null)
            if (early) check(sweep.retry(live, "off"))
            now += duration
            // A further sleep clock tick in the dark must not break the chain.
            sweep = checkNotNull(sweep.afterWorldChange("off", measuredAt = now))
            world = "awake-$round"
            if (disconnect) tracking.disconnected()
            repeat(24) { i ->
                now += .1
                wake.look(now, true, .0)
                wake.pose(now)
                val map = if (twice && round == 0) still else comparison
                tracking.pose(now, map = map.takeIf { i == 7 })
                val before = sweep
                if (i == 7) {
                    sweep.afterSolve(list, now, false, null, null)
                    sweep.request()
                }
                sweep = sweep.afterSleep(world, now, wake, tracking)
                if (i == 7) check(sweep.due(list, now) == (sweep !== before))
                check(!wake.mayOpen(now))
                if (i < 7) check(!sweep.reliesOnMap(world))
                check(sweep.needsPlacement(world) && sweep.retry(live, world))
            }
        }
        // An unchanged map is not a fresh sighting. Only a later observation clears the check.
        val current = fit.moved(world, Move.NONE)
        val k = sweep.onMap(current, full, now, head, tracking) ?: return false
        check(sweep.onMap(fit, full, now, head, tracking) == null)
        check(k.checking && k.byMap && k.keep.seen == 10.0)
        sweep.afterSolve(list, now, false, null, null)
        check(!sweep.due(list, now))
        val without = sweep.withoutMap()
        check(without.due(list, now) && without.onMap(current, full, now, head, tracking) == null)
        check(sweep.afterWorldChange(world)!!.onMap(current, full, now, head, tracking) == null)
        val placed = sweep.freshRetry(tried = list, placing = true).placed(live, now)
        check(!placed.reliesOnMap(world))
        fun shifted(m: Double) =
            listOf(list[0], Station(list[1].id, 2, Move(Move.NONE.r, vec(m, .0, 3.0))))
        val corrected = live.received(shifted(.004))
        check(corrected !== live && current.fits(corrected.live))
        // The pictures still belong to the original room. A small correction must preserve
        // the restored fit while its tracker waits for the first station.
        check(placed.needsPlacement(world) && !placed.retry(corrected, world, current))
        check(!placed.retry(live.ended().received(shifted(.004)), world, current))
        check(placed.retry(corrected, world)) // The placement was withdrawn.
        check(placed.retry(corrected, "jump", current))
        check(placed.retry(live.received(shifted(.008)), world, current))
        check(placed.retry(live.received(list + Station("third", 2, Move.NONE)), world, current))
        k.unmoved(now, 0)
        check(!k.checking && !k.byMap)
        check(!placed.retry(corrected, world, current, confirmed = true))
        return true
    }

    for (duration in listOf(5.0, 60.0, 600.0)) for (early in listOf(false, true)) {
        check(replay(duration, early))
        check(replay(duration, early, first.freshRetry(pending = closing)))
    }
    check(replay(5.0, twice = true))
    check(!replay(5.0, twice = true, comparison = null))
    check(!replay(5.0, twice = true, comparison = Pause.Comparison(false, .0, .0)))
    check(!replay(5.0, comparison = Pause.Comparison(true, .01, .0)))
    check(!replay(5.0, comparison = null))
    check(!replay(5.0, disconnect = true))
    check(!replay(5.0, source = first.freshRetry(room = "")))
    check(!replay(5.0, source = first.freshRetry(offline = PendingSweep(first.sight, 3, .0, 1.55))))
}

/** A late answer can only use a map comparison that covers its own sweep. */
private fun poseGap(first: RetainedSweep, live: StationSession) {
    val waiting = checkNotNull(first.afterWorldChange("before", 10.0))
    val still = Pause.Comparison(true, .0, .0)
    fun gap() =
        Pause().apply {
            pose(9.68)
            watched()
            pose(10.0)
            repeat(6) { pose(10.1 + it * .1) }
        }
    val tracking = gap()
    check(waiting.needsPlacement("after") && waiting.acrossGap("after", 10.6, tracking) == null)
    tracking.pose(10.7, map = still)
    val ready = checkNotNull(waiting.acrossGap("after", 10.71, tracking))
    check(!ready.needsPlacement("after") && ready.retry(live, "after"))
    check(ready.reliesOnMap("after") && ready.acrossGap("after", 10.72, tracking) == null)
    check(ready.afterWorldChange()!!.needsPlacement("new"))
    check(ready.offline === first.offline && ready.sight === first.offline!!.sight)
    check(waiting.acrossGap("after", 11.1, tracking) == null)
    // A later comparison cannot vouch for pictures from disk or an earlier world.
    for (old in listOf(first.freshRetry(room = ""), waiting)) {
        val other = checkNotNull(old.afterWorldChange("after", 10.0))
        check(other.acrossGap("new", 10.71, tracking) == null)
    }
    for (bad in listOf(Pause.Comparison(false, .0, .0), Pause.Comparison(true, .38, .0))) {
        val moved = gap()
        moved.pose(10.7, map = bad)
        moved.pose(10.8, map = still)
        check(waiting.acrossGap("after", 10.81, moved) == null)
    }
    val broken = gap()
    broken.disconnected()
    broken.pose(10.7, map = still)
    check(waiting.acrossGap("after", 10.71, broken) == null)
}
