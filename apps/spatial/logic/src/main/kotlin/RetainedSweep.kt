package io.github.haor.overlap

import io.github.haor.overlap.core.BackdropMemory
import io.github.haor.overlap.core.TrackedFit
import io.github.haor.overlap.core.Pause
import io.github.haor.overlap.core.PendingSweep
import io.github.haor.overlap.core.Progress
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.Wake
import kotlin.math.min

interface SurveyReview {
    val sight: Sightings

    fun current(): Boolean

    fun surroundings(): BackdropMemory

    fun review(
        refine: ((Sightings) -> Progress?)? = null,
        source: Sightings = sight,
        current: () -> Boolean,
    ): Result?

    class Result(val sight: Sightings, val corrected: Progress?)
}

/**
 * What was seen in one world of the headset. With it the answer for a list of stations that comes
 * later needs no new look.
 */
class RetainedSweep(
    val room: String,
    val sight: Sightings,
    val until: Double = Double.POSITIVE_INFINITY,
    val tried: List<Station>? = null,
    val pending: SurveyReview? = null,
    val offline: PendingSweep? = null,
    val conflict: String? = null,
    val placing: Boolean = false,
    val rejection: Rejection? = null,
    private val gapAt: Double? = null,
    private val measuredBeforeSleep: Double? = null,
    private val mapRoom: String? = null,
) {
    val status = SweepStatus(room, offline?.count, tried, conflict, placing, rejection, gapAt != null, mapRoom)

    // A different instance cancels work in flight. Even a change of the pending lens job
    // or of the map evidence starts with no interrupted attempt or manual request.
    fun freshRetry(
        room: String = this.room,
        sight: Sightings = this.sight,
        until: Double = this.until,
        tried: List<Station>? = this.tried,
        pending: SurveyReview? = this.pending,
        offline: PendingSweep? = this.offline,
        conflict: String? = this.conflict,
        placing: Boolean = this.placing,
        rejection: Rejection? = this.rejection,
        gapAt: Double? = this.gapAt,
        measuredBeforeSleep: Double? = this.measuredBeforeSleep,
        mapRoom: String? = this.mapRoom,
    ) = RetainedSweep(
        room, sight, until, tried, pending, offline, conflict, placing, rejection,
        gapAt, measuredBeforeSleep, mapRoom,
    )

    // The pictures can cross a world change. The answer calculated in the old world cannot.
    fun afterWorldChange(
        previous: String? = null,
        gap: Double? = null,
        measuredAt: Double? = null,
    ) =
        if (offline == null || until.isFinite()) null
        else
            freshRetry(
                sight = offline.sight,
                pending = null,
                tried = null,
                placing = false,
                gapAt = gap?.takeIf { room == previous && offline.complete },
                // The sleep clock can advance repeatedly before the next display interval.
                measuredBeforeSleep =
                    if (measuredAt == null || !offline.complete) null
                    else measuredBeforeSleep ?: measuredAt.takeIf { room == previous },
                mapRoom = null,
            )

    // A fresh map comparison must cover this gap and every transition since the sweep.
    fun acrossGap(world: String, now: Double, tracking: Pause): RetainedSweep? {
        val start = gapAt ?: return null
        if (room == world || tracking.afterSleep(now, now - start) != Pause.Room.FOUND) return null
        return freshRetry(room = world, tried = null, placing = false)
    }

    fun reliesOnMap(world: String) = status.reliesOnMap(world)

    // The list can come minutes after the only fresh comparison. Keep the pictures in their
    // original frame so that ordinary placement is available at every step.
    fun afterSleep(world: String, now: Double, wake: Wake, tracking: Pause): RetainedSweep {
        if (measuredBeforeSleep == null || mapRoom != null) return this
        return when (tracking.afterSleep(now, wake.awake(now))) {
            Pause.Room.UNKNOWN -> this
            Pause.Room.FOUND -> freshRetry(mapRoom = world)
            else -> withoutMap()
        }
    }

    fun withoutMap() =
        if (measuredBeforeSleep == null) this else freshRetry(measuredBeforeSleep = null, mapRoom = null)

    fun onMap(
        fit: Found,
        full: Survey,
        now: Double,
        position: DoubleArray?,
        tracking: Pause,
    ): TrackedFit<Found>? {
        val at = measuredBeforeSleep ?: return null
        if (mapRoom != fit.room || position == null || fit.uncertain) return null
        return TrackedFit(fit, full.known, at, position, tracking = tracking).takeIf {
            it.resume(full.known, now, position)
        }
    }

    fun needsPlacement(world: String) = status.needsPlacement(world)

    // Sleep can cancel the final lens fit before it rebuilds the surroundings in sight.
    val surroundings
        get() = offline?.surroundings ?: sight.backdrops

    fun rejects(session: StationSession, now: Double) = status.rejects(session, now)

    fun placingIn(session: StationSession, world: String) = status.placingIn(session, world)

    // Give the user time to put the headset on. The correction clock starts at recognition.
    fun placed(session: StationSession, now: Double): RetainedSweep {
        val partial = session.guide.size < checkNotNull(offline).count
        return freshRetry(
            placing = false,
            measuredBeforeSleep = null,
            mapRoom = null,
            until = if (partial) until else session.deadline(now, until, sight.groups),
        )
    }

    fun reusable(world: String, now: Double, previous: Found, next: List<Station>) =
        (room == world || needsPlacement(world)) &&
            now < until &&
            (!until.isFinite() || previous.canRefit(next))

    fun retry(
        session: StationSession,
        world: String,
        fit: Found? = null,
        confirmed: Boolean = false,
    ): Boolean {
        if (!session.needsSolve(tried)) return false
        val foreign = room != world
        if (foreign && (!needsPlacement(world) || session.provisional)) return false
        // Old-frame crops cannot refine the current placement. Keep even a pending map check
        // through small corrections. In the capture frame, wait for the PC's confirmation.
        // Compare with the installed list so successive small corrections still accumulate.
        if (
            fit != null && fit.room == world && tried === fit.list &&
                (foreign || confirmed && until.isFinite()) &&
                !session.provisional && !requested && rejection == null && conflict == null &&
                sameSurvey(fit.list, session.live, distance = CORRECTION_LIMIT)
        )
            return false
        return true
    }

    private var interruptedList: List<Station>? = null
    private var interruptedAt = Double.NEGATIVE_INFINITY
    private var delay = .0
    private var requested = false

    fun due(list: List<Station>, now: Double) =
        list !== interruptedList || now - interruptedAt >= if (requested) 1.0 else delay

    fun request() {
        requested = true
    }

    fun afterSolve(
        list: List<Station>,
        now: Double,
        completed: Boolean,
        rejection: Rejection?,
        conflict: String?,
    ): RetainedSweep {
        if (completed)
            return freshRetry(
                tried = list,
                conflict = conflict,
                placing = false,
                rejection = if (conflict != null) Rejection.LIST else rejection,
            )
        delay = if (list !== interruptedList) 5.0 else min(delay * 2, 60.0)
        interruptedList = list
        interruptedAt = now
        requested = false
        return this
    }
}

// Undo republishes the solve. Its inputs include gravity and even a disputed station
// that was left out of the answer sent to the PC.
fun Found.canUndo(pictures: RetainedSweep?, current: List<Station>): Boolean {
    if (misplaced == null) return sameSurvey(list, current)
    val original = pictures?.tried ?: return false
    return sameSurvey(original, current) && sameSurvey(list, current.filterNot { it.id == misplaced })
}
