package io.github.haor.overlap.core

import kotlin.math.max

/**
 * A look that the user asked for on the PC, and what becomes of it. It never takes a good placement
 * away. All times are on the boot clock, s.
 */
class AskedLook {
    enum class End(val word: String) {
        NOT_YET(""),
        /** The stations are where they should be. */
        DONE("done"),
        /** No station came into view in time. */
        NONE("none"),
        /** The stations are seen clearly, but not where they were measured. */
        OFF("off"),
    }

    var on = false
        private set

    var seen = 0
        private set

    var end = End.NOT_YET
        private set

    /** The next try, when the last one saw nothing. */
    private var again = 0.0
    private var until = 0.0

    fun begin(now: Double) {
        on = true
        seen = 0
        end = End.NOT_YET
        again = now
        until = now + LONGEST
    }

    fun due(now: Double) = on && now >= again

    fun tried(now: Double) {
        again = now + PAUSE
    }

    fun saw(stations: Int) {
        if (on) seen = max(seen, stations)
    }

    fun ends(how: End) {
        if (!on) return
        on = false
        end = how
    }

    /** True: the time is over now. The search in the background can still go on. */
    fun expired(now: Double): Boolean {
        if (!on || now < until) return false
        ends(if (seen > 0) End.DONE else End.NONE)
        return true
    }

    private companion object {
        const val LONGEST = 30.0
        const val PAUSE = 1.0
    }
}
