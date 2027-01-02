package io.github.haor.overlap

import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.angle
import io.github.haor.overlap.core.mv
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.quatMatrix
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.vec

/** No assumption about the unit or origin of the device timestamp. */
class EyeClock {
    private var previous = 0L
    private var changed = Double.NEGATIVE_INFINITY
    private var flowing = false
    var samples = 0
        private set

    fun reset() {
        previous = 0L
        changed = Double.NEGATIVE_INFINITY
        flowing = false
    }

    fun fresh(now: Double, stamp: Long): Boolean {
        if (stamp <= 0 || stamp < previous) {
            reset()
            return false
        }
        if (stamp > previous) {
            flowing = previous != 0L && now - changed in 0.0..0.18
            changed = now
            previous = stamp
            samples++
        }
        return flowing && now - changed in 0.0..0.18
    }
}

/** Both providers report global poses. A local eye origin or an inverted ray is unusable. */
fun eyeRay(head: Move, position: DoubleArray, q: DoubleArray): DoubleArray? {
    if (norm(sub(position, head.p)) !in 0.0..0.18 || norm(q) !in .99..1.01) return null
    val front = vec(.0, .0, -1.0)
    val ray = mv(quatMatrix(q), front)
    return ray.takeIf { angle(it, mv(head.r, front)) <= 42 }
}

/** A started provider may wait for calibration or tracking. No samples cross a visit. */
interface EyeSource {
    val unsupported: String?
    val ready: Boolean

    fun start()

    fun read(clock: EyeClock, now: Double, head: Move): DoubleArray?

    fun stop()
}

/** A single visit reads the current gaze in the same coordinates as the head. */
interface GazeSource : AutoCloseable {
    fun read(now: Double, head: Move): DoubleArray?
}
