package io.github.haor.overlap

import io.github.haor.overlap.core.Kept
import io.github.haor.overlap.core.PendingSweep
import io.github.haor.overlap.core.Sightings

/** Operations that must change more than one owner before a reader can see the result. */
class AnswerState {
    val fit = FitState()
    val archive = SweepArchive()
    val capture = CaptureState()

    fun install(
        f: Found,
        tracker: Kept<Found>?,
        crops: Seen?,
        count: Int,
        measured: Boolean,
        fromRecovery: Boolean = false,
    ) {
        val samePictures = crops != null && archive.seen?.sight === crops.sight
        fit.install(f, tracker, count, measured, samePictures, fromRecovery)
        archive.installed(crops)
    }

    /** A stale solve can leave pictures for the next list, never a placement for this one. */
    fun accepts(f: Found, list: List<Station>, current: List<Station>, sight: Sightings): Boolean {
        if (list === current && f.fits(current)) return true
        if (fit.measurement.fit == null) archive.listChanged(f.room, sight, list)
        return false
    }

    fun loadPictures(record: PendingSweep, clock: () -> Double): Boolean {
        if (!capture.loading) return false
        val loaded = Seen("", record.sight, offline = record)
        val result = Measurement(record.count, clock())
        if (capture.replacing) {
            capture.loadedPictures(loaded, result)
            return false
        }
        if (archive.seen != null || archive.survey != null || fit.measurement.fit != null) return false
        archive.loadPictures(loaded)
        fit.loadedOffline(result.count, result.at)
        return true
    }

    fun loadRoom(saved: Survey): Boolean {
        if (!capture.loading) return false
        if (capture.replacing) capture.loadedRoom(saved) else archive.loadRoom(saved)
        return true
    }

    fun systemChanged() {
        if (capture.loading) archive.systemChanged()
    }

    fun savedOffline(record: PendingSweep, ok: Boolean) {
        val result = if (ok) SweepStorage.SAVED else SweepStorage.FAILED
        if (!archive.savedOffline(record, result)) capture.savedPrevious(record, result)
    }

    fun beginCapture(
        visit: SweepVisit,
        world: String,
        places: List<Station>,
        provisional: Boolean,
        numbers: List<DoubleArray>,
    ) {
        capture.begin(
            PreviousMeasurement(
                visit,
                world,
                fit.measurement,
                fit.tracker,
                archive.survey,
                archive.seen,
                archive.storage,
                fit.recovered,
                places,
                provisional,
                numbers,
            )
        )
        fit.clear()
        archive.startCapture()
    }

    fun finishSweep(world: String, room: String) {
        val last = archive.seen ?: return
        val offline = last.offline ?: return
        if (last.room != world || room != world || fit.measurement.fit != null) return
        if (!fit.finishSweep(last.sight.spotted)) archive.reviewed(last, offline.sight, offline)
    }

    fun clear(retry: Seen?, clock: () -> Double) {
        fit.clear(retry?.offline?.let { Measurement(it.count, clock()) } ?: Measurement())
        archive.cleared(retry)
        capture.discardInterrupted()
    }

    fun worldChanged(at: Double?, sleep: Boolean, carry: Boolean, retry: Seen?, clock: () -> Double) {
        fit.worldChanged(at, sleep, carry, retry?.offline?.let { Measurement(it.count, clock()) })
        archive.cleared(retry)
        capture.discardInterrupted()
    }

    /** Null also covers a write still in flight and a failed first measurement. */
    fun closeCapture(world: String, clock: () -> Double): PreviousMeasurement? {
        val closed = capture.close() ?: return null
        val old = closed.restore(world, clock())
        if (old == null) archive.noSavedRoom()
        return old
    }

    fun restore(old: PreviousMeasurement, clock: () -> Double) {
        clear(old.pictures, clock)
        fit.restore(old)
        archive.restore(old)
    }

    fun undoRemoval(
        result: Measurement,
        tracker: Kept<Found>?,
        pictures: Seen?,
        remembered: Survey?,
        current: () -> List<Station>,
    ): Boolean {
        if (result.fit != null && !result.fit.canUndo(pictures, current())) return false
        fit.undoRemoval(result, tracker)
        archive.undoRemoval(pictures, remembered)
        return true
    }
}
