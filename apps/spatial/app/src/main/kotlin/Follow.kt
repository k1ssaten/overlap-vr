package io.github.haor.overlap

import kotlin.math.exp

/**
 * A value that follows its goal without a jolt. The guide tells a new goal about ten times a second, and the
 * eye must not see these steps: the speed changes softly too, and it does not swing. It stays twice
 * [time] behind a goal that moves, s.
 */
internal class Follow(private val time: Double) {
    var at = .0
        private set
    private var speed = .0

    fun set(value: Double) {
        at = value
        speed = .0
    }

    fun to(goal: Double, dt: Double): Double {
        val left = exp(-dt / time)
        val far = at - goal
        val way = (speed + far / time) * dt
        at = goal + (far + way) * left
        speed = (speed - way / time) * left
        return at
    }
}

/** A place that follows in the same way. */
internal class FollowPlace(time: Double) {
    private val parts = List(3) { Follow(time) }
    var set = false
        private set

    fun set(at: DoubleArray) {
        for (k in 0..2) parts[k].set(at[k])
        set = true
    }

    fun forget() {
        set = false
    }

    fun to(goal: DoubleArray, dt: Double) {
        for (k in 0..2) parts[k].to(goal[k], dt)
    }

    val at
        get() = DoubleArray(3) { parts[it].at }
}

/**
 * How much of an outline the user may see. The pictures of the cameras add to it in steps. The end of the
 * line goes at an even pace, a moment late, and never where no picture has been: when the pictures stop, it
 * comes to rest. The last one makes it whole, so then it waits for no more of them and does not slow down.
 */
internal class LinePace {
    private val follow = Follow(LATE)
    /** What the line would have if pictures went on coming after the last one. */
    private var over = .0
    private var whole = false

    fun rest() {
        follow.set(.0)
        over = .0
        whole = false
    }

    /** [done]: what the pictures have given. */
    fun step(done: Double, dt: Double, animate: Boolean): Double {
        if (done < 1) {
            if (whole) follow.set(1.0)
            whole = false
            over = .0
        } else if (whole) return 1.0
        else over += dt / FILL
        if (animate) follow.to(done + over, dt) else follow.set(done)
        whole = done >= 1 && follow.at >= 1
        return follow.at.coerceIn(.0, 1.0)
    }

    private companion object {
        const val LATE = .12
        /** The guide gives a whole line for so many seconds of pictures. */
        const val FILL = 1.2
    }
}
