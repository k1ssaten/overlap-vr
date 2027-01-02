package io.github.haor.overlap

import io.github.haor.overlap.core.Pause
import io.github.haor.overlap.core.PendingSweep
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.Wake

/** The last full survey, the evidence for a refit, and the status of the corresponding file. */
class SweepArchive {
    @Volatile
    var survey: Survey? = null
        private set
    @Volatile
    var seen: RetainedSweep? = null
        private set
    @Volatile
    var unanswered: SurveyReview? = null
        private set
    var storage = SweepStorage.NONE
        private set
    var outdated = false
        private set

    fun keepRoom(next: Survey?) {
        survey = next
        storage = SweepStorage.NONE
        outdated = false
    }

    fun savingOffline() {
        storage = SweepStorage.SAVING
        outdated = false
    }

    fun savedOffline(record: PendingSweep, result: SweepStorage): Boolean {
        if (seen?.offline !== record || storage != SweepStorage.SAVING) return false
        storage = result
        return true
    }

    fun loadRoom(saved: Survey) {
        if (survey == null) survey = saved
    }

    fun systemChanged() {
        outdated = true
    }

    internal fun loadPictures(pictures: RetainedSweep) {
        seen = pictures
        storage = SweepStorage.SAVED
    }

    fun startCapture() {
        seen = null
        unanswered = null
        survey = null
        storage = SweepStorage.NONE
    }

    fun restore(old: PreviousMeasurement) {
        survey = old.remembered
        storage = if (old.visit.complete) SweepStorage.PREVIOUS else old.storage
    }

    fun noSavedRoom() {
        storage = SweepStorage.FAILED
    }

    fun undoRemoval(pictures: RetainedSweep?, remembered: Survey?) {
        seen = pictures
        survey = remembered
    }

    fun keepSweep(
        world: String,
        sight: Sightings,
        rejected: List<Station>?,
        record: PendingSweep?,
    ) {
        seen = RetainedSweep(
            world,
            sight,
            tried = rejected,
            offline = record,
            rejection = rejected?.let { Rejection.LIST },
        )
    }

    fun queueReview(job: SurveyReview) {
        val s = seen
        if (!job.current()) return
        if (s != null && s.sight === job.sight) seen = s.freshRetry(pending = job)
        else unanswered = job
    }

    /** The helper has the camera turn now. Before that, a later visit can have replaced the job. */
    fun reviewUnanswered(job: SurveyReview) {
        if (unanswered !== job) return
        unanswered = null
        job.review { true }
    }

    fun beginReview(source: RetainedSweep): RetainedSweep? {
        if (seen !== source) return null
        return source.freshRetry(pending = null).also { seen = it }
    }

    fun reviewed(held: RetainedSweep, sight: Sightings, record: PendingSweep?) {
        seen = held.freshRetry(sight = sight, offline = record)
    }

    fun expire(clock: () -> Double) {
        if (seen?.let { it.pending == null && clock() >= it.until } == true) seen = null
    }

    fun solved(
        retry: RetainedSweep,
        list: List<Station>,
        now: Double,
        completed: Boolean,
        rejection: Rejection?,
        conflict: String?,
    ) {
        seen = retry.afterSolve(list, now, completed, rejection, conflict)
    }

    internal fun installed(crops: RetainedSweep?) {
        seen = crops ?: seen?.takeIf { it.offline != null }
    }

    internal fun listChanged(world: String, sight: Sightings, list: List<Station>) {
        if (seen == null) seen = RetainedSweep(world, sight, tried = list)
    }

    fun preparePlacement(full: Survey, held: RetainedSweep, list: List<Station>): RetainedSweep {
        survey = full
        return held.freshRetry(tried = list, placing = true, conflict = null, rejection = null)
    }

    fun place(
        pending: RetainedSweep,
        session: StationSession,
        now: Double,
        beforeInstall: (RetainedSweep) -> Unit = {},
    ): RetainedSweep {
        val placed = pending.placed(session, now)
        beforeInstall(placed)
        seen = placed
        return placed
    }

    fun dropMapEvidence() {
        seen = seen?.withoutMap()
    }

    fun afterSleep(room: String, clock: () -> Double, wake: Wake, tracking: Pause) {
        seen = seen?.afterSleep(room, clock(), wake, tracking)
    }

    fun crossedGap(room: String, clock: () -> Double, tracking: Pause): Boolean {
        seen = seen?.acrossGap(room, clock(), tracking) ?: return false
        return true
    }

    fun lostPlacement() {
        seen = null
    }

    /** Only a saved sweep supplies a count while another placement is pending. */
    internal fun withdrawn(retry: RetainedSweep?, clock: () -> Double): Measurement? {
        val waiting = retry?.offline?.let { Measurement(it.count, clock()) }
        seen = retry
        return waiting
    }
}
