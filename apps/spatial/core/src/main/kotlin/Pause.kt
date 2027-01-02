package io.github.haor.overlap.core

/**
 * Tells if the room is still the same after this app stood still while the headset was awake.
 *
 * Nobody watched the display meanwhile, so the cameras must begin anew. That is the business of
 * [Wake]. The places of the stations depend on the tracking only. They stay good if the head poses
 * went on without a gap, or if the headset has compared its map after the gap and it had not moved.
 * All times are on the boot clock, s.
 */
class Pause {
    enum class Room {
        /** Ask again soon. Nothing may be sent or measured until then. */
        UNKNOWN,
        /** The poses went on. */
        WATCHED,
        /** The poses stopped too, but the map of the headset did not move. */
        FOUND,
        OTHER,
    }

    class Comparison(same: Boolean, shift: Double, turn: Double) {
        val still = same && shift < SHIFT && turn < TURN
    }

    private var pose = Double.NEGATIVE_INFINITY
    private var since = Double.NaN
    private var compared = Double.NEGATIVE_INFINITY
    private var result = Room.WATCHED

    /**
     * The native reader puts a comparison on the pose that made it. It starts the comparison timer
     * again on each gap or change of frame. Keep that row together, also on reconnect.
     */
    @Synchronized
    fun pose(t: Double, relocated: Boolean = false, map: Comparison? = null): Boolean {
        if (t <= pose) return false
        val gap = t - pose > GAP
        pose = t
        // A comparison across the last gap cannot undo an earlier move or prove a missing link.
        result =
            when {
                result == Room.OTHER || map?.still == false -> Room.OTHER
                gap && result == Room.UNKNOWN -> Room.OTHER
                gap || relocated -> Room.UNKNOWN
                map != null && result == Room.UNKNOWN -> Room.FOUND
                else -> result
            }
        if (map != null && result == Room.FOUND) compared = t
        return true
    }

    /** A new native reader has no map sample from the previous stream. */
    @Synchronized
    fun disconnected() {
        result = Room.OTHER
    }

    /** Consume only the poses already read, never a timestamp ahead of the reader. */
    @Synchronized
    fun watched() {
        result = Room.WATCHED
        compared = Double.NEGATIVE_INFINITY
        since = Double.NaN
    }

    /** A change of local frame needs a fresh map comparison, even with no gap in poses. */
    @Synchronized
    internal fun current(now: Double) =
        now - pose < GAP && (result == Room.WATCHED || result == Room.FOUND)

    @Synchronized
    fun room(now: Double): Room {
        if (since.isNaN()) since = now
        if (now - since >= PATIENCE || result == Room.OTHER) return Room.OTHER
        // A backlog that nearly reached the worker can still contain a change of frame.
        if (pose < since || now - pose >= GAP) return Room.UNKNOWN
        return result
    }

    /** Only a comparison on a fresh pose in this display interval can bring a fit across sleep. */
    @Synchronized
    fun afterSleep(now: Double, awake: Double): Room {
        if (result == Room.OTHER || awake >= PATIENCE) return Room.OTHER
        if (awake <= .0) return Room.UNKNOWN
        if (result == Room.FOUND && now - compared in .0..awake && now - compared < GAP)
            return Room.FOUND
        return Room.UNKNOWN
    }

    private companion object {
        /** Tracking that is alive gives a pose at least every 63 ms. */
        const val GAP = .3
        /** The headset compares its map 0.7 s after the first pose. The cameras wait for longer. */
        const val PATIENCE = 2.5
        const val SHIFT = .005
        const val TURN = .0017
    }
}
