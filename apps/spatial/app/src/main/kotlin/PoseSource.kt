package io.github.haor.overlap

import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Pause

/** A head pose: s on the boot clock, m, rotation w x y z. */
class HeadPose(
    val t: Double,
    val p: DoubleArray,
    val q: DoubleArray,
    val local: Move? = null,
    val map: Pause.Comparison? = null,
    val firstInStream: Boolean = false,
    val frame: MapSample? = null,
)

/** The optional stationary frame travels with the pose at which the system was asked for it. */
class MapSample(val start: Double, val end: Double, val stationary: Move)

internal enum class PoseFailure {
    RETRYING,
    REPEATED,
}

/** Poses and map samples arrive together on the reader thread. Start and stop on the main thread. */
internal interface PoseSource {
    fun interface Factory {
        /** Report the reason for a failure through note on the thread that observes it. */
        fun create(take: (HeadPose) -> Unit, note: (String) -> Unit): PoseSource
    }

    val failure: PoseFailure?

    fun start()

    fun stop()
}
