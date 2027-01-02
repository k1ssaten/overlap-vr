package io.github.haor.overlap.core

import kotlin.math.abs
import kotlin.math.max

/**
 * Decides when an app may open the cameras. Cameras that were opened while the headset slept stayed
 * broken, all of them, until its next start. When the display goes on, the headset starts its own
 * cameras; that time is kept free as a precaution, see [CameraRest]. Who opens this app by hand already
 * uses the headset. All times are on the boot clock, s.
 */
class Wake(private val rest: CameraRest) {
    /** A session must never continue across a sleep, even when the display is on again. */
    @Volatile
    var epoch = 0L
        private set

    // A second pause can start before the worker sees the first one.
    private var lastSleep = 0L

    /** Every break since the worker checked this room was a pause with the display on. */
    @Synchronized fun paused(previous: Long) = previous >= lastSleep

    /** A reader can resume before anyone has looked at the display. */
    @Synchronized fun current(previous: Long, now: Double) = on && !blind(now) && previous == epoch

    private var on = false
    /** The display was on at the first look, and at every look since then. */
    private var fresh = false
    /** The user has opened the app by hand: the headset was in use before this app could see it. */
    private var opened = false
    private var since = 0.0
    private var looked = Double.NEGATIVE_INFINITY
    private var timed = true
    private var slept = 0.0
    private var flow = 0.0
    private var pose = Double.NEGATIVE_INFINITY

    /**
     * Tells if the display is on now, and how long the headset has slept since its start. What
     * nobody looked at counts as sleep: the first look, and the time when this app stood still.
     */
    @Synchronized
    fun look(now: Double, on: Boolean, slept: Double?) {
        // Screen-off is conclusive even when the clocks are not. Otherwise wait for a clean look.
        timed = !on || slept != null
        if (!timed) return
        val sleep = slept != null && abs(slept - this.slept) > .02
        val gap = blind(now) || sleep
        if (this.on && (!on || gap)) {
            epoch++
            if (!on || sleep) lastSleep = epoch
        }
        if (!this.on || gap) since = now
        fresh = on && if (gap) looked == Double.NEGATIVE_INFINITY else fresh
        this.on = on
        if (slept != null) this.slept = slept
        looked = now
    }

    /** The user has opened the app by hand. Any sign of a sleep ends what this tells. */
    @Synchronized
    fun openedByHand() {
        opened = true
    }

    /** A head pose came. After a jump the tracking has begun anew. */
    @Synchronized
    fun pose(now: Double, jumped: Boolean = false) {
        if (jumped || now - pose > GAP) flow = now
        pose = now
    }

    /** Nobody has looked at the display for too long. The next look begins another epoch. */
    @Synchronized fun blind(now: Double) = !timed || now - looked > BLIND

    /** How long the display is on without a break. */
    @Synchronized fun awake(now: Double) = if (on && !blind(now)) now - since else 0.0

    /** The display is on for long, but no head poses come. */
    @Synchronized fun lost(now: Double) = awake(now) > LONG && now - pose > 1

    /** An open session only needs a fresh pose. The first picture also needs time to settle. */
    @Synchronized
    fun poseReady(now: Double, opened: Boolean): Boolean {
        if (now - pose > GAP) return false
        return opened || opensIn(now) <= 0
    }

    /** So long the cameras must stay closed at least, s. */
    @Synchronized
    fun opensIn(now: Double): Double {
        val steady = if (now - pose > GAP) .0 else now - flow
        return max(
            (if (opened && fresh) rest.poses else rest.display) - awake(now),
            rest.poses - steady,
        )
    }

    fun mayOpen(now: Double) = poseReady(now, false)

    /**
     * For a session without cameras. When the user has just started the app, it need not wait for
     * the tracking. After a sleep the first head pose tells that the headset is in use again. The
     * pause after that protects the cameras only, and the networks need just as long to load.
     */
    @Synchronized
    fun mayLoad(now: Double, watched: Boolean) =
        on && !blind(now) && (watched && fresh || pose >= since && now - pose <= GAP)

    companion object {
        /** The display can go off and on during the check. Read the session number last. */
        inline fun active(epoch: Long, check: () -> Boolean, current: () -> Long) =
            check() && current() == epoch

        private const val LONG = 10.0
        private const val BLIND = 1.0
        private const val GAP = .5
    }
}

/**
 * Leave the cameras idle between sessions, even if a loop or a new owner asks at once. Ten starts
 * in ten seconds could all come in the first second. Count the pause from the end of close.
 */
class Openings {
    private var busy = false
    private var last = Double.NEGATIVE_INFINITY
    private var since = .0
    private var seconds = .0

    /** Sessions since the start of the app, for the log. */
    @get:Synchronized
    var count = 0
        private set

    @Synchronized fun seconds(now: Double) = if (busy) seconds + now - since else seconds

    @Synchronized
    fun begin(now: Double): Boolean {
        if (busy || now - last <= PAUSE) return false
        busy = true
        since = now
        count++
        return true
    }

    /** A failed attempt to create a session must also leave a pause. */
    @Synchronized
    fun end(now: Double) {
        if (busy) seconds += now - since
        last = now
        busy = false
    }

    private companion object {
        const val PAUSE = 1.0
    }
}
