package io.github.haor.overlap

import io.github.haor.overlap.core.TrackedFit
import io.github.haor.overlap.core.Leap
import io.github.haor.overlap.core.Pause
import io.github.haor.overlap.core.Spotted

/** One placement and the evidence that can carry it into the next tracking frame. */
class FitState {
    var measurement = Measurement()
        private set
    var tracker: TrackedFit<Found>? = null
        private set
    var recovered = false
        private set

    private var before: TrackedFit<Found>? = null
    private var beforeAt = .0
    private val jumps = ArrayDeque<Leap.Jump>()
    val changes: List<Leap.Jump>
        get() = jumps

    class Sleeping(val saved: Measurement, val tracker: TrackedFit<Found>)
    private var sleeping: Sleeping? = null

    val checkingSleep
        get() = sleeping != null

    fun install(
        fit: Found,
        tracking: TrackedFit<Found>?,
        count: Int,
        measured: Boolean,
        samePictures: Boolean,
        fromRecovery: Boolean = false,
    ) {
        val at =
            if (measured && (!samePictures || measurement.at == .0)) fit.at else measurement.at
        measurement = Measurement(count, at, fit, fit.shown.filter { it.seen > 0 })
        tracker = tracking
        if (measured) recovered = fromRecovery
        if (fromRecovery) before = null
    }

    fun keepPlaces(places: List<Station>, now: Double) {
        measurement = Measurement(places, now, measurement.fit)
    }

    fun finishSweep(spotted: List<Spotted>): Boolean {
        measurement = measurement.updated(spotted) ?: return false
        return true
    }

    fun loadedOffline(count: Int, now: Double) {
        measurement = Measurement(count, now)
    }

    fun clear(waiting: Measurement = Measurement()) {
        sleeping = null
        measurement = waiting
        tracker = null
        recovered = false
        before = null
    }

    /** Repeated ticks of the sleep clock must not discard the first sleeping fit. */
    fun worldChanged(at: Double?, sleep: Boolean, carry: Boolean, waiting: Measurement?) {
        val saved = if (sleep) tracker?.let { Sleeping(measurement, it) } ?: sleeping else null
        val previous = tracker.takeIf { carry }
        if (at != null) beforeAt = at
        clear(waiting ?: Measurement())
        before = previous
        if (waiting == null) sleeping = saved
    }

    fun compared(room: Pause.Room): Sleeping? {
        if (room == Pause.Room.UNKNOWN) return null
        val saved = sleeping
        sleeping = null
        return saved.takeIf { room == Pause.Room.FOUND && measurement.fit == null }
    }

    fun restoreAfterSleep(saved: Measurement, tracking: TrackedFit<Found>) {
        measurement = saved
        tracker = tracking
        recovered = true
    }

    fun coversBreak(jump: Leap.Jump?) = jump != null && jump.from < beforeAt

    fun takeBefore(jump: Leap.Jump?): TrackedFit<Found>? {
        if (jump == null) return null
        val old = before
        before = null
        return old.takeIf { coversBreak(jump) }
    }

    fun recordJump(jump: Leap.Jump) {
        jumps.addLast(jump)
        if (jumps.size > 16) {
            jumps.removeFirst()
            jumps[0] = Leap.Jump(null, jumps[0].from)
        }
    }

    fun undoRemoval(result: Measurement, tracking: TrackedFit<Found>?) {
        measurement = result
        tracker = tracking
    }

    fun restore(old: PreviousMeasurement) {
        measurement = old.result
        tracker = old.tracker
        recovered = old.recovered
    }

    /** Retain the count and the original places while the new list is solved. */
    fun awaitRefit(original: Measurement, at: Double = original.at) {
        measurement = original.copy(at = at, fit = null)
    }
}
