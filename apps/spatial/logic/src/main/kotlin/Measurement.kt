package io.github.haor.overlap

import io.github.haor.overlap.core.TrackedFit
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.Spotted

// The guide may have a count and a time before the PC supplies the list for a fit.
data class Measurement(
    val count: Int = 0,
    val at: Double = 0.0,
    val fit: Found? = null,
    val places: List<Station> = emptyList(),
) {
    constructor(places: List<Station>, at: Double, fit: Found? = null) :
        this(places.size, at, fit, places)

    fun windowPlaces(live: List<Station>) = if (count > 0) places else live

    /** Extra views can widen a sweep. Use them only if every measured station is still complete. */
    fun updated(spotted: List<Spotted>): Measurement? {
        val left = spotted.filter { it.enoughAlone }.mapNotNull { it.body }.toMutableList()
        val latest =
            places.map { station ->
                val i = left.indexOfFirst { near(station.at, it) }
                if (i < 0) return null
                Station("", 0, left.removeAt(i), number = station.number)
            }
        return copy(places = latest)
    }
}

enum class SweepStorage {
    NONE,
    SAVING,
    SAVED,
    FAILED,
    PREVIOUS,
}

interface SweepVisit {
    var complete: Boolean
}

/** Keep the old room out of the guide until the replacement is saved or the capture ends. */
data class PreviousMeasurement(
    val visit: SweepVisit,
    val world: String,
    val result: Measurement,
    val tracker: TrackedFit<Found>?,
    val remembered: Survey?,
    val pictures: RetainedSweep?,
    val storage: SweepStorage,
    val recovered: Boolean,
    val places: List<Station> = emptyList(),
    val provisional: Boolean = false,
    val numbers: List<DoubleArray> = emptyList(),
    val writes: Int = 0,
    val closed: Boolean = false,
    val capture: Any = Any(),
) {
    fun restore(current: String, now: Double): PreviousMeasurement? {
        // A failed first visit still has useful pictures in memory.
        if (
            visit.complete &&
                (!closed ||
                    writes > 0 ||
                    result.fit == null && remembered == null && pictures == null)
        )
            return null
        if (world == current) return this
        val waiting = pictures?.afterWorldChange()
        return copy(
            result = waiting?.offline?.let { Measurement(it.count, now) } ?: Measurement(),
            tracker = null,
            pictures = waiting,
            storage = if (waiting == null) SweepStorage.NONE else storage,
            recovered = false,
            places = emptyList(),
            numbers = emptyList(),
        )
    }
}

/** How long a measurement that the user has left can go on, s. */
private const val LEFT = 180.0

/** A new offer replaces the previous one even if both have the same deadline. */
class ResumeOffer internal constructor(val until: Double, val fromGuide: Boolean)

/** Pictures can cross a short interruption, but never a change of tracking world. */
class Unfinished(
    private val world: String,
    private val sight: Sightings,
    at: Double,
    val fromGuide: Boolean = true,
) {
    val until = at + LEFT
    val offer = ResumeOffer(until, fromGuide)

    fun resume(room: String, now: Double) = sight.takeIf { room == world && now < until }
}
