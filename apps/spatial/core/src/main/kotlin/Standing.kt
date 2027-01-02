package io.github.haor.overlap.core

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/** Spread of one look at a station beside the line of sight, m. A turning head makes it worse. */
internal fun beside(far: Double, turning: Double = .0) =
    hypot(.0015, hypot(.0013, .0012 * turning) * far)

/** The spread along the line of sight, m. */
internal fun along(far: Double, turning: Double = .0) =
    hypot(.004, hypot(.0025, .005 * turning) * far * far)

/**
 * A finished measurement whose places hold in the present world. The user can measure again from a
 * worse place. That must not cost the better answer, but a wrong one must always give way.
 *
 * The told errors alone cannot decide this: the older answer can be wrong and still look exact. A
 * poor view leaves the distance of a station open, but it always shows the direction well. So the
 * older answer stays only if the newer view, as far as it can tell, has each station in the same
 * place.
 */
class Standing(
    /** The listed places of the stations as they are now, in the order of the list. */
    val places: List<Move>,
    val shape: String?,
    /** Stations that were really seen. */
    val seen: List<Int>,
    /** The error to expect at a hand now, m. */
    val sd: Double,
    /** Not measured with the first lens of the headset, see [Sightings.seasoned]. */
    val seasoned: Boolean,
) {
    class Verdict(
        /** Why the newer one takes over. Null: the older one stays. */
        val why: String?,
        /** The largest change at a hand near the user, m. */
        val hand: Double,
        /** The largest change of a station for this view, in spreads of one look. */
        val view: Double,
    ) {
        val stays
            get() = why == null
    }

    /** eye: where the user has measured the [next] one. */
    fun against(next: Standing, eye: DoubleArray): Verdict {
        fun gives(why: String) = Verdict(why, Double.NaN, Double.NaN)
        if (places.size != next.places.size) return gives("other stations")
        if (!seen.containsAll(next.seen)) return gives("it has seen more stations")
        // Another housing moves its station by centimetres. The newer view decides.
        if (shape != next.shape) return gives("another housing")
        val by = next.places[0] * places[0].back()
        val hand = HANDS.maxOf { h -> add(eye, h).let { norm(sub(by.at(it), it)) } }
        val view = next.seen.maxOf { k -> off(places[k].p, next.places[k].p, eye) }
        val why =
            when {
                !seasoned -> "the first lens"
                next.sd < CLEARLY * sd -> "about as exact"
                view >= 1 -> "the stations are not in the same place"
                hand >= next.sd -> "too far apart"
                else -> null
            }
        return Verdict(why, hand, view)
    }

    private fun off(old: DoubleArray, new: DoubleArray, eye: DoubleArray): Double {
        val ray = sub(new, eye)
        val far = max(.1, norm(ray))
        val d = sub(old, new)
        val deep = dot(d, ray) / far
        return max(norm(sub(d, mul(ray, deep / far))) / beside(far), abs(deep) / along(far))
    }

    private companion object {
        /** Two visits from the same place can tell errors that differ by a fifth. */
        const val CLEARLY = 1.5
        /** Hands on all sides of the user. */
        val HANDS = List(4) { vec(.6 * sin(it * Math.PI / 2), -.35, .6 * cos(it * Math.PI / 2)) }
    }
}
