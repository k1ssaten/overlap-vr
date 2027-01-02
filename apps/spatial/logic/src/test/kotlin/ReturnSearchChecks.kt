package io.github.haor.overlap

import io.github.haor.overlap.core.AskedLook
import io.github.haor.overlap.core.TrackedFit
import io.github.haor.overlap.core.Move

internal fun returnSearchChecks() {
    val state = AnswerState()
    val search = state.search
    val room = measuredRoom()
    state.archive.keepRoom(room)
    val task = search.begin(room, false, null)
    task.missed(1.0, 8, true, true)
    search.refreshStation({ true }) { 1.1 }
    check(state.view().recallStation == "seen")
    search.beginWatch(task)
    check(search.watching && task.held)

    // A wall fix retains the trigger. A stronger station fix one second later consumes it.
    val wall = room.fit.moved("awake", Move.NONE)
    search.observed(task, task.search, paired = true)
    search.foundByRoom(task, task.search)
    val eye = doubleArrayOf(.0, 1.5, .0)
    state.install(wall, TrackedFit(wall, room.known, 2.0, eye), null, 2, true, fromRecovery = true)
    search.endWatch(task, false)
    check(search.revisit === task && state.view().recallStation.isEmpty())
    check(state.view().usableFit === wall && state.fit.recovered && !search.watching)
    val station = room.fit.moved("awake", Move(Move.NONE.r, doubleArrayOf(.01, .0, .0)))
    search.observed(task, task.search, paired = true)
    state.install(station, TrackedFit(station, room.known, 3.0, eye), null, 2, true, fromRecovery = true)
    check(search.revisit == null && state.view().usableFit === station)
    check(station.surveyId === wall.surveyId && state.archive.survey === room)

    search.rest(10.0)
    check(search.nextLook == 30.0 && search.attempt == 2)
    search.rest(30.0)
    check(search.nextLook == 70.0)
    state.requestLook { 31.0 }
    check(search.nextLook == .0 && search.due(31.0) && state.view().usableFit === station)
    search.tried(31.0)
    check(!search.due(31.9) && search.due(32.0))
    search.saw(1, done = false)
    check(search.expired(61.0) && search.requestStatus().end == AskedLook.End.DONE)
    try {
        search.shortLook {
            check(search.glancing)
            throw InterruptedException()
        }
    } catch (_: InterruptedException) {
        check(!search.glancing)
    }

    val log = search.reportReturn(64.0, 62.0) { 1L }
    log.begins()
    check(search.followReturn(65.0, { 2L }, false, true) == null)
    log.ends(2, .5)
    check(search.followReturn(66.0, { 2L }, false, true) === log)
    check(search.followReturn(67.0, { 2L }, false, true) == null)
    check("opened=2" in log.line(66.0, null))
}
