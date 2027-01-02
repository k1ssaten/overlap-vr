package io.github.haor.overlap

import io.github.haor.overlap.core.PendingSweep
import io.github.haor.overlap.core.Sightings

private class Visit : SweepVisit {
    override var complete = false
}

internal fun captureStateChecks() {
    val state = AnswerState()
    val room = measuredRoom()
    val sight = Sightings(room.known.rig)
    val capture = state.capture
    fun begin(visit: Visit) = state.beginCapture(visit, "home", mounts, false, emptyList())
    fun finish() = state.closeCapture("home") { 10.0 }
    val first = Visit()
    begin(first)
    // The disk read belongs to the suspended measurement, not the empty guide.
    check(state.loadRoom(room) && state.view().room == null)
    val back = checkNotNull(finish())
    check(back.remembered === room)
    state.restore(back) { 10.0 }
    check(state.view().room === room.summary)

    begin(first)
    var pairs = 0
    val initial = checkNotNull(capture.queueWrite { pairs++ })
    val extra = checkNotNull(capture.queueWrite { pairs++ })
    check(initial === extra && pairs == 1 && first.complete)
    check(finish() == null && capture.finishing)
    check(capture.written(initial, false) && finish() == null && capture.finishing)
    check(capture.written(extra, false))
    val failed = checkNotNull(finish())
    state.restore(failed) { 11.0 }
    check(state.view().storage == SweepStorage.PREVIOUS && state.archive.survey === room)

    // A second write can outlive a successful first one and the following Start.
    begin(Visit())
    val saved = checkNotNull(capture.queueWrite { pairs++ })
    val pending = checkNotNull(capture.queueWrite { pairs++ })
    val record = PendingSweep(sight, 2, .0, 1.5)
    state.archive.keepSweep("home", sight, null, record)
    state.archive.savingOffline()
    state.fit.keepPlaces(mounts, 12.0)
    check(!capture.written(saved, true) && finish() == null && !capture.finishing)
    check(!state.loadRoom(room))
    begin(Visit())
    state.savedOffline(record, true)
    check(!capture.written(pending, false) && capture.replacing)
    val cancelled = checkNotNull(finish())
    state.restore(cancelled) { 13.0 }
    check(state.view().saved == true && state.archive.seen?.offline === record)
    check(state.fit.measurement.places === mounts)

    val newVisit = Visit()
    begin(newVisit)
    val key = checkNotNull(capture.queueWrite { pairs++ })
    val result = Measurement(mounts, 15.0, room.fit)
    val pictures = RetainedSweep("home", sight, tried = mounts)
    capture.withdraw(newVisit, "home")
    check(!capture.written(key, true) && capture.replacing)
    check(state.undoRemoval(result, null, pictures, room) { mounts })
    check(state.view().usableFit === room.fit)
    val changed = listOf(mounts[0], Station("s1", 1, mounts[1].at))
    var withdrawals = 0
    check(state.reconcile("home", changed, true, { 15.0 }) { withdrawals++ })
    check(withdrawals == 1 && state.view().usableFit == null && state.view().measurement.count == 2)
    check(state.archive.seen === pictures && pictures.retry(StationSession(changed), "home"))
    check(!state.undoRemoval(result, null, pictures, room) { mounts.reversed() })
    check(state.view().usableFit == null)

    capture.leave("home", sight, true) { 20.0 }
    capture.leave("home", Sightings(room.known.rig), false) { 21.0 }
    capture.recovered()
    check(capture.left?.resume("home", 199.9) === sight)
    check(capture.left?.resume("other", 21.0) == null)
    capture.expire { 200.0 }
    check(state.view().resume == null)

    val late = AnswerState()
    late.beginCapture(Visit(), "home", emptyList(), false, emptyList())
    check(!late.loadPictures(record) { 5.0 } && late.archive.seen == null)
    val old = checkNotNull(late.closeCapture("other") { 6.0 })
    check(old.pictures?.offline === record && old.result.count == 2 && old.result.fit == null)
}
