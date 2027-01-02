package io.github.haor.overlap

import io.github.haor.overlap.core.PendingSweep
import io.github.haor.overlap.core.Sightings

internal fun sweepArchiveChecks() {
    val room = measuredRoom()
    val state = AnswerState()
    val archive = state.archive
    val sight = Sightings(room.known.rig)
    val live = StationSession(mounts)
    // The PC leaves before the solver finishes. An equal list on reconnect has a new identity.
    check(!state.accepts(room.fit, mounts, live.ended().live, sight))
    val held = checkNotNull(archive.seen)
    check(state.view().usableFit == null && held.sight === sight && !held.retry(live, "home"))
    val next = live.ended().received(mounts.toList())
    check(held.retry(next, "home") && !state.accepts(room.fit, mounts, next.live, sight))
    check(archive.seen === held)
    archive.solved(held, next.live, 5.0, false, null, null)
    check(archive.seen === held && !held.due(next.live, 9.9))
    held.request()
    check(held.due(next.live, 6.0))
    val before = state.view()
    archive.solved(held, next.live, 6.0, true, null, null)
    check(state.view() != before && state.view().pictures?.tried === next.live)
    val record = PendingSweep(sight, 2, .0, 1.5)
    val other = PendingSweep(sight, 2, .0, 1.5)
    archive.systemChanged()
    archive.keepSweep("home", sight, null, record)
    archive.savingOffline()
    check(!archive.outdated && state.view().saved == null)
    check(!archive.savedOffline(other, SweepStorage.FAILED))
    check(archive.savedOffline(record, SweepStorage.SAVED) && state.view().saved == true)
    check(!archive.savedOffline(record, SweepStorage.FAILED))
    archive.keepRoom(room)
    check(state.view().room?.matches(mounts) == true)
    val recent = RetainedSweep("home", sight, until = 120.0)
    state.install(room.fit, null, recent, 2, measured = true)
    archive.expire { 119.9 }
    check(archive.seen === recent)
    archive.expire { 120.0 }
    check(archive.seen == null && state.view().usableFit === room.fit)
}
