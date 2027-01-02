package io.github.haor.overlap

import io.github.haor.overlap.core.Find
import io.github.haor.overlap.core.ImageSize
import io.github.haor.overlap.core.Known
import io.github.haor.overlap.core.LensSurvey
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.OtherSystem
import io.github.haor.overlap.core.Patch
import io.github.haor.overlap.core.Pause
import io.github.haor.overlap.core.PendingSweep
import io.github.haor.overlap.core.Pose
import io.github.haor.overlap.core.Rig
import io.github.haor.overlap.core.Shape
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.Spotted
import io.github.haor.overlap.core.Stored
import io.github.haor.overlap.core.Wake
import io.github.haor.overlap.core.rot
import io.github.haor.overlap.core.vec
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.math.cos
import kotlin.math.sin

/** A stream of small SteamVR corrections must not keep solving the same pictures. */
private fun listCorrections(recent: Seen, session: StationSession) {
    val list = session.live
    val answer = Found(recent.room, list, list = list, at = .0)
    val saved = recent.copy(tried = list)
    fun shifted(m: Double) =
        listOf(list[0], Station(list[1].id, 2, Move(Move.NONE.r, vec(m, .0, 3.0))))
    val current = session.received(shifted(.004))
    fun aligned(next: StationSession, crops: Seen = saved) =
        crops.retry(next, recent.room, answer, confirmed = true)
    check(saved.retry(current, recent.room, answer)) // No confirmation yet.
    check(!aligned(current))
    check(aligned(current, saved.copy(rejection = Rejection.ACCURACY)))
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
    val first = Seen("before", sight, offline = snapshot)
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
    check(!failed.copy(rejection = null).rejects(live, 180.0))
    val larger = list + Station("third", 2, Move.NONE)
    val previous = Found("before", larger, list = larger, at = .0)
    check(!failed.retry(live, "before"))
    check(failed.retry(live.received(larger), "before"))
    check(!failed.rejects(live.received(larger), 180.0))
    val four = failed.copy(offline = PendingSweep(sight, 4, .05, 1.55))
    val pair = StationSession().received(list, now = 10.0)
    check(!four.rejects(pair, 129.9))
    check(four.rejects(pair.received(list.toList(), now = 129.0), 130.0))
    val third = pair.received(larger, now = 131.0)
    check(four.retry(third, "before") && !four.rejects(third, 300.0))
    check(!four.copy(tried = larger).rejects(third, 132.0))
    check(failed.reusable("before", 86400.0, previous, larger))
    val recent = Seen("before", sight, until = 120.0)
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
    check(first.until > 86400.0 && first.copy(tried = list).retry(live, "before").not())
    val after = checkNotNull(first.afterWorldChange())
    check(after.retry(live, "after") && after.needsPlacement("after"))
    check(!after.retry(StationSession(list, true), "after"))
    val fitting = after.copy(tried = list, placing = true)
    check(fitting.placingIn(live, "after"))
    check(!fitting.placingIn(live.received(larger), "after"))
    check(!fitting.placingIn(StationSession(list, true), "after"))
    check(!failed.placingIn(live, "after"))
    check(fitting.until > 86400.0)
    val placed = fitting.placed(live, 86400.0)
    check(!placed.placingIn(live, "after") && placed.until == 86460.0)
    check(placed.afterWorldChange() == null)
    val partial = fitting.copy(offline = PendingSweep(sight, 3, .05, 1.55))
    check(partial.placed(live, 86400.0).until.isInfinite())
    check(Seen("before", sight, until = 60.0).afterWorldChange() == null)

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
        val cold = Seen("", restart.sight, offline = restart)
        check(cold.needsPlacement("process") && cold.needsPlacement("new boot"))
        check(cold.retry(live, "new boot"))
        check(!cold.retry(StationSession(), "new boot"))
        check(
            runCatching { WaitingRoom(folder, "updated", ImageSize.PICO).load() }.exceptionOrNull() is IOException
        )
        // The reason stays over a restart, until the next measurement.
        check(disk.load() == null && WaitingRoom(folder, "updated", ImageSize.PICO).outdated)
        disk.save(snapshot)
        check(!disk.outdated)
        val file = File(folder, "pending.bin")
        file.writeBytes(file.readBytes().copyOf(100))
        check(runCatching { disk.load() }.exceptionOrNull() is IOException)
        check(disk.load() == null && !disk.outdated)
        disk.save(snapshot)
        disk.clear()
        check(disk.load() == null && folder.listFiles()!!.isEmpty())
        replacements(folder, snapshot)
    } finally {
        folder.deleteRecursively()
    }
}

/** The PC list and the fresh map can arrive in either order after Finish. */
private fun offlineSleep(first: Seen, live: StationSession) {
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
        source: Seen = first,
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
                sweep = sweep.afterSleep(world, now, wake, tracking)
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
        check(sweep.withoutMap().onMap(current, full, now, head, tracking) == null)
        check(sweep.afterWorldChange(world)!!.onMap(current, full, now, head, tracking) == null)
        val placed = sweep.copy(tried = list, placing = true).placed(live, now)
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
        check(replay(duration, early, first.copy(pending = closing)))
    }
    check(replay(5.0, twice = true))
    check(!replay(5.0, twice = true, comparison = null))
    check(!replay(5.0, twice = true, comparison = Pause.Comparison(false, .0, .0)))
    check(!replay(5.0, comparison = Pause.Comparison(true, .01, .0)))
    check(!replay(5.0, comparison = null))
    check(!replay(5.0, disconnect = true))
    check(!replay(5.0, source = first.copy(room = "")))
    check(!replay(5.0, source = first.copy(offline = PendingSweep(first.sight, 3, .0, 1.55))))
}

/** A late answer can only use a map comparison that covers its own sweep. */
private fun poseGap(first: Seen, live: StationSession) {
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
    for (old in listOf(first.copy(room = ""), waiting)) {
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

/** Simulate process death at each file boundary without an Android context. */
private fun replacements(folder: File, snapshot: PendingSweep) {
    val room = File(folder, "room.bin")
    val part = File(folder, "room.bin.new")
    val crops = File(folder, "pending.bin")
    val pending = File(folder, "pending.bin.new")
    fun restart() = WaitingRoom(folder, "one", ImageSize.PICO)
    val bodies = listOf(Move.NONE, Move(Move.NONE.r, vec(.0, .0, 3.0)))
    val known = Known(Rig.design(ImageSize.PICO), Shape("box", DoubleArray(0)), bodies, DoubleArray(2), .0)
    fun stored(name: String, value: Known = known) =
        Stored(value, .0, 1.55, List(2) { emptyList() }, name)
    val first = stored("previous").bytes()
    val second = stored("new").bytes()
    check(restart().saveRoom(stored("previous")))
    // Exiting or crashing during the new capture has not replaced the old file.
    check(restart().load() == null && room.readBytes().contentEquals(first))
    pending.writeBytes(byteArrayOf(1))
    part.writeBytes(byteArrayOf(2))
    check(restart().load() == null && room.readBytes().contentEquals(first))
    check(!part.exists() && !pending.exists())
    val bad = PendingSweep(snapshot.sight, 1, .0, .0)
    check(runCatching { restart().save(bad) }.exceptionOrNull() is IOException)
    check(restart().load() == null && room.readBytes().contentEquals(first))
    // Two files can coexist until the room is removed. The room still wins at that point.
    crops.outputStream().use { snapshot.write(it, "one") }
    check(restart().load() == null && room.readBytes().contentEquals(first) && !crops.exists())
    // While the PC is absent the sweep takes priority, including across a restart.
    restart().save(snapshot)
    check(!room.exists() && restart().load()?.floor == snapshot.floor)
    part.writeBytes(second)
    pending.writeBytes(first)
    check(restart().load()?.floor == snapshot.floor)
    check(runCatching { restart().save(bad) }.exceptionOrNull() is IOException)
    check(restart().load()?.floor == snapshot.floor)
    restart().save(PendingSweep(snapshot.sight, 2, .12, 1.55))
    check(restart().load()?.floor == .12)
    val limited =
        Known(known.rig, known.shape, bodies, known.fat, .0, handSpread = .055)
    check(!restart().saveRoom(stored("limited", limited)))
    check(restart().load() == null && !crops.exists() && room.readBytes().contentEquals(first))
    check(!restart().saveRoom(stored("limited", limited)))
    restart().save(snapshot)
    // A matched new room wins even if the process dies before the old crops are removed.
    room.writeBytes(second)
    check(restart().load() == null && room.readBytes().contentEquals(second) && !crops.exists())
    restart().save(snapshot)
    check(restart().saveRoom(stored("new")))
    check(restart().load() == null && !crops.exists())
    check(restart().readRoom { it.answer } == "new" && !restart().outdated)
    // A system update ends the use of the room. Each start tells the reason until there is a new one.
    check(restart().readRoom<String> { throw OtherSystem() } == null && !room.exists())
    repeat(2) { check(restart().load() == null && restart().readRoom { it.answer } == null && restart().outdated) }
    check(restart().saveRoom(stored("limited", limited)) && !restart().outdated)
    check(restart().readRoom { it.answer } == "limited")
    // Another reason is not blamed on the system.
    room.writeBytes(second.copyOf(40))
    check(runCatching { restart().readRoom { it.answer } }.getOrNull() == null && !restart().outdated)
    room.delete()
}
