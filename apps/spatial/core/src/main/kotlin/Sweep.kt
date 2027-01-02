package io.github.haor.overlap.core

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * How far the head has moved sideways after the outline was drawn. The pictures only have to come
 * from places that are far enough apart, so the user can go to either side or to both. [low] and
 * [high] are the ends of that way from where it began, m. It is full when it is [need] long.
 */
class Reach(
    private val axis: DoubleArray,
    private val zero: Double,
    val low: Double,
    val high: Double,
    private val need: Double,
) {
    val width
        get() = high - low

    /** 0 to 1. */
    val part = if (width >= need) 1.0 else width / need

    val full
        get() = part >= 1

    /** Where the head is, in parts of the whole way: 0 is where it began, 1 the end on the right. */
    fun at(head: DoubleArray) = (dot(head, axis) - zero) / max(.01, need)

    /** What the pictures cover, in the same units. */
    val covered
        get() = low / max(.01, need)..high / max(.01, need)

    fun inStage(m: Move): Reach {
        val turned = mv(m.r, axis)
        return Reach(turned, zero + dot(turned, m.p), low, high, need)
    }
}

/**
 * One look at a station: first the outline fills while the head rests, then the head moves
 * sideways. It counts the pictures itself. The solver may be busy for seconds, but the user must not
 * have to begin again for that. Progress belongs to a physical place, even if a new list changes
 * its name.
 */
internal class Sweep(
    var at: DoubleArray,
    private var head: DoubleArray,
    outlined: Boolean = false,
    /** How far the head has to go from end to end, m. */
    private val way: Double = SIDEWAYS,
) {
    var last = Double.NEGATIVE_INFINITY
    private var elapsed = .0
    var locked = false
    var paused = false

    /** The part of the outline that is drawn. It never goes back. */
    var outline = if (outlined) 1.0 else .0
        private set

    /** The solver had all its pictures before the first look: the PC sent its list late. */
    private var ready = false
    private var axis: DoubleArray? = if (outlined) across(at, head) else null
    private var zero = Double.NaN
    private var low = .0
    private var high = .0

    /** Outline and movement in one number, for the PC and for the count of measured stations. */
    var part = .0
        private set

    fun complete() {
        outline = 1.0
        part = 1.0
        if (axis == null) axis = across(at, head)
    }

    fun lost(now: Double) = now - last > if (outline >= 1) STAYS else Guide.GAP

    /** While the kind of the station is not known, its distance can jump by 15 %. */
    fun matches(p: DoubleArray) = norm(sub(at, p)) < .35 || beside(p) < 3.5 && deeper(p) < .3

    private fun beside(p: DoubleArray) = angle(sub(p, head), sub(at, head))

    private fun deeper(p: DoubleArray) =
        abs(ln(max(.01, norm(sub(p, head))) / max(.01, norm(sub(at, head)))))

    fun see(t: Double, p: DoubleArray, head: DoubleArray, pictures: Double) {
        if (t <= last) return
        this.head = head
        // A slow headset may give one picture a second. Each counts, but the time between does not.
        val dt = if (last == Double.NEGATIVE_INFINITY) .0 else min(t - last, Guide.GAP)
        last = t
        if (pictures >= 1) ready = true
        // The user sees an outline that stays on the station, not its distance. An outline that
        // jumps fills slowly, but it does fill.
        val jumps = beside(p) > STILL || deeper(p) > .3
        at = p
        if (outline < 1) {
            outline = min(1.0, outline + min(dt, .3) / FILL * if (jumps && !ready) .4 else 1.0)
            locked = outline > 0
            if (axis == null) axis = across(p, head)
            part = max(part, OUTLINE * outline)
            return
        }
        locked = true
        if (!paused) elapsed += dt
        paused = false
        include(head)
        advance()
    }

    /** A late outline can confirm pictures taken before the dial appeared. */
    fun captured(s: Spotted) {
        if (part >= 1 || s.heads.isEmpty()) return
        for (position in s.heads) include(position)
        // The guide and the finder saw the same interval. Never count it twice.
        elapsed = max(elapsed, s.watched - FILL)
        if (high - low >= need) complete() else if (outline >= 1) advance()
    }

    private fun include(head: DoubleArray) {
        val at = dot(head, axis!!)
        if (zero.isNaN()) zero = at
        low = min(low, at - zero)
        high = max(high, at - zero)
    }

    private fun advance() {
        val r = checkNotNull(reach)
        part = if (r.full) 1.0 else max(part, OUTLINE + (1 - OUTLINE) * r.part)
    }

    /** Head position, not the eye or the viewing direction: turning in place earns no width. */
    private fun across(p: DoubleArray, head: DoubleArray): DoubleArray {
        val v = sub(p, head)
        val length = max(.01, hypot(v[0], v[2]))
        return vec(-v[2] / length, .0, v[0] / length)
    }

    /** Only movement fills the bar. Who cannot move that far must not be stuck: it asks for less. */
    private val need
        get() = way * (1 - ((elapsed - PATIENCE) / EASES).coerceIn(.0, 1.0))

    /** Null until the outline is complete: do not ask for a movement before. */
    val reach
        get() =
            axis
                ?.takeIf { outline >= 1 }
                ?.let { Reach(it, if (zero.isNaN()) dot(head, it) else zero, low, high, need) }

    internal companion object {
        /** Time for the outline, s. */
        const val FILL = 1.2
        /** A complete outline stays for so long without a picture: the networks are shared, s. */
        private const val STAYS = 2.5
        /** The outline as a part of the whole look. */
        const val OUTLINE = .4
        /** An outline that moves by less seems to rest, deg. */
        private const val STILL = .6
        /** From end to end. The solver keeps the pictures of both ends, see sweepEnds, m. */
        const val SIDEWAYS = Guide.SIDE
        /** The end comes before the guide says that something is wrong. */
        const val PATIENCE = 5.0
        const val EASES = 8.0
    }
}
