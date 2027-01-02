package io.github.haor.overlap

import io.github.haor.overlap.core.Aim
import io.github.haor.overlap.core.Cue
import io.github.haor.overlap.core.Guide
import io.github.haor.overlap.core.Hint
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Step
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.Way
import io.github.haor.overlap.core.add
import io.github.haor.overlap.core.dot
import io.github.haor.overlap.core.mm
import io.github.haor.overlap.core.mul
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.rot
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.turnOf
import io.github.haor.overlap.core.tv
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.sin

/** One pixel of the design, seen from the eye: 22.4 of them are one degree. */
const val PX = 1.0 / 1286

/** Height of the band above the horizon, deg, and its distance, m. */
const val BAND_HEIGHT = 18.6
const val BAND_DISTANCE = 2.2

fun distance2(a: DoubleArray, b: DoubleArray): Double {
    val x = a[0] - b[0]
    val y = a[1] - b[1]
    val z = a[2] - b[2]
    return x * x + y * y + z * z
}

fun smooth(a: Double, b: Double, x: Double): Double {
    val t = ((x - a) / (b - a)).coerceIn(.0, 1.0)
    return t * t * (3 - 2 * t)
}

/** Pass this exact handle back on a tap. A station number alone can belong to a later visit. */
class StationChoice(val number: Int, val place: Move, val eye: DoubleArray) {
    fun inStage(stage: Move) = stage * place
}

val Target.outlined
    get() = known && shape != null && part > 0

// Sightings accepts finder distances up to 9 m. Allow a third more for depth error and
// movement since the picture. This limits only the display, never the solve or completion.
private const val DISPLAY_RANGE = 12.0

private fun Target.inRange(head: Move) = distance2(at.p, head.p) <= DISPLAY_RANGE * DISPLAY_RANGE

/** An invalid destination must not turn the next mark in the list into a direction. */
fun Cue.forDisplay(head: Move): Cue {
    if (step != Step.HOLD && step != Step.FIND && step != Step.OTHER) return this
    val next = targets.firstOrNull() ?: return this
    if (next.inRange(head)) return this
    val done = targets.filter { it.outlined && it.part >= 1 && it.inRange(head) }
    return Cue(if (done.isEmpty()) Step.FIND else Step.OTHER, done, Way.AHEAD, null, Hint.NONE)
}

/** Guide fixes this line at the start. Turning the head must not rotate the line. */
class Lean(val from: DoubleArray, val goal: DoubleArray) {
    val axis = mul(sub(goal, from), 1 / Guide.PACE)

    fun inStage(stage: Move) = Lean(stage.at(from), stage.at(goal))

    // The guide ends the cue at 60% of the proposed pace.
    fun fraction(at: DoubleArray) = (dot(sub(at, from), axis) / (Guide.PACE * .6)).coerceIn(.0, 1.0)

    /** No left or right arrow when the movement would mostly be forward or back. */
    fun left(head: Move): Boolean? {
        val x = tv(head.r, axis)[0]
        return if (abs(x) < .6) null else x < 0
    }
}

/** The light on the walls that leads to a station that nobody has seen yet. */
enum class Search {
    NONE,
    /** It goes out where the user has looked. */
    LOOK,
    /** Nothing was found: all of it comes back. */
    AGAIN,
}

/**
 * How the known place comes back in the room, s. The station that the user looks at gets its
 * outline, light runs from there to the others, each gets its outline when the light is there, and
 * all light goes back into the card.
 */
object Back {
    const val FIRST = .85
    const val RUN = 1.25
    const val OTHER = 1.95
    const val TOLD = 2.5
    const val HOME = 3.9
    const val END = 4.4

    /** When the light comes to a station that is this part of its whole way from the first one. */
    fun reached(part: Double) = RUN + (OTHER - RUN) * (.5 - sin(asin(1 - 2 * part) / 3))
}

/** What is drawn in one moment. Everything is in the Stage. */
class Picture(
    val head: Move,
    targets: List<Target>,
    val way: Way = Way.AHEAD,
    val lean: Lean? = null,
    /** Both worlds are one: the lines turn white. */
    val one: Boolean = false,
    /** Only the position check supplies a list. It can be empty between samples. */
    val devices: List<Move>? = null,
    val say: Boolean = true,
    val search: Search = Search.NONE,
    /** All stations are measured: light joins them, in the room. */
    val joined: Boolean = false,
    /** The user shall go to another place: how far the stations are away matters now. */
    val come: Boolean = false,
    /** Seconds since the known place came back, see [Back]. */
    val back: Double? = null,
    /** The transform used to place the measured targets in this Stage. */
    val stage: Move? = null,
    /** Null outside the search. The ring centre is already in the Stage. */
    val aim: Aim? = null,
    val removable: StationChoice? = null,
    /** The place of the station that the user has just taken away. */
    val removed: Move? = null,
    /** Finished outlines outside the PC list. No arrows, connecting lines or progress. */
    unlisted: List<Target> = emptyList(),
) {
    // The answer and the known room can also supply marks without a guide cue.
    val targets =
        if (targets.all { it.inRange(head) }) targets else targets.filter { it.inRange(head) }
    val unlisted =
        if (unlisted.all { it.inRange(head) }) unlisted else unlisted.filter { it.inRange(head) }

    fun with(head: Move) =
        Picture(
            head,
            targets,
            way,
            lean,
            one,
            devices,
            say,
            search,
            joined,
            come,
            back,
            stage,
            aim,
            removable,
            removed,
            unlisted,
        )

    fun changeFrom(previous: Move?): Move? =
        if (stage == null || previous == null || stage === previous) null
        else stage * previous.back()

    /** Every look is done, and the calculation is not. */
    val confirming
        get() =
            !joined &&
                back == null &&
                devices == null &&
                targets.size >= 2 &&
                targets.all { it.outlined && it.part >= 1 }
}

/** Both poses are already in the current Stage. A new lens can revise depth by several cm. */
fun Picture.revised(target: Target, old: Move?, wasOutlined: Boolean, dt: Double): Move {
    val at = target.at
    if (old == null || target.outlined && !wasOutlined) return at
    if ((stage == null || !target.outlined) && norm(sub(at.p, old.p)) > .025) return at
    return old.toward(at, soft(dt, BETTER))
}

/** So much of the way to another pose. */
fun Move.toward(to: Move, g: Double) =
    Move(mm(rot(mul(turnOf(mm(to.r, back().r)), g)), r), add(mul(p, 1 - g), to.p, g))

/** A better place comes with each picture, about ten times a second. It is followed in two stages of this time, s. */
const val BETTER = .07
