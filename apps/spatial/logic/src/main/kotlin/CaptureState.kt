package io.github.haor.overlap

import io.github.haor.overlap.core.PendingSweep
import io.github.haor.overlap.core.Sightings

/** A replacement owns the previous room until one write succeeds or all its writes fail. */
class CaptureState {
    private var previous: PreviousMeasurement? = null
    var left: Unfinished? = null
        private set
    var loading = true
        private set

    val replacing
        get() = previous != null
    val finishing
        get() = previous?.closed == true

    internal fun begin(saved: PreviousMeasurement) {
        previous = saved
        left = null
    }

    /** A queued write for the withdrawn result must not commit the next measurement. */
    fun withdraw(visit: SweepVisit, world: String) {
        previous =
            PreviousMeasurement(
                visit,
                world,
                Measurement(),
                null,
                null,
                null,
                SweepStorage.NONE,
                false,
            )
    }

    /** The first pair finishes the visit. Later views can queue additional writes. */
    fun queueWrite(completed: () -> Unit): Any? {
        val old = previous ?: return null
        if (!old.visit.complete) {
            old.visit.complete = true
            completed()
        }
        previous = old.copy(writes = old.writes + 1)
        return old.capture
    }

    /** True if the caller must finish a closed capture after a failed write. */
    fun written(capture: Any, ok: Boolean): Boolean {
        val active = previous ?: return false
        if (active.capture !== capture) return false
        if (ok) {
            previous = null
            loading = false
            return false
        }
        previous = active.copy(writes = active.writes - 1)
        return active.closed
    }

    /** The visit can end before the disk worker returns. Keep its camera slot reserved. */
    internal fun close(): PreviousMeasurement? {
        val closed = previous?.copy(closed = true) ?: return null
        if (closed.writes > 0) {
            previous = closed
            return null
        }
        previous = null
        return closed
    }

    internal fun savedPrevious(record: PendingSweep, result: SweepStorage) {
        val old = previous ?: return
        if (old.pictures?.offline === record && old.storage == SweepStorage.SAVING)
            previous = old.copy(storage = result)
    }

    /** Start can overtake either of the reads at launch. Fill only an empty slot. */
    internal fun loadedPictures(loaded: Seen, result: Measurement) {
        val old = checkNotNull(previous)
        if (old.pictures == null && old.remembered == null && old.result.fit == null)
            previous = old.copy(pictures = loaded, result = result, storage = SweepStorage.SAVED)
    }

    internal fun loadedRoom(saved: Survey) {
        val old = checkNotNull(previous)
        if (old.remembered == null) previous = old.copy(remembered = saved)
    }

    fun leave(world: String, sight: Sightings, fromGuide: Boolean, clock: () -> Double) {
        if (fromGuide || left?.fromGuide != true)
            left = Unfinished(world, sight, clock(), fromGuide)
    }

    fun expire(clock: () -> Double) {
        if (left?.let { clock() >= it.until } == true) left = null
    }

    fun discardInterrupted() {
        left = null
    }

    fun recovered() {
        if (left?.fromGuide != true) left = null
    }

    /** Resume belongs to this attempt even when the previous answer needs reconciliation. */
    fun preservingInterruption(restore: () -> Unit) {
        val interrupted = left
        restore()
        left = interrupted
    }
}
