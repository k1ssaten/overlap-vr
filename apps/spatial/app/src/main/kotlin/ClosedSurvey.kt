package io.github.haor.overlap

import android.util.Log
import io.github.haor.overlap.core.BackdropMemory
import io.github.haor.overlap.core.Leap
import io.github.haor.overlap.core.LensSurvey
import io.github.haor.overlap.core.Progress
import io.github.haor.overlap.core.SelfCal
import io.github.haor.overlap.core.Sightings
import kotlin.math.sqrt

/** A late answer can use places already accepted by the guide. Read them only if needed. */
internal fun Hub.bodiesOf(p: Progress) = bodiesOf(p, null) { places }

/** A new measurement can have finished already when the old worker comes back. */
internal class SurveyVisit(val world: String, val epoch: Long) {
    @Volatile
    var superseded = false
        private set

    fun current(latest: SurveyVisit?, room: String, awakeEpoch: Long) =
        !superseded && latest === this && world == room && epoch == awakeEpoch

    companion object {
        @Volatile private var latest: SurveyVisit? = null

        // The helper owns the capture slot. Cancel it at the request, before capture can start.
        fun requested() = synchronized(outgoing) { latest?.superseded = true }

        fun begin(world: String, epoch: Long) =
            synchronized(outgoing) { SurveyVisit(world, epoch).also { latest = it } }
    }

    // A display query can block the pose thread. Check the epoch again under outgoing.
    fun current() = current(latest, Hub.room, Hub.epoch) && !Hub.lost
}

/** All consumers must use the same bodies, optics and uncertainty. Preserve the time of capture. */
internal fun Progress.correction(previous: Found): Found {
    val k = checkNotNull(known)
    return Found(
        previous.room,
        answerOf(previous.list, this),
        othersOf(previous.list, this),
        margin,
        previous.list,
        sqrt(k.initialVariance ?: .0),
        previous.at,
        bodiesOf(this, previous.bodies),
        k.handSpread,
        previous.seasoned,
        previous.misplaced,
        surveyId = previous.surveyId,
    )
}

/** The cameras belong to the headset, not to a room. File I/O must not block pose ingestion. */
internal fun SelfCal.Estimate.keep() {
    val known = Hub.memory.calibration === this
    if (Hub.memory.saveCamera(this) && !known) Hub.note("cameras: updated the device prior")
}

/** What the pictures of this visit show around the stations, with that of [sight] before it. */
internal fun LensSurvey.surroundingsWith(sight: Sightings) =
    BackdropMemory().also {
        it.keep(sight.backdrops)
        it.keep(surroundings)
        sight.filterBackdrops(it)
    }

/** Only the serial helper may refine a completed measurement, using the retained crops. */
internal class ClosedSurvey(
    private val visit: SurveyVisit,
    private val views: LensSurvey,
    /** The pictures and the lens of the published answer. */
    override val sight: Sightings,
    private val keep: (SelfCal.Estimate) -> Unit = SelfCal.Estimate::keep,
    private val ready: () -> Boolean = { visit.current() && Hub.cameraReady() },
    /** The last estimate of the visit itself. It waits for the worker. */
    private val pending: () -> SelfCal.Estimate?,
) : SurveyReview {
    override fun current() = visit.current()

    /** The surroundings at the end of the visit. They need no fit and no networks. */
    override fun surroundings() = views.surroundingsWith(sight)

    override fun review(
        refine: ((Sightings) -> Progress?)?,
        source: Sightings,
        current: () -> Boolean,
    ): SurveyReview.Result? {
        fun active() = !visit.superseded && current() && ready()
        if (!active()) return null
        return try {
            val prefix = pending()
            if (!active()) return null
            val fit = views.finish(prefix, SELF_CALIBRATION, ::active)
            // The new placement takes seconds, and a sleep ends it. The lens is ready now.
            if (!visit.superseded) fit?.let(keep)
            var target = source
            var corrected: Progress? = null
            if (fit != null && fit !== target.calibration && active()) {
                val trial = target.recalibrated(fit)
                corrected = refine?.invoke(trial)
                if (refine == null || corrected != null) target = trial
            }
            if (!active()) return null
            views.remember(target, corrected?.known?.rig ?: target.rig, ::active)
            // A visit that went on after an answer has the views from before only here.
            if (target !== source) target.backdrops.keep(source.backdrops)
            if (!active()) return null
            SurveyReview.Result(target, corrected)
        } catch (e: Exception) {
            Log.e(TAG, "camera-free survey", e)
            null
        }
    }
}

internal fun SurveyReview.Result.survey(prior: Survey, changes: List<Leap.Jump>): Survey {
    val fit = corrected?.correction(prior.fit) ?: prior.fit
    val known = corrected?.known ?: prior.known
    val views = sight.backdrops.around(known.bodies, changes)
    val rivals = sight.backdrops.unlisted(known.bodies, sight.spotted, changes)
    return Survey(fit, known, prior.floor, prior.headY, views, prior.stationary, rivals)
}
