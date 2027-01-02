package io.github.haor.overlap.core

import java.io.File
import kotlin.math.abs
import kotlin.math.atan2

/** One synchronous read, on the same boot clock as the head poses. */
class AnchorReading(
    val start: Double,
    val end: Double,
    val global: Move?,
    val local: Move?,
    val stationary: Move?,
    val sameMap: Boolean?,
) {
    // The getter has no time stamp. Bound both the call and its distance from the head pair.
    fun fresh(since: Double, headTime: Double, now: Double) =
        start >= since &&
            headTime >= since &&
            end - start in 0.0..0.05 &&
            abs(headTime - end) <= .05 &&
            now - end in 0.0..0.1

    /**
     * Test the two native frames against the simultaneous local and world head poses. At creation
     * we can also check both against an independent Stage join.
     */
    fun joined(localFromWorld: Move?, fromStage: Move? = null): Move? {
        if (localFromWorld == null || local == null || global == null) return null
        val inWorld = localFromWorld.back() * local
        if (!inWorld.closeTo(global)) return null
        if (fromStage != null && !global.closeTo(fromStage)) return null
        return global
    }

    private fun Move.closeTo(other: Move) =
        norm(sub(p, other.p)) < .03 && norm(turnOf(mm(r, transpose(other.r)))) < .015

    companion object {
        // Both native records use (-y, x, z) in the tracking basis. Quaternions here are xyzw.
        fun trackingPose(p: DoubleArray, q: DoubleArray) =
            Move(quatMatrix(doubleArrayOf(-q[2], q[1], q[3], q[0])), vec(-p[1], p[0], p[2]))
    }
}

/** Changes from the surveyed world into the new one. Never used as station placements. */
class AnchorTrial(internal val first: Move?, internal val stationary: Move?) {
    class Guess(val anchor: Move?, val map: Move?, val unchanged: Boolean)

    fun compare(row: AnchorReading, localFromWorld: Move?, sameMap: Boolean? = row.sameMap): Guess {
        val current = row.joined(localFromWorld)
        val unchanged =
            first != null &&
                current != null &&
                norm(sub(first.p, current.p)) < .00001 &&
                norm(turnOf(mm(current.r, transpose(first.r)))) < .00001
        // A matching UUID can just echo a cached pose from the previous map.
        val anchor =
            if (current == null || first == null || unchanged && sameMap == false) null
            else current * first.back()
        // Across maps this is a deliberately blind control, labelled as such in the log.
        val map =
            if (stationary != null && row.stationary != null) row.stationary.back() * stationary
            else null
        return Guess(anchor, map, unchanged)
    }
}

class HandError(val mm: Double, val yaw: Double)

/** Median over six typical hand positions, in the head frame at the time of the reference. */
fun handError(guess: Move, truth: Move, head: Move): HandError {
    val error = guess * truth.back()
    val r = error.r
    val distances =
        DoubleArray(6) { i ->
            val hand = head.at(vec(if (i < 3) -.3 else .3, -.25, -.3 - .2 * (i % 3)))
            norm(sub(error.at(hand), hand))
        }
    return HandError(1000 * median(distances), Math.toDegrees(abs(atan2(r[2] - r[6], r[0] + r[8]))))
}

/**
 * Only the reader process calls this. A crash leaves the marker in private, non-backed-up storage.
 * A rejected layout leaves it there too. Missing libraries and a lost fix are ordinary replies.
 */
fun guardedRead(marker: File, read: () -> Boolean): Boolean {
    if (!marker.createNewFile()) return false
    return read() && marker.delete()
}
