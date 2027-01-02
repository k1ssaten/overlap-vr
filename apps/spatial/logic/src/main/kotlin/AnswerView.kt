package io.github.haor.overlap

import io.github.haor.overlap.core.Shape

/** No camera jobs, images or mutable trackers escape into the window. */
data class AnswerView(
    val measurement: Measurement,
    val approximate: Boolean,
    val byMap: Boolean,
    val rechecking: Boolean,
    val holdsExact: Boolean,
    val lost: Boolean,
    val room: RoomSummary?,
    val pictures: SweepStatus?,
    val storage: SweepStorage,
    val outdated: Boolean,
    val resume: ResumeOffer?,
    val recallStation: String,
) {
    val saved
        get() =
            when (storage) {
                SweepStorage.SAVED -> true
                SweepStorage.FAILED,
                SweepStorage.PREVIOUS -> false
                SweepStorage.SAVING -> null
                SweepStorage.NONE -> true.takeIf { measurement.fit != null }
            }

    val usableFit
        get() = measurement.fit?.takeUnless { lost }

    /** Only the map vouches for the place, or for the pictures that wait for one. */
    fun reliesOnMap(world: String) = byMap || pictures?.reliesOnMap(world) == true
}

fun AnswerState.view(): AnswerView {
    val k = fit.tracker
    return AnswerView(
        fit.measurement,
        k?.provisional == true,
        k?.byMap == true,
        k?.checking == true,
        k != null && !k.provisional && !k.keep.lost && k.keep.exact,
        k?.keep?.lost == true,
        archive.survey?.summary,
        archive.seen?.status,
        archive.storage,
        archive.outdated,
        capture.left?.offer,
        search.recallStation,
    )
}

class RoomSummary internal constructor(val fit: Found, val floor: Double, private val shape: Shape) {
    /** SteamVR can correct the excluded place while the other mounts still agree. */
    fun matches(list: List<Station>): Boolean {
        val excluded = fit.misplaced ?: return fit.fits(list, shape)
        val others = list.filterNot { it.id == excluded }
        return others.size >= 2 && fit.fits(others, shape)
    }
}

/** Identity matters even when a new PC list contains all the same Station objects. */
data class SweepStatus internal constructor(
    val room: String,
    val count: Int?,
    val tried: List<Station>?,
    val conflict: String?,
    val placing: Boolean,
    val rejection: Rejection?,
    private val gap: Boolean,
    private val mapRoom: String?,
) {
    override fun equals(other: Any?) =
        other is SweepStatus && room == other.room && count == other.count &&
            tried === other.tried && conflict == other.conflict && placing == other.placing &&
            rejection == other.rejection && gap == other.gap && mapRoom == other.mapRoom

    fun needsPlacement(world: String) = room != world && count != null

    fun reliesOnMap(world: String) = mapRoom == world || gap && room == world

    fun rejects(session: StationSession, now: Double) =
        rejection != null &&
            tried != null &&
            tried === session.measurement &&
            session.settledFor(count ?: 2, now)

    fun placingIn(session: StationSession, world: String) =
        placing && needsPlacement(world) && tried != null && tried === session.measurement
}
