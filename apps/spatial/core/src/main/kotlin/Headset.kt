package io.github.haor.overlap.core

/*
 * What the rules of this module have to know of a kind of headset. Each value answers one question and can
 * change without the others. The rules ask for these values and never for the kind of headset, so a port
 * brings its own values and its own camera service, and leaves the rules alone.
 */

/**
 * How long the cameras stay closed after the display went on, s. [display]: since then. [poses]: of head
 * poses without a gap or a jump; they tell that the tracking is back.
 */
class CameraRest(val display: Double, val poses: Double)

/** Position and angle allowances for a corroborated tracking map, in metres and radians. */
class MapError(val shift: Double, val turn: Double) {
    internal fun at(distance: Double) = shift + distance * turn
}

/** One unit of a headset that can run the networks. */
class Processor<T>(
    val id: T,
    /** How long it takes until all networks are ready, s. */
    val build: Double,
    /** So long the first run may take, s. */
    val patience: Double,
    /** Between two pictures of a measurement, s. A unit that also draws the room needs more. */
    val interval: Double,
    /** What the names of its network files have at the end, when they were made for this unit alone. */
    val files: String = "",
) {
    override fun toString() = "$id$files"
}
