package io.github.haor.overlap.core

/**
 * A camera session keeps one time base. Poses use the boot clock. On PICO OS 6.4.0 the first picture
 * of a session can have the wall clock and all others the monotonic clock. Thus one picture decides
 * nothing: two in a row must agree before the first time is given, and three in a row that
 * contradict the choice end it.
 */
class CameraClock {
    enum class Source {
        MONOTONIC,
        BOOT,
        WALL,
    }

    /** The clocks that fit all pictures since the last contradiction. */
    private var possible = emptySet<Source>()
    private var agreed = 0
    private var against = 0
    private var last = Double.NaN

    val source: Source?
        get() = possible.singleOrNull().takeIf { agreed >= AGREED }

    /** The boot time of a picture, or null for a picture that nobody can date yet. */
    fun time(stamp: Double, monotonic: Double, boot: Double, wall: Double): Double? {
        fun age(clock: Source) =
            when (clock) {
                Source.MONOTONIC -> monotonic - stamp
                Source.BOOT -> boot - stamp
                Source.WALL -> wall - stamp
            }
        val fits = Source.entries.filter { age(it) > -.02 && age(it) < 20 }.toSet()
        // A bad stamp or the same picture again says nothing about the clock.
        if (stamp <= 0.0 || fits.isEmpty()) return null
        val again = stamp == last
        last = stamp
        val both = possible intersect fits
        if (both.isNotEmpty()) {
            possible = both
            if (!again) agreed++
            against = 0
        } else {
            if (agreed >= AGREED && (again || ++against < WRONG)) return null
            possible = fits
            agreed = 1
            against = 0
        }
        if (agreed < AGREED) return null
        // After a short sleep two clocks can fit. Until one picture distinguishes them, take the
        // smallest plausible age.
        return boot - possible.minOf(::age)
    }

    private companion object {
        const val AGREED = 2
        const val WRONG = 3
    }
}

/** One gate for each camera session. Only a submitted picture counts as the first. */
class Exposure(
    private val epoch: Long,
    private val currentEpoch: () -> Long,
    private val active: () -> Boolean,
    private val permitted: () -> Boolean,
    private val poseReady: (opened: Boolean) -> Boolean,
) {
    private var opened = false

    /** Avoid preparing the first submission while the cameras cannot open. */
    fun ready() = opened || permitted() && poseReady(false)

    /** Both display queries can block. Check the pose and epoch after the last one. */
    fun allowed() =
        permitted() && Wake.active(epoch, { active() && poseReady(opened) }, currentEpoch)

    /** Check again after the pipeline seed has been written, immediately before submission. */
    fun submit(send: () -> Unit): Boolean {
        if (!allowed()) return false
        send()
        opened = true
        return true
    }

    /** Delay in ms before the next attempt, or zero to prepare a picture. */
    inline fun waitForPicture(
        hadPicture: Boolean,
        wait: Long,
        quiet: Boolean,
        loaded: () -> Boolean,
        busy: () -> Boolean,
    ): Long {
        if (hadPicture && (wait > 0 || !loaded() || busy())) {
            return if (wait > 0) minOf(wait, 25L) else if (quiet || !loaded()) 20 else 4
        }
        return if (ready()) 0 else 50
    }
}

/** What one picture of a short look at the room is good for. */
enum class Shot {
    /** No picture yet, or none with a known time. */
    NONE,
    /** The tracking has no pose for its time. */
    NO_POSE,
    TURNING,
    CALM,
}

/**
 * Takes pictures in an open session until the head was calm during one. It often starts to turn
 * while the cameras open. A new session costs more than to wait here, but the cameras stay open only
 * for [STEADY] from the first such picture, however often the head turns again.
 *
 * Null: the last picture is a calm one. Else the reason, in the words of the log. [may] is asked
 * before each picture and all the time while this waits. Times in s, the pause in ms.
 */
inline fun calmPicture(
    now: () -> Double,
    pause: (Long) -> Unit,
    may: () -> Boolean,
    turning: () -> Boolean,
    shot: () -> Shot,
): String? {
    var end = now() + FIRST_PICTURE
    var turned = false
    var first = true
    while (now() < end) {
        if (!first) pause(16)
        first = false
        if (!may()) return "blocked"
        if (turned && turning()) continue
        when (shot()) {
            Shot.NONE -> {}
            Shot.NO_POSE -> return "pose"
            Shot.CALM -> return null
            Shot.TURNING ->
                if (!turned) {
                    turned = true
                    end = now() + STEADY
                }
        }
    }
    return if (turned) "motion" else "clock"
}

/** The first picture of a new session can take a while, s. */
const val FIRST_PICTURE = .6
/** The longest wait for a calm head in one session, s. */
const val STEADY = 2.0

/** Finds out that the cameras deliver no new pictures for this time. All times in ms. */
class Standstill(private val limit: Long) {
    private var since: Long? = null

    fun over() {
        since = null
    }

    /** One more useless picture, with the times before and after the call for it. */
    fun goesOn(asked: Long, got: Long): Boolean {
        // The build of a network can hold one call for 12 s. The cameras are not the cause.
        val begin = since?.takeIf { got - asked < limit } ?: got
        since = begin
        return got - begin >= limit
    }
}
