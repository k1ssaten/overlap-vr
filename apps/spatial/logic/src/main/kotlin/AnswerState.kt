package io.github.haor.overlap

import io.github.haor.overlap.core.Kept
import io.github.haor.overlap.core.Sightings

/** Operations that must change more than one owner before a reader can see the result. */
class AnswerState {
    val fit = FitState()
    val archive = SweepArchive()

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

    fun loadPictures(loaded: Seen, result: Measurement): Boolean {
        if (archive.seen != null || archive.survey != null || fit.measurement.fit != null) return false
        archive.loadPictures(loaded)
        fit.loadedOffline(result.count, result.at)
        return true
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
    }

    fun worldChanged(at: Double?, sleep: Boolean, carry: Boolean, retry: Seen?, clock: () -> Double) {
        fit.worldChanged(at, sleep, carry, retry?.offline?.let { Measurement(it.count, clock()) })
        archive.cleared(retry)
    }

    fun restore(old: PreviousMeasurement) {
        fit.restore(old)
        archive.restore(old)
    }

    fun undoRemoval(result: Measurement, tracker: Kept<Found>?, pictures: Seen?, remembered: Survey?) {
        fit.undoRemoval(result, tracker)
        archive.undoRemoval(pictures, remembered)
    }
}
