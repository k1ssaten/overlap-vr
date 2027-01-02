package io.github.haor.overlap

import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Way
import io.github.haor.overlap.core.add
import io.github.haor.overlap.core.inView
import io.github.haor.overlap.core.mm
import io.github.haor.overlap.core.mv
import io.github.haor.overlap.core.rot
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.tv
import io.github.haor.overlap.core.vec
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

internal const val DEPTH = 1.25

internal class CardSize(
    val halfWidth: Double = .20,
    val halfHeight: Double = .09,
    val scale: Double = DEPTH,
) {
    companion object {
        /** The highest card still leaves room for a station. */
        private const val MOST = .31
        val HIGHEST = CardSize(halfHeight = MOST / 2)

        fun measured(width: Float, height: Float, metersPerDp: Float): CardSize {
            // One dp is one pixel of the design.
            val unit = min(PX, MOST / height)
            return CardSize(width * unit / 2, height * unit / 2, DEPTH * unit / metersPerDp)
        }
    }
}

internal data class Placement(
    val at: Move? = null,
    val scale: Double = DEPTH,
    val above: Boolean = false,
    val side: Int = 0,
    /** It stands below a station. */
    val atStation: Boolean = false,
    /** Where it is wanted in the view, as tangents, and that it is on its way there. */
    val goalX: Double = .0,
    val goalY: Double = .0,
    val coming: Boolean = false,
    /** Half of its height there: the words keep their place when some more come below them. */
    val half: Double = .0,
)

internal fun soft(dt: Double, time: Double) = 1 - exp(-dt / time)

internal class Level(head: Move) {
    // Near the ceiling the horizon can flip on a small nod. Fade out roll correction
    // between 60 and 76 degrees so a reclining reader keeps the words and marks upright.
    private val horizon = hypot(head.r[3], head.r[4])
    val roll = atan2(head.r[3], head.r[4]) * (4 * horizon - 1).coerceIn(.0, 1.0)
    val axes = mm(head.r, rot(.0, .0, -roll))
    private val up = vec(axes[1], axes[4], axes[7])

    /** The card's up projected onto the plane that faces the eye. */
    fun facing(face: Move): DoubleArray {
        val v = tv(face.r, up)
        return rot(.0, .0, atan2(-v[0], v[1]))
    }
}

/** No station and no outline is behind the card. */
private fun CardSize.hidesNothing(card: Move, p: Picture): Boolean {
    val w = halfWidth * DEPTH
    val h = halfHeight * DEPTH
    // Intersect the sight line to each station with the plane of the fixed card.
    val plane = card.back()
    val eye = plane.at(p.head.p)
    if (eye[2] < .5) return false
    for (target in p.targets) {
        val v = sub(plane.at(target.at.p), eye)
        if (-v[2] < .15) continue
        val k = eye[2] / -v[2]
        val margin = .085 * k + .015 * eye[2]
        if (abs(eye[0] + k * v[0]) > w + margin) continue
        val y = eye[1] + k * v[1]
        if (y > -h - margin && y < h + margin + (if (target.outlined) .06 * eye[2] else .0))
            return false
    }
    return true
}

/**
 * Project onto one upright plane. Turning the card to face the eye separately would tilt the top
 * edge towards the station when the user looks up and to the side.
 */
internal fun placeCard(
    p: Picture,
    dt: Double,
    frame: Level,
    size: CardSize,
    previous: Placement,
    animate: Boolean,
): Placement {
    val head = p.head
    val level = frame.axes
    val w = size.halfWidth
    val h = size.halfHeight
    // Reserve the space swept by a corner of a level card in a tilted view.
    val tilt = abs(sin(frame.roll))
    val edgeX = .62 - .35 * tilt
    val maxX = max(.0, min(.59, edgeX) - w)
    val old = previous.at?.let { tv(level, sub(it.p, head.p)) }
    // Never interpolate from a frame that predates a pause in rendering.
    val follow =
        if (!animate || dt >= .1 || old == null || old[2] > -.5) 1.0 else soft(dt, .12)
    // Leave the centre for the hands. A station must not pull the card across a ring.
    val checkingHands = p.one && p.devices != null
    val aim =
        if (checkingHands || p.way != Way.AHEAD || p.lean != null) null
        else
            p.targets.firstOrNull { inView(head, it.at.p) }?.let { tv(level, sub(it.at.p, head.p)) }
    // On leaving the field of view, re-enter on the same side instead of following a station.
    val xGoal =
        when {
            aim != null -> aim[0] / -aim[2]
            else -> .0
        }.coerceIn(-maxX, maxX)
    val xStart = if (old == null || follow == 1.0 || previous.side != 0) xGoal else old[0] / -old[2]
    var x = (xStart + follow * (xGoal - xStart)).coerceIn(-maxX, maxX)
    // The width uses part of the vertical field. The height projects by the cosine too.
    val vertical = abs(cos(frame.roll))
    val space = .36 - tilt * (abs(x) + w)
    val maxY = max(.0, (if (.35 * vertical <= space) .35 else space / vertical) - h)
    val yGoal =
        when {
            checkingHands -> maxY
            aim != null -> aim[1] / -aim[2]
            p.way == Way.DOWN -> .09
            else -> -.09
        }.coerceIn(-maxY, maxY)
    // The two nearest free edges. A second box can block one of them.
    var below = yGoal
    var above = yGoal
    for (pass in p.targets.indices) {
        var moved = false
        for (t in p.targets) {
            val v = tv(level, sub(t.at.p, head.p))
            if (-v[2] < .15) continue
            val radius = .085 / -v[2] + .025
            if (abs(v[0] / -v[2] - x) > w + radius + .045) continue
            val y = v[1] / -v[2]
            val low = y - h - radius - (if (t.outlined) .06 else .0)
            val high = y + h + radius
            if (below > low && below < high) {
                below = low
                moved = true
            }
            if (above > low && above < high) {
                above = high
                moved = true
            }
        }
        if (!moved) break
    }
    // When two stations block the top and bottom, keep the card on the same side
    // until a vertical gap reopens with room for a small head movement.
    val wasSide = previous.side
    var side = 0
    var scale = size.scale
    val room = maxY - if (wasSide == 0) .0 else .08
    if (w > 0 && below < -room && above > room) {
        var left = edgeX
        var right = edgeX
        for (t in p.targets) {
            val v = tv(level, sub(t.at.p, head.p))
            val depth = -v[2]
            if (depth < .15) continue
            val radius = .085 / depth + .025
            if (abs(v[1] / depth - yGoal) > h + radius + .06) continue
            val gap = max(radius, .065)
            left = min(left, edgeX + v[0] / depth - gap)
            right = min(right, edgeX - v[0] / depth - gap)
        }
        // Fit a wide translation only if it cannot be shown at its usual size.
        val width = 2 * w
        val need = .8 * width
        side =
            when {
                wasSide < 0 && left >= need -> -1
                wasSide > 0 && right >= need -> 1
                max(left, right) < need -> 0
                left > right -> -1
                else -> 1
            }
        if (side != 0) {
            val fit = min(width, if (side < 0) left else right)
            scale *= fit / width
            x = side * (edgeX - fit / 2)
            below = yGoal
            above = yGoal
        }
    }
    val wasAbove = previous.above
    val over =
        when {
            above > maxY -> false
            below < -maxY -> true
            below == above -> p.way == Way.DOWN
            else -> wasAbove && below < -maxY + .09
        }
    val edge = if (over) above else below
    val yStart =
        if (old == null || side != 0 || wasSide != 0 || follow == 1.0 || wasAbove != over) edge
        else old[1] / -old[2]
    val smooth = yStart + follow * (edge - yStart)
    val y =
        (if (above == below) smooth else if (over) max(edge, smooth) else min(edge, smooth))
            .coerceIn(-maxY, maxY)
    val now = Move(level, add(head.p, mv(level, vec(x, y, -1.0)), DEPTH))
    return Placement(
        now,
        scale,
        over,
        side,
    )
}

/** The upper edge of a low card is so far below the middle of the view, as a tangent: 10 degrees. */
private const val UNDER = .17

/** The bar is small, and waits still a little lower: 15 degrees. */
private const val BAR = .268

/** So far up a nod may bring it before it goes down again: 5 degrees. */
private const val NOD = .085

/** Where it is now, as tangents of the view: to the right, up, and how far away. */
private fun Placement.seen(head: Move, axes: DoubleArray) =
    at?.let { tv(axes, sub(it.p, head.p)) }?.let { v -> Triple(v[0] / -v[2], v[1] / -v[2], -v[2]) }

/**
 * The words and buttons of a measurement. They stand low in the view, so that its middle is always free
 * for the station that the user looks for or looks at. They stay still in the room while the head
 * moves a little: the user can read them, and aim at a button. When they are no longer comfortable to
 * see, they come along slowly. They stand beside a station that is known, and a box that is none
 * does not move them.
 */
internal fun placeLow(
    p: Picture,
    dt: Double,
    frame: Level,
    size: CardSize,
    previous: Placement,
    animate: Boolean,
): Placement {
    val level = frame.axes
    val w = size.halfWidth
    val h = size.halfHeight
    val marks =
        p.targets
            .filter { it.outlined }
            .map { tv(level, sub(it.at.p, p.head.p)) }
            .filter { v -> -v[2] > .15 }
    // More room is asked for when it gets a place than later, or a nod beside a station would move it.
    fun free(x: Double, y: Double, more: Double = .0) =
        marks.none { v ->
            val depth = -v[2]
            val radius = .085 / depth + .025 + more
            val dy = v[1] / depth - y
            // The number of the station stands below it.
            abs(v[0] / depth - x) < w + radius && dy < h + radius + .06 && dy > -h - radius
        }
    val low = -max(BAR, UNDER + h)
    val grown = (h - previous.half) * DEPTH
    val card =
        if (previous.half == .0 || grown == .0 || previous.at == null) previous
        else previous.copy(at = previous.at * Move(Move.NONE.r, vec(.0, -grown, .0)), scale = size.scale, half = h)
    val old = card.seen(p.head, level)
    if (old != null && !previous.coming) {
        val (x, y, depth) = old
        val easy =
            depth in .8 * DEPTH..1.3 * DEPTH && abs(x - previous.goalX) < .2 && y < low + NOD && y > low - .16
        if (easy && free(x, y)) return card
    }
    // Under the middle, or else a little lower, or beside a station that is there. Once on its way it goes
    // to its place, not only to the edge of what is comfortable.
    val places =
        listOf(.0 to low, .0 to low - .06) +
            listOf(.25, -.25, .4, -.4).flatMap { listOf(it to low, it to low - .06) }
    val (goalX, goalY) =
        (previous.goalX to previous.goalY).takeIf { previous.coming && it in places && free(it.first, it.second, .04) }
            ?: places.firstOrNull { (x, y) -> free(x, y, .08) }
            ?: places.firstOrNull { (x, y) -> free(x, y) }
            ?: places[1]
    var x = goalX
    var y = goalY
    var depth = DEPTH
    if (old != null && animate && dt < .1) {
        // From behind or from above it comes in at the edge of the view, not through its middle.
        val behind = old.third < .3
        val from = if (behind) (if (old.first * old.third > 0) .75 else -.75) else old.first.coerceIn(-.75, .75)
        val under = if (behind || old.second > low + 2 * NOD) low - .2 else old.second
        val by = soft(dt, .3)
        x = from + (goalX - from) * by
        y = under + (goalY - under) * by
        depth = if (behind) DEPTH else old.third + (DEPTH - old.third) * by
    }
    val near = abs(x - goalX) < .01 && abs(y - goalY) < .01 && abs(depth - DEPTH) < .02
    return Placement(
        Move(level, add(p.head.p, mv(level, vec(x, y, -1.0)), depth)),
        size.scale,
        goalX = goalX,
        goalY = goalY,
        coming = !near,
        half = h,
    )
}

/**
 * The large card after a station is done stays below that station. False: the user has turned away, or it
 * is on another station. Then only the bar is left, for good: a card that opens again with each
 * turn of the head would be in the way of the next station again.
 */
internal fun CardSize.belongs(card: Placement, p: Picture, frame: Level): Boolean {
    val at = card.at ?: return false
    val (x, y, depth) = card.seen(p.head, frame.axes) ?: return false
    // The user may look right at it to press the button.
    return depth > .3 && abs(x) < .32 && y < .12 && y > -.5 && hidesNothing(at, p)
}

/**
 * Whether the large card will have its place below the station that is measured now. This is asked before the
 * card is drawn: one that finds no place is drawn all the same, and gives way to the bar some pictures later.
 */
internal fun largeFits(p: Picture): Boolean {
    val frame = Level(p.head)
    val at = CardSize.HIGHEST.atStation(p, frame, .0) ?: return false
    return CardSize.HIGHEST.belongs(at, p, frame)
}

/** Below the station that the user has just measured and still looks at. Null: they look elsewhere. */
internal fun CardSize.atStation(p: Picture, frame: Level, part: Double = 1.0): Placement? {
    val seen =
        p.targets
            .filter { it.part >= part }
            .map { tv(frame.axes, sub(it.at.p, p.head.p)) }
            .filter { v -> -v[2] > .15 && hypot(v[0], v[1]) < .3 * -v[2] }
    val v = seen.minByOrNull { hypot(it[0], it[1]) / -it[2] } ?: return null
    // Its number stands there too.
    val y = v[1] / -v[2] - .085 / -v[2] - .085 - halfHeight
    if (y - halfHeight < -.6) return null
    val at = Move(frame.axes, add(p.head.p, mv(frame.axes, vec(v[0] / -v[2], y, -1.0)), DEPTH))
    return Placement(at, scale, atStation = true)
}

/** What the panel shows, and so where it belongs. */
internal enum class CardKind {
    /** The known place comes back: near the light that brings it. */
    FOLLOWS,
    /** The words of a measurement, and of the check until the hands have their rings. */
    LOW,
    /** The large card below the station that has just been measured. */
    AT_STATION;

    /** Null: the card at the station has to give way to the bar. */
    fun place(
        p: Picture,
        dt: Double,
        frame: Level,
        size: CardSize,
        previous: Placement,
        folded: Boolean,
        animate: Boolean,
    ): Placement? =
        when {
            // The rings at the hands need the middle and the lower part of the view.
            this == FOLLOWS || p.one && p.devices != null ->
                placeCard(p, dt, frame, size, previous, animate)
            this == LOW -> placeLow(p, dt, frame, size, previous, animate)
            else ->
                (if (previous.atStation) previous else size.atStation(p, frame))?.takeIf {
                    !folded && size.belongs(it, p, frame)
                }
        }
}
