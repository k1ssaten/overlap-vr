package io.github.haor.overlap

import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Pause
import io.github.haor.overlap.core.quatMatrix

fun matrix(q: DoubleArray) = quatMatrix(doubleArrayOf(q[1], q[2], q[3], q[0]))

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

enum class PoseFailure {
    RETRYING,
    REPEATED,
}

/** Poses and map samples arrive together on the reader thread. Start and stop on the main thread. */
interface PoseSource {
    fun interface Factory {
        /** Report the reason for a failure through note on the thread that observes it. */
        fun create(take: (HeadPose) -> Unit, note: (String) -> Unit): PoseSource
    }

    val failure: PoseFailure?

    fun start()

    fun stop()
}
