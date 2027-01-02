package io.github.haor.overlap

import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.add
import io.github.haor.overlap.core.mul
import io.github.haor.overlap.core.mv
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.vec
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal fun smooth(a: Double, b: Double, x: Double): Double {
    val t = ((x - a) / (b - a)).coerceIn(.0, 1.0)
    return t * t * (3 - 2 * t)
}

/**
 * A band of light high on the walls, where base stations hang. It goes out where the user has
 * looked, so what is left tells where to look next. No arrow can do that: without a list from the
 * PC nobody knows on which side the other station is.
 */
internal class Field(private val lights: Lights) {
    /** Light that is left in each direction, all around. */
    private val left = DoubleArray(ROUND) { 1.0 }
    private val column = IntArray(Lights.COLUMNS) { Int.MIN_VALUE }
    private var center: DoubleArray? = null
    private var strength = .0
    /** Where the nearest light is that nobody has looked at, rad to the left of the view. NaN: there is none. */
    var unseen = Double.NaN
        private set

    private val size = DoubleArray(Lights.COLUMNS)

    private fun wrap(a: Double) = atan2(sin(a), cos(a))

    /** card: the first light comes out of it, if there is a [Flight]. */
    fun draw(p: Picture, dt: Double, t: Double, animate: Boolean, card: Move?, wide: Double) {
        val on = p.search != Search.NONE
        strength += ((if (on) 1.0 else .0) - strength) * soft(dt, .12)
        lights.busy = on || strength >= .02
        unseen = Double.NaN
        if (!lights.busy) {
            for (k in 0 until Lights.COLUMNS) {
                size[k] = .0
                lights.field.show(k, .0, .0)
            }
            lights.path.rest()
            return
        }
        // The band stays on the walls while the user moves a little.
        val old = center
        center =
            if (old == null) p.head.p.copyOf()
            else add(old, sub(p.head.p, old), soft(dt, 1.5))
        val look = mv(p.head.r, vec(.0, .0, -1.0))
        val yaw = atan2(-look[0], -look[2])
        val pitch = asin(look[1].coerceIn(-1.0, 1.0))
        val middlePoint = checkNotNull(center)
        lights.center(middlePoint)
        val flight = lights.flight
        val flies = lights.flies && flight?.over != true
        if (flies && card != null) flight?.draw(card, wide, middlePoint, yaw, dt, animate)
        if (on && !flies) look(p.search, yaw, pitch, dt)

        val middle = (yaw / STEP).roundToInt()
        var near = Double.NaN
        for (k in 0 until ROUND) if (left[k] > .5) {
            val d = wrap(k * STEP - yaw)
            if (near.isNaN() || abs(d) < abs(near)) near = d
        }
        val again = p.search == Search.AGAIN
        if (on && !again && !flies) unseen = near
        val pace = if (animate) soft(dt, .1) else 1.0
        for (c in middle - Lights.COLUMNS / 2 until middle + Lights.COLUMNS / 2) {
            val slot = c.mod(Lights.COLUMNS)
            val azimuth = c * STEP
            // The same columns serve all directions. One that changes its side begins anew.
            val moved = column[slot] != c
            if (moved) {
                column[slot] = c
                size[slot] = .0
                lights.field.turn(slot, azimuth)
            }
            val d = wrap(azimuth - yaw)
            val light = left[c.mod(ROUND)]
            val edge = 4 * light * (1 - light)
            val wave = if (again) .5 + .5 * sin(1.9 * t) else .5 + .5 * sin(abs(d) * 14 - 3.1 * t)
            val fade = strength * smooth(35.0, 29.0, Math.toDegrees(abs(d)))
            // A thin path leads out of the view when all the light in it is out.
            val out = light < .1 && !near.isNaN() && abs(near) > OUT && d * near > 0 && abs(d) > .1
            val want =
                if (light < .04) .0
                else
                    min(1.0, 1.25 * light) * (.86 + .24 * wave) * (1 + .3 * edge) *
                        (if (again) .85 else 1.0) * fade
            // What has flown to its place is there at once.
            if (flies) size[slot] = if (flight?.landed(c) == true) want / LARGEST else .0
            else size[slot] += (want / LARGEST - size[slot]) * pace
            lights.field.show(slot, size[slot], edge)
            if (out) lights.path.aim(slot, turned(azimuth), (1.2 + 2 * wave) * fade, .8 * wave, true)
            else lights.path.rest(slot)
        }
    }

    private fun turned(a: Double) = PATH.let { vec(-sin(a) * it[0], it[1], -cos(a) * it[0]) }

    private fun look(search: Search, yaw: Double, pitch: Double, dt: Double) {
        // Nothing found on the whole way around: once more.
        val out = left.count { it > .2 } == 0
        if (search == Search.AGAIN || out) {
            for (k in left.indices) left[k] = min(1.0, left[k] + (if (out) 1.0 else dt / .8))
            return
        }
        if (abs(pitch - Math.toRadians(HIGH)) > Math.toRadians(34.0)) return
        for (k in 0 until ROUND) {
            val d = Math.toDegrees(abs(wrap(k * STEP - yaw)))
            if (d < 20) left[k] = (left[k] - dt / .7 * smooth(20.0, 9.0, d)).coerceAtLeast(.0)
        }
    }

    companion object {
        const val STEP = 1.5 * PI / 180
        private const val ROUND = 240
        /** Height of the band above the horizon, deg, and its distance, m. */
        const val HIGH = 18.6
        const val FAR = 2.2
        /** Light nearer to the middle of the view than this needs no path to it. */
        private const val OUT = .42
        /** A column at its largest, compared with one that has all its light and rests. */
        const val LARGEST = 1.45

        private fun toward(azimuth: Double, row: Double): DoubleArray {
            val high = Math.toRadians(HIGH - row * 1.4)
            return mul(vec(-sin(azimuth) * cos(high), sin(high), -cos(azimuth) * cos(high)), FAR)
        }

        /** Point j of a column, or of one that stands [i] steps to its left. Every second row stands half a step aside. */
        fun place(j: Int, i: Int = 0): DoubleArray {
            val row = j - Lights.ROWS / 2
            return toward((i + (row and 1) * .5) * STEP, row.toDouble())
        }

        private fun fall(j: Int) = exp(-((j - Lights.ROWS / 2) / 2.3).let { it * it })

        /** The size of point j, m. */
        fun radius(j: Int) = (4.4 * fall(j) + .5) * PX * FAR

        private val PATH = toward(.0, .0).let { vec(-it[2], it[1], .0) }
    }
}
