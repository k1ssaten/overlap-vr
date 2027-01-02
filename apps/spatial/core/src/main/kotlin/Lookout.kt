package io.github.haor.overlap.core

import kotlin.math.min

/**
 * How long the cameras may stay open for a room that is missing. A station often crosses the view
 * for half a second, and a new camera session needs longer than that. So one session stays open.
 * Who has not looked at a station by then gets the short looks again, see [RecallTrigger].
 *
 * It also limits how often a session may begin, whatever ended the last one. Times in s.
 */
class Lookout {
    private var spent = .0
    private var since = Double.NaN
    private val starts = ArrayDeque<Double>()
    private var faults = 0
    private var rest = Double.NEGATIVE_INFINITY

    /**
     * Another search begins: after a sleep, at the start of a stream, when the user asks for it.
     * Faults of the earlier ones do not count against it. [mayOpen] limits the sessions anyway.
     */
    @Synchronized
    fun renew(now: Double) {
        spent = .0
        faults = 0
        rest = min(rest, now + 1)
        if (!since.isNaN()) since = now
    }

    /** A place that is known costs nothing here. */
    fun holds(now: Double, missing: Boolean) = missing && lasts(now)

    /** Only the time with open cameras counts. */
    @Synchronized
    fun lasts(now: Double) = spent + (if (since.isNaN()) .0 else now - since) < LONGEST

    @Synchronized
    fun mayOpen(now: Double): Boolean {
        while (starts.isNotEmpty() && now - starts.first() >= 60) starts.removeFirst()
        return now >= rest && starts.size < RecallTrigger.PER_MINUTE
    }

    /** Before the attempt, so that one that fails counts too. */
    @Synchronized
    fun opened(now: Double) {
        since = now
        starts.addLast(now)
    }

    @Synchronized
    fun closed(now: Double) {
        if (!since.isNaN()) spent += now - since
        since = Double.NaN
    }

    @Synchronized
    fun worked() {
        faults = 0
    }

    @Synchronized
    fun failed(now: Double) {
        faults++
        rest = now + (1 shl min(faults, 5))
        if (faults > MOST_FAULTS) spent = LONGEST
    }

    /** What serves the cameras is broken. The short looks have their own pauses. */
    @Synchronized
    fun giveUp() {
        spent = LONGEST
    }

    companion object {
        const val LONGEST = 120.0
        private const val MOST_FAULTS = 6
    }
}

/** When the finder gets another picture of the open session. */
class FinderPace {
    private var last = Double.NEGATIVE_INFINITY
    private val early = ArrayList<DoubleArray>()
    /** So many pictures in a row have shown a station. */
    @Volatile private var follow = 0

    fun due(pose: Pose, ready: Boolean, hot: Boolean): Boolean {
        if (norm(pose.w) > CALM) return false
        // The networks still load, and only a few pictures can wait for them. One of each direction
        // tells more than three of the first.
        if (!ready)
            return early.size < Recall.PICTURES &&
                early.all { angle(it, gaze(pose)) >= RecallTrigger.NEW_DIRECTION }
        // A picture of a station did not suffice. The next one may be the last that shows it.
        val pause = if (follow in 1..FOLLOW) NEXT else if (hot) HOT else USUAL
        return pose.t - last >= pause - 1e-9
    }

    fun taken(pose: Pose, ready: Boolean) {
        last = pose.t
        if (ready) early.clear() else early += gaze(pose)
    }

    fun judged(station: Boolean) {
        follow = if (station) follow + 1 else 0
    }

    private fun gaze(pose: Pose) = mv(pose.r, vec(.0, .0, -1.0))

    companion object {
        /** [Recall] takes no outline from a faster head, rad/s. */
        const val CALM = .5
        const val USUAL = .2
        /**
         * Half of all logged minutes of a stream are hot, so this must not cost a return. On
         * recorded returns it brought the same ones back after the same time.
         */
        const val HOT = .33
        /** [Recall] counts no two pictures of one station that are nearer than 0.14 s. */
        const val NEXT = .17
        /** A lamp that looks like a station must not hold the fast pace for ever. */
        private const val FOLLOW = 8
    }
}

/** What a held look needs from one camera session. */
interface Shots : AutoCloseable {
    /**
     * When the newest picture was taken, on the boot clock. Null: no picture may be taken now. NaN:
     * it is the last one again, or nobody can date it.
     */
    fun next(): Double?
}

/**
 * The cameras during a held look: one session until the place is back or the time is over. All
 * times are on the boot clock, s, and the pauses in ms.
 */
class HeldCamera<S : Shots>(
    private val lookout: Lookout,
    private val now: () -> Double,
    private val pause: (Long) -> Unit,
    /** The place is missing, the display is on, and nobody else needs the cameras. */
    private val wanted: () -> Boolean,
    private val mayOpen: () -> Boolean,
    private val open: () -> S,
    /** A picture that is taken now would be used. */
    private val due: () -> Boolean,
    private val use: (S, Double) -> Unit,
    private val failed: (Exception) -> Unit,
) {
    /** Pictures of this session. */
    private var used = 0

    private fun goes() = wanted() && lookout.lasts(now())

    fun run() {
        while (goes()) {
            if (!mayOpen() || !lookout.mayOpen(now())) {
                pause(50)
                continue
            }
            used = 0
            lookout.opened(now())
            try {
                open().use(::watch)
            } catch (e: InterruptedException) {
                // A gap in the head poses also ends a session. Only this one, not the whole look.
                if (Thread.currentThread().isInterrupted || !goes()) throw e
                if (used == 0) lookout.failed(now())
            } catch (e: Exception) {
                if (!goes()) return
                lookout.failed(now())
                failed(e)
            } finally {
                lookout.closed(now())
            }
        }
    }

    private fun watch(shots: S) {
        val still = Standstill(3000)
        while (goes()) {
            if (!due()) {
                still.over()
                pause(15)
                continue
            }
            val asked = now()
            val time = shots.next()
            if (time == null) still.over()
            else if (time.isNaN()) {
                val got = now()
                check(!still.goesOn((asked * 1000).toLong(), (got * 1000).toLong())) {
                    "the cameras give no new picture"
                }
            } else {
                still.over()
                use(shots, time)
                if (++used == WORKS) lookout.worked()
                continue
            }
            pause(15)
        }
    }

    private companion object {
        /** After so many pictures an earlier failure is over. */
        const val WORKS = 30
    }
}
