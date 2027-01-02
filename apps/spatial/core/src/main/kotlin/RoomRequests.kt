package io.github.haor.overlap.core

import java.util.UUID

/** Main-thread decisions between a request from the window and arrival of a Stage. */
class RoomRequests {
    var door = 0
        private set

    var moves = 0
        private set

    var visit: String? = null
        private set

    /** One pending guide per window. A null visit continues the guide in the window itself. */
    class Opening(val visit: String?) {
        val inWindow
            get() = visit == null

        // An icon tap while the old room is stopped must leave Start available.
        fun active(inRoom: Boolean, inFront: Boolean) = inWindow || !inRoom || inFront
    }

    private var returning: String? = null
    private var due = Double.NEGATIVE_INFINITY
    private var held: Int? = null

    /** An Activity can come back with an Intent from a previous process. */
    fun ask(): String {
        returning = null
        held = null
        moves = 0
        due = Double.NEGATIVE_INFINITY
        return UUID.randomUUID().toString().also { visit = it }
    }

    fun accepts(id: String?, number: Int? = null) =
        id != null && id == visit && (number == null || held == null || held == number)

    /** A system panel can give a leave hint. Only the same room can resume the handoff. */
    fun hold(number: Int, id: String, on: Boolean): Boolean {
        if (!accepts(id, number) || on == (held != null)) return false
        held = if (on) number else null
        due = Double.NEGATIVE_INFINITY
        return true
    }

    fun enter(number: Int, id: String?): Boolean {
        if (!accepts(id, number)) return false
        door = number
        due = Double.NEGATIVE_INFINITY
        return true
    }

    /** False sends the guide back to the window. */
    fun transfer(afterPause: Boolean): Boolean {
        if (afterPause) moves = 0
        return ++moves <= 8
    }

    enum class Step {
        WAIT,
        OPEN,
        WINDOW,
    }

    /** The source can stop while the destination is on the way. Wait for either to start. */
    fun handoff(now: Double, visible: Boolean, tries: Int): Step {
        if (held != null || !visible || now < due) return Step.WAIT
        if (tries == 0) return Step.WINDOW
        due = now + 3
        return Step.OPEN
    }

    /** The previous Stage may still be waiting for the visibility timer. */
    fun leave(id: String? = visit, back: Boolean = true): Int {
        if (accepts(id)) {
            visit = null
            returning = if (back) id else null
        }
        return 1 - door
    }

    /** Sleep and the wait for an outstanding request do not count as time away. */
    fun away(now: Double, stopped: Double, awakeFor: Double) =
        now - maxOf(stopped, due) >= 10 && awakeFor >= 10

    enum class Waking {
        WAIT,
        CONTINUE,
        WINDOW,
        END,
    }

    /**
     * A brief display interruption keeps the guide. A recovery always returns to the window.
     * Only a room the user sees again may open that window.
     */
    fun waking(awakeFor: Double, inUse: Boolean, offFor: Double = Double.POSITIVE_INFINITY) =
        when {
            awakeFor <= 0 -> Waking.WAIT
            offFor <= 2.5 -> Waking.CONTINUE
            inUse -> Waking.WINDOW
            awakeFor < 10 -> Waking.WAIT
            else -> Waking.END
        }

    enum class Watch {
        AWAY,
        STAGE,
        WINDOW,
        NONE,
    }

    /**
     * A started Activity can return to the window. Only the one that entered can show the guide.
     */
    fun watch(inFront: Boolean, showing: Boolean, moving: Boolean, seen: Boolean) =
        when {
            !inFront -> Watch.AWAY
            held != null || moving || showing && seen -> Watch.NONE
            showing -> Watch.STAGE
            else -> Watch.WINDOW
        }

    /** A window opened during a handoff has no request of its own. */
    fun mayHideWindow(id: String?, seen: Boolean) =
        seen && visit != null && (id == null || accepts(id))

    fun returning(id: String) = returning == id

    /** A delayed window Intent cannot continue a guide from an earlier visit. */
    fun arrived(id: String): Boolean {
        if (!returning(id)) return false
        returning = null
        return true
    }
}
