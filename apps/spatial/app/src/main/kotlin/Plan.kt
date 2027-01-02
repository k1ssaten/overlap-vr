package io.github.haor.overlap

import io.github.haor.overlap.core.Circuit
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.sub
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin

/** A place in the picture of the room: x to the right, h above the floor, z away from the viewer. */
internal class Spot(val x: Float, val h: Float, val z: Float)

/** Half the width of the distance, dp. */
private const val WORDS = 62f

/** On the screen, dp: x from the middle, y down from the horizon. */
internal class Dot(val x: Float, val y: Float) {
    fun to(o: Dot) = hypot(x - o.x, y - o.y)

    /** From this point to the words around [c]. */
    fun toWords(c: Dot, wide: Float = WORDS, high: Float = 13f) =
        hypot(max(0f, abs(x - c.x) - wide), max(0f, abs(y - c.y) - high))
}

/** The picture swings slowly to both sides by so much, rad. */
internal const val SWAY = .1f

/** The lines from a to b and from c to d cross, a common end does not count. */
internal fun cross(a: Dot, b: Dot, c: Dot, d: Dot): Boolean {
    fun side(p: Dot, q: Dot, r: Dot) = (q.x - p.x) * (r.y - p.y) - (q.y - p.y) * (r.x - p.x)
    return side(a, b, c) * side(a, b, d) < 0 && side(c, d, a) * side(c, d, b) < 0
}

internal fun depth(p: Spot, sway: Float) = 5.9f + p.x * sin(sway) + p.z * cos(sway)

internal fun onScreen(p: Spot, h: Float = p.h, sway: Float = 0f): Dot {
    val k = 640 / depth(p, sway)
    return Dot((p.x * cos(sway) - p.z * sin(sway)) * k, (2.15f - h) * k)
}

/** Half the height of the picture, dp, and where its horizon is before it is lifted. */
internal const val HALF = 260f
internal const val HORIZON = .304f * 520

/** The near edge of the floor, dp below the horizon. The points after it have almost no light. */
internal const val GROUND = 305f

/** How far a picture goes up, dp, so that there is as much room above its [top] as below its floor. */
internal fun lifted(top: Float) = HORIZON + (top + GROUND) / 2 - HALF

/** How large the light of a station is, and the ring that waits for one, dp. */
internal const val LIGHT = 9.5f
internal const val RING = 12f

/** What the picture shows: its middle and scale, and the words at [part] of the line, moved by [dx], [dy]. */
internal class View(
    val x: Double,
    val z: Double,
    val scale: Double,
    val part: Float = .5f,
    val dx: Float = 0f,
    val dy: Float = 0f,
) {
    fun toward(o: View, k: Double) =
        View(
            x + (o.x - x) * k,
            z + (o.z - z) * k,
            scale + (o.scale - scale) * k,
            part + (o.part - part) * k.toFloat(),
            dx + (o.dx - dx) * k.toFloat(),
            dy + (o.dy - dy) * k.toFloat(),
        )
}

/** The light between two stations that are neighbours. late: when it comes to each point, 0 to 1. */
internal class Line(val a: Int, val b: Int, val late: FloatArray) {
    companion object {
        /** So many points are between two stations, and at most about so many on the way past more. */
        const val TWO = 30
        const val MORE = 90
        /** The space between two points on the way past more stations, dp. */
        const val SPACE = 7f
    }
}

/**
 * How the measured places come into the picture: all with one scale, seen from the side of the user,
 * from where the stations do not hide each other. Only places in the headset frame belong here. The
 * PC layout has its own origin.
 */
internal class Plan(
    private val points: List<DoubleArray>,
    private val known: Double,
    head: DoubleArray?,
) {
    private val pairs = points.indices.flatMap { i -> (i + 1..points.lastIndex).map { i to it } }
    /** Two stations have their distance at the line. Around more of them it would belong to none. */
    val pair = pairs.singleOrNull()
    val meters = pair?.let { (a, b) -> long(a, b) } ?: .0
    private val circuit = Circuit(points)
    private val far = circuit.spread { it == 0 }
    private val end = max(1e-6, circuit.end(far))
    /** When the light that leaves the first station to both sides comes to each of them, 0 to 1. */
    val late = FloatArray(points.size) { (far[it] / end).toFloat() }
    /** The views to choose from. They begin at the longest side, so a room that is found turned has the same ones. */
    private val yaws =
        (pairs.maxByOrNull { (a, b) -> hypot(points[a][0] - points[b][0], points[a][2] - points[b][2]) } ?: (0 to 0))
            .let { (a, b) -> atan2(points[a][2] - points[b][2], points[a][0] - points[b][0]) }
            .let { first -> List(72) { first + it * PI / 36 } }
    private var floor = under(head)
    private var level = level(head)
    /** Chosen again once, when the place of the user comes later than the stations. */
    private var met = head != null
    private var yaw = choose(head)
    var view = lettered(fit(yaw, points), head)
        private set

    /** The same way past the stations as in the room and on the PC. */
    var lines = dotted()
        private set

    /** A side that goes into the depth is short on the screen: it gets fewer points, not a solid line. */
    private fun dotted(): List<Line> {
        val dots = points.map { onScreen(spot(it)) }
        val whole = circuit.sides.sumOf { (a, b) -> dots[a].to(dots[b]).toDouble() }.toFloat()
        val space = max(Line.SPACE, whole / Line.MORE)
        return circuit.sides.map { (a, b) ->
            val long = long(a, b)
            val count = if (pair != null) Line.TWO else (dots[a].to(dots[b]) / space).toInt()
            val times =
                FloatArray(count) {
                    val at = (it + 1) * long / (count + 1)
                    (min(far[a] + at, far[b] + long - at) / end).toFloat()
                }
            Line(a, b, times)
        }
    }

    /**
     * How far the picture goes up, dp, to stand in the middle of its page. The user does not count: the
     * floor lies still while they walk, and also from the search to the page after it. A room has the
     * same lift however the headset finds it turned. No search follows on one station alone: there the
     * first place of the user counts, because the picture is wider the farther they are away.
     */
    val lift
        get() = lifted(level)

    /** The usual top of the picture, dp below the horizon. */
    private fun level(head: DoubleArray?): Float {
        if (points.size == 1) return choose(head).let { top(if (head == null) fit(it, points) else around(it, head), it) }
        if (points.size == 2) {
            // Where the words stand depends on the user.
            return choose(null).let { top(lettered(fit(it, points), someone(), it), it) }
        }
        // The mean of the views that are good for somebody there.
        val someone = someone()
        val weights = yaws.map { (good(it) * seen(it, someone)).pow(12) }
        return (yaws.indices.sumOf { weights[it] * top(fit(yaws[it], points), yaws[it]) } / weights.sum()).toFloat()
    }

    /** Most users stand somewhere between the stations. */
    private fun someone() = DoubleArray(3) { k -> points.sumOf { it[k] } / points.size }.also { it[1] = floor + 1.6 }

    /** The upper edge of the lights, and of the words between two of them. */
    private fun top(v: View, yaw: Double): Float {
        val dots = points.map { onScreen(spot(it, v, yaw)) }
        val light = dots.minOf { it.y } - LIGHT
        val (a, b) = pair ?: return light
        return min(light, dots[a].y + (dots[b].y - dots[a].y) * v.part + v.dy - 8.5f)
    }

    private fun long(a: Int, b: Int) = norm(sub(points[a], points[b]))

    /** Until a room has told the floor, the head is the better measure: a station can stand low. */
    private fun under(head: DoubleArray?): Double {
        val lowest = points.minOf { it[1] }
        return when {
            known.isFinite() -> known
            head != null -> min(head[1] - 1.5, lowest)
            else -> lowest - 2.2
        }
    }

    private fun choose(head: DoubleArray?): Double {
        fun behind(yaw: Double) = head != null && spot(head, fit(yaw, points), yaw).z > .3f
        /** How far the user stands from the line of sight to the nearest station, dp. */
        fun clear(yaw: Double): Float {
            if (head == null) return 0f
            val v = around(yaw, head)
            fun across(p: DoubleArray) = onScreen(spot(p, v, yaw)).x
            return points.minOf { abs(across(it) - across(head)) }
        }
        if (points.size == 1) {
            val way = head?.let { sub(points[0], it) }?.takeIf { hypot(it[0], it[2]) > .5 }
            return (if (way == null) .0 else atan2(way[0], -way[2])) + .5
        }
        if (points.size == 2) {
            val span = sub(points[1], points[0])
            // A slight turn shows depth. The user must not stand in line with a station.
            val turns = listOf(.28, -.28, .45, -.45, .14, -.14)
            val views =
                turns
                    .map { atan2(span[2], span[0]) + it }
                    .map { if (behind(it)) it + PI else it }
            return views.firstOrNull { clear(it) > 70 } ?: views.maxBy(::clear)
        }
        return yaws.maxBy { yaw ->
            // The user comes first. Of the views that show them well, one that is as high as [lift] counts on.
            val even = max(.02f, 1 - abs(top(fit(yaw, points), yaw) - level) / 40)
            good(yaw) * even * seen(yaw, head ?: someone()) * if (behind(yaw)) .85 else 1.0
        }
    }

    /** How well this view shows a room with three or more stations. */
    private fun good(yaw: Double): Double {
        val v = fit(yaw, points)
        val dots = points.map { onScreen(spot(it, v, yaw)) }
        val apart = pairs.minOf { (a, b) -> dots[a].to(dots[b]) }
        val beside = pairs.minOf { (a, b) -> abs(dots[a].x - dots[b].x) }
        val plain = if (crossed(v, yaw)) .001f else 1f
        return v.scale * min(1f, apart / 90) * min(1f, .5f + beside / 90) * plain
    }

    /** The headset, its line to the floor and its name keep away from each station. 1: there is room enough. */
    private fun seen(yaw: Double, head: DoubleArray): Double {
        val v = around(yaw, head)
        val me = onScreen(spot(head, v, yaw))
        val dots = points.map { onScreen(spot(it, v, yaw)) }
        val name =
            floatArrayOf(-1f, 1f).maxOf { side ->
                val c = Dot(me.x + side * (20 + NAME), me.y + 2)
                dots.minOf { it.toWords(c, NAME) }
            }
        val room = minOf(dots.minOf { it.to(me) } / 90, dots.minOf { abs(it.x - me.x) } / 70, name / 50)
        return min(1f, room).toDouble().pow(2)
    }

    /** From above no two sides cross. High and low stations in turn can still look crossed from here. */
    private fun crossed(v: View, yaw: Double) =
        floatArrayOf(-SWAY, 0f, SWAY).any { sway ->
            val dots = points.map { p -> spot(p, v, yaw).let { onScreen(it, sway = sway) } }
            circuit.sides.indices.any { i ->
                (0 until i).any { j ->
                    val (a, b) = circuit.sides[i]
                    val (c, d) = circuit.sides[j]
                    a != c && a != d && b != c && b != d && cross(dots[a], dots[b], dots[c], dots[d])
                }
            }
        }

    /** The picture gets wider for a user who stands away from the stations, but not without end. */
    private fun around(yaw: Double, head: DoubleArray): View {
        val own = fit(yaw, points)
        if (inside(spot(head, own, yaw))) return own
        val wide = fit(yaw, points + head)
        return if (wide.scale > own.scale * .45) wide else own
    }

    private fun fit(yaw: Double, all: List<DoubleArray>): View {
        val x = all.map { it[0] * cos(yaw) + it[2] * sin(yaw) }
        val z = all.map { it[0] * sin(yaw) - it[2] * cos(yaw) }
        val mx = (x.min() + x.max()) / 2
        val mz = (z.min() + z.max()) / 2
        val scale =
            minOf(
                1.2,
                1.5 / max(.1, x.max() - mx),
                1.2 / max(.1, z.max() - mz),
                2.9 / max(.1, all.maxOf { it[1] } - floor),
            )
        return View(mx * cos(yaw) + mz * sin(yaw), mx * sin(yaw) - mz * cos(yaw), scale)
    }

    /** The words stand at the line, where they hide no station and not the user. */
    private fun lettered(v: View, head: DoubleArray?, yaw: Double = this.yaw, keep: Boolean = false): View {
        val (a, b) = pair ?: return v
        val me = head?.let { onScreen(spot(it, v, yaw)) }
        val dots = points.map { onScreen(spot(it, v, yaw)) }
        val feet = points.map { onScreen(spot(it, v, yaw), 0f) }
        val dx = dots[b].x - dots[a].x
        val dy = dots[b].y - dots[a].y
        fun words(part: Float, x: Float, y: Float) = View(v.x, v.z, v.scale, part, x, y)
        val choices =
            if (abs(dx) < 90 || abs(dy) > 1.5f * abs(dx))
                listOf(76f, -76f, 116f, -116f).flatMap { off ->
                    listOf(.5f, .25f, .75f).map { words(it, off, 0f) }
                }
            else
                listOf(-28, 28, -56, 56).flatMap { off ->
                    listOf(.5f, .36f, .64f, .24f, .76f).map {
                        words(it, 0f, off + off.sign * abs(dy / dx) * WORDS)
                    }
                }
        fun free(w: View): Float {
            val c = Dot(dots[a].x + dx * w.part + w.dx, dots[a].y + dy * w.part + w.dy)
            val stations =
                points.indices.minOf {
                    val stem = Dot(dots[it].x, c.y.coerceIn(dots[it].y, max(dots[it].y, feet[it].y)))
                    min(dots[it].toWords(c) - 14, stem.toWords(c) - 3)
                }
            val line =
                (0..30).minOf {
                    Dot(dots[a].x + dx * it / 30, dots[a].y + dy * it / 30).toWords(c)
                }
            val edge = 248 - WORDS - abs(c.x)
            // The headset has a word too, on one side of it or the other. A station counts more.
            return minOf(min(edge, line - 4), stations, (me?.toWords(c, WORDS + 58, 13f + 14) ?: 99f) + min(0f, stations))
        }
        if (keep && free(v) > 0) return v
        return choices.firstOrNull { free(it) >= 4 } ?: choices.maxBy(::free)
    }

    /** The words step aside for the user, but stay where they are as long as they can. */
    fun follow(head: DoubleArray) {
        val turned = !met
        if (turned) {
            met = true
            floor = under(head)
            level = level(head)
            yaw = choose(head)
        }
        val v = around(yaw, head)
        val same = View(v.x, v.z, v.scale, view.part, view.dx, view.dy)
        view = lettered(same, head, keep = true)
        if (turned) lines = dotted()
    }

    private fun inside(s: Spot) = abs(s.x) < 1.7f && abs(s.z) < 1.4f

    fun inside(p: DoubleArray) = inside(spot(p))

    fun spot(p: DoubleArray, v: View = view) = spot(p, v, yaw)

    private fun spot(p: DoubleArray, v: View, yaw: Double): Spot {
        val a = p[0] - v.x
        val b = p[2] - v.z
        return Spot(
            ((a * cos(yaw) + b * sin(yaw)) * v.scale).toFloat(),
            ((p[1] - floor) * v.scale).toFloat().coerceIn(0f, 3.1f),
            ((a * sin(yaw) - b * cos(yaw)) * v.scale).toFloat(),
        )
    }

    /** Where the front of a pose with the back axis ([x], [z]) points in the picture. */
    fun way(x: Double, z: Double) =
        atan2(z * cos(yaw) - x * sin(yaw), -x * cos(yaw) - z * sin(yaw)).toFloat()
}

/** Half the width of the word at the headset, dp. */
private const val NAME = 26f
