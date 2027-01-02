package io.github.haor.overlap

import android.animation.ValueAnimator
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import io.github.haor.overlap.core.Pose
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin
import kotlinx.coroutines.delay

/**
 * Seconds since [key] changed. Read it only while drawing: it changes with each frame, or at most
 * [rate] times in one second.
 */
@Composable
internal fun seconds(key: Any?, still: Float, rate: Int = 200): State<Float> {
    val moves = ValueAnimator.areAnimatorsEnabled()
    // A new key starts at zero in the same picture, or the old time would show for one moment.
    val time = remember(key, moves) { mutableFloatStateOf(if (moves) 0f else still) }
    LaunchedEffect(time, rate) {
        if (!moves) return@LaunchedEffect
        val begun = withFrameNanos { it }
        while (true) {
            // A slow movement must not wake the app for each picture of the display.
            if (rate <= 20) delay(1000L / rate)
            val now = withFrameNanos { (it - begun) * 1e-9f }
            if (now - time.floatValue > .8f / rate) time.floatValue = now
        }
    }
    return time
}

internal fun smooth(a: Float, b: Float, x: Float): Float {
    val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
    return t * t * (3 - 2 * t)
}

/** Fast at the start, and slow where it arrives. */
internal fun arrive(a: Float, b: Float, x: Float) =
    1 - (1 - ((x - a) / (b - a)).coerceIn(0f, 1f)).pow(3)

/** From 0 to 1, and for a moment a little past it. */
internal fun settle(a: Float, b: Float, x: Float): Float {
    val t = ((x - a) / (b - a)).coerceIn(0f, 1f) - 1
    return 1 + 2.2f * t * t * t + 1.2f * t * t
}

/** A point of light. [lit]: how much blue there is around it. */
internal fun DrawScope.light(at: Offset, r: Float, alpha: Float, lit: Float = 0f) {
    if (r <= 0f || alpha < .01f) return
    if (lit > .03f)
        translate(at.x, at.y) {
            scale(r * 4.4f / HALO, Offset.Zero) { drawCircle(halo, HALO, Offset.Zero, .62f * lit) }
        }
    drawCircle(Color.White, r, at, alpha.coerceAtMost(1f))
}

private const val HALO = 100f
private val halo =
    Brush.radialGradient(
        0f to Ink.glow,
        .35f to Ink.glow.copy(alpha = .38f),
        1f to Ink.glow.copy(alpha = 0f),
        center = Offset.Zero,
        radius = HALO,
    )

internal fun DrawScope.words(text: TextLayoutResult, center: Offset, alpha: Float = 1f) =
    drawText(text, topLeft = center - Offset(text.size.width / 2f, text.size.height / 2f), alpha = alpha)

/** How the picture of the room looks, apart from the places in it. */
internal enum class RoomLook {
    /** Nothing is measured: a dashed ring waits for each station. */
    EMPTY,
    /**
     * The app looks for the known place. Nobody knows yet on which side the stations are, so none
     * is drawn. The floor lights up where the user has looked.
     */
    SEARCH,
    MEASURED,
    /** A station was moved: the line is broken. */
    BROKEN,
}

/** The view glides to a new one: a jump would look like another room. */
private class Glide(private var view: View, seen: Float) {
    private var last = System.nanoTime()
    /** The word at the headset stands on its left. */
    var left = false
    /** The last known place of the headset: it fades there when the tracking stops. */
    var body: Pose? = null
    /** How well the headset can be seen. */
    var seen = seen
        private set

    fun to(next: View, clear: Float): View {
        val now = System.nanoTime()
        val k = if (ValueAnimator.areAnimatorsEnabled()) 1 - exp((last - now) * 4e-9) else 1.0
        last = now
        view = view.toward(next, k)
        seen += (clear - seen) * k.toFloat()
        return view
    }
}

/**
 * Where the headset has looked since the search began. When the place is known, the picture of it
 * goes on from here: the view swings to its true direction, and the headset walks to its place.
 */
internal class Scan {
    /** The light that stays on the floor where the view was. */
    val kept = FloatArray(FLOOR)
    /** The user looks at this window at the start: that is the way into the picture. */
    private var front = Double.NaN
    private var last = System.nanoTime()
    var dt = 0f
        private set

    private var searched = false
    /** The view in the picture: 0 to the right, a quarter turn into it. */
    var way = AHEAD
        private set

    /** The headset in the picture. */
    var x = 0f
        private set

    var h = TALL
        private set

    var z = 0f
        private set

    /** True if the picture before this one was a search. */
    fun follows(look: RoomLook): Boolean {
        val before = searched
        searched = look == RoomLook.SEARCH
        if (searched && !before) {
            front = Double.NaN
            kept.fill(0f)
        }
        return before && !searched
    }

    /** How far the picture is lifted, dp, and where that goes. Nobody sees a difference of 2. */
    var lift = Float.NaN
        private set

    private var goal = Float.NaN

    fun raise(to: Float) {
        if (goal.isNaN()) lift = to
        if (goal.isNaN() || abs(to - goal) > 2) goal = to
        lift += (goal - lift) * soft(.3f)
    }

    private fun soft(time: Float) =
        if (time > 0 && ValueAnimator.areAnimatorsEnabled()) 1 - exp(-dt / time) else 1f

    fun step() {
        val now = System.nanoTime()
        dt = ((now - last) * 1e-9f).coerceIn(0f, .1f)
        last = now
    }

    /** The view of a headset that does not know its place in the room yet. */
    fun wayOf(body: Pose): Float {
        val yaw = atan2(body.r[2], body.r[8])
        if (front.isNaN()) front = yaw
        return AHEAD + (yaw - front).toFloat()
    }

    /** The poses come more slowly than the pictures, but the view turns without steps. */
    fun turn(to: Float, time: Float) {
        way += soft(time) * away(to)
    }

    private fun away(to: Float) = atan2(sin(to - way), cos(to - way))

    fun walk(x: Float, h: Float, z: Float, time: Float) {
        val k = soft(time)
        this.x += (x - this.x) * k
        this.h += (h - this.h) * k
        this.z += (z - this.z) * k
    }

    /** How much of the view falls on a point in the direction [at]. */
    fun view(at: Float) = (1.2f - abs(away(at)) / .4f).coerceIn(0f, 1f)

    companion object {
        const val AHEAD = 1.5708f
        const val TALL = 1.5f
    }
}

/** The view of the headset, and how it looks while it searches: blue, and brighter. */
private const val BEAM = 100f
private val gaze = beam(Color.White.copy(alpha = .34f))
internal val seeking = beam(Color(0xFFBECAFF).copy(alpha = .75f))

private fun beam(color: Color) =
    Brush.radialGradient(
        listOf(color, color.copy(alpha = 0f)),
        center = Offset.Zero,
        radius = BEAM,
    )

/** The line from a point down to the floor. */
private val fall =
    Brush.verticalGradient(
        listOf(Color.White.copy(alpha = .6f), Color.White.copy(alpha = .12f)),
        0f,
        BEAM,
    )

/** The line from a light down to the floor, with a point at its foot. [u] tells how strong it is. */
internal fun DrawScope.stem(
    ground: Offset,
    top: Offset,
    gap: Float,
    alpha: Float,
    u: Float,
    grown: Float = 1f,
) {
    if (ground.y - top.y < 2 * gap || grown <= 0) return
    val from = top + Offset(0f, gap)
    val foot = from + (ground - from) * grown
    translate(from.x - .75f * u, from.y) {
        scale(1.5f * u, (foot.y - from.y) / BEAM, Offset.Zero) {
            drawRect(fall, Offset.Zero, Size(1f, BEAM), alpha)
        }
    }
    if (grown >= 1) drawCircle(Color.White, 2.6f * u, foot, .6f * alpha)
}

/** The view of a headset. It lies flat, like the floor. [half] of its angle is on each side of [way]. */
internal fun DrawScope.cone(at: Offset, way: Float, reach: Float, half: Float, brush: Brush, alpha: Float) {
    if (alpha <= 0) return
    translate(at.x, at.y) {
        scale(reach / BEAM, .5f * reach / BEAM, Offset.Zero) {
            drawArc(
                brush,
                Math.toDegrees(-(way + half).toDouble()).toFloat(),
                Math.toDegrees(2.0 * half).toFloat(),
                true,
                Offset(-BEAM, -BEAM),
                Size(2 * BEAM, 2 * BEAM),
                alpha,
            )
        }
    }
}

private val two = listOf(Spot(-1.42f, 2.62f, .75f), Spot(1.5f, 2.5f, -.15f))

/** All pictures without a measured place have one lift, that of two rings. */
private val waits = lifted(two.minOf { onScreen(it).y } - RING)

/**
 * Before SteamVR has told how many stations there are, the picture shows what to do and no number:
 * the view goes to one place on the walls after the other, and a station lights up there. Only one
 * is there at a time.
 */
private val sights =
    listOf(Spot(-1.42f, 2.6f, .75f), Spot(1.3f, 2.5f, .9f), Spot(-.35f, 2.7f, 1.3f), Spot(1.6f, 2.45f, -.1f))
private const val SIGHT = 3.6f

/** The rings that wait. A list of the PC tells how many there are, but not where. */
private fun waiting(count: Int): List<Spot> {
    if (count <= 2) return two.take(count)
    fun around(turn: Int) =
        List(count) {
            val at = (it + turn / 12f) / count * TURN
            Spot(1.5f * cos(at), 2.55f, .9f * sin(at))
        }
    // None stands in line with another one, or with the headset and its name.
    return (0 until 12).map(::around).maxBy { all ->
        val x = all.map { onScreen(it).x } + 38f
        x.indices.minOf { i -> (0 until i).minOfOrNull { abs(x[i] - x[it]) } ?: 300f }
    }
}

private const val TURN = 6.2831855f

private const val COLUMNS = 23
private const val ROWS = 12
private const val FLOOR = ROWS * COLUMNS
/** So long the good news stands before the usual page comes: two lines can be read, s. */
internal const val NEWS = 3f
/** The names and the distance come into the picture of the room this long after the good news, s. */
private const val NAMED = 1.45f

/** The room of the user as points of light: the floor, the stations, the headset. */
@Composable
internal fun RoomView(places: List<Station>, look: RoomLook, modifier: Modifier) {
    val track = Hub.track
    fun latest(): Pose? {
        val last = track.last
        return if (bootTime() - last < 1) track.at(last - .013) else null
    }
    val plan =
        remember(places, Hub.floor) {
            if (places.isEmpty()) null else Plan(places.map { it.at.p }, Hub.floor, latest()?.p)
        }
    val searching = look == RoomLook.SEARCH
    val scan = remember { Scan() }
    // While the app looks for the known room, its floor lies already where it will lie then.
    val known = remember(searching) { if (searching) Hub.knownPlan() else null }
    // The known place has just come back: the picture goes on from the search.
    val follows = remember(look) { scan.follows(look) }
    val floor = remember { Points(FLOOR + 2 * Line.MORE) }
    // A saved sweep in a previous tracking frame has a count but no current positions.
    val listSize = if (places.isEmpty() && Hub.locked > 0) Hub.locked else Link.session.guide.size
    val empty = remember(listSize) { waiting(listSize) }
    val glide = remember(plan) { plan?.let { Glide(it.view, if (follows) 1f else 0f) } }
    // Before the end of a measurement, a place can come from the list alone.
    val listed = Hub.found != null
    val head by
        produceState(remember(track) { latest() }, track) {
            while (true) {
                delay(50)
                value = latest()
            }
        }
    // The networks need the GPU while the app searches.
    val time = seconds(look to places.size, 3f, if (searching) 40 else 200)
    val measurer = rememberTextMeasurer()
    val me = measurer.measure(stringResource(R.string.window_head), Type.foot.copy(Ink.soft))
    val distance =
        plan?.takeIf { it.pair != null }?.let {
            measurer.measure(stringResource(R.string.window_distance, it.meters), Type.row)
        }
    Canvas(modifier) {
        val t = time.value
        val u = 1.dp.toPx()
        val yaw = SWAY * sin(t * .42f)
        val cos = cos(yaw)
        val sin = sin(yaw)
        scan.step()
        scan.raise((plan ?: known)?.lift ?: waits)
        val horizon = (HORIZON - scan.lift) * u
        fun at(x: Float, h: Float, z: Float): Offset {
            val k = 640 / (5.9f + x * sin + z * cos) * u
            return Offset(center.x + (x * cos - z * sin) * k, horizon + (2.15f - h) * k)
        }
        fun at(p: Spot, h: Float = p.h) = at(p.x, h, p.z)
        val broken = look == RoomLook.BROKEN
        head?.let {
            plan?.follow(it.p)
            glide?.body = it
        }
        val body = glide?.body
        // Somebody who walks out of the picture stays at its edge, and gets faint. Nobody is drawn
        // while the place of the headset is not known.
        val clear = head?.let { if (plan?.inside(it.p) == true) 1f else .4f } ?: 0f
        val view = plan?.let { glide?.to(it.view, clear) }
        val near = if (plan == null) 1f else glide?.seen ?: 0f
        // One station that is looked at, before anybody knows how many there are.
        val alone = plan == null && !searching && !follows && empty.isEmpty()
        val sight = sights[(t / SIGHT).toInt() % sights.size]
        val since = t % SIGHT
        val there = if (alone) smooth(.5f, .9f, since) * (1 - smooth(SIGHT - .5f, SIGHT, since)) else 1f
        val place = if (plan == null || view == null || body == null) null else plan.spot(body.p, view)
        val calm = if (follows && t < 2) .14f else 0f
        if (place != null)
            scan.walk(place.x.coerceIn(-1.7f, 1.7f), place.h, place.z.coerceIn(-1.4f, 1.4f), calm)
        else if (searching || follows) scan.walk(0f, Scan.TALL, 0f, calm)
        else scan.walk(.12f, Scan.TALL, -.35f, calm)
        val way =
            if (alone) atan2(sight.z - scan.z, sight.x - scan.x)
            else if (searching) head?.let(scan::wayOf) ?: scan.way
            else body?.let { plan?.way(it.r[2], it.r[8]) } ?: Scan.AHEAD
        scan.turn(way, if (searching) .06f else if (alone) .22f else calm)
        // What is left of the search, and how much of the usual page is there.
        val search = if (searching) 1f else if (follows) 1 - smooth(0f, .5f, t) else 0f
        val usual = if (searching) 0f else if (follows) smooth(0f, .8f, t) else 1f
        val named = near * if (searching) 0f else if (follows) smooth(NAMED, NAMED + .4f, t) else 1f
        // A wave of light runs out from the feet of the user. The good news sends a faster one.
        val news = follows && t < 4
        val beat = if (broken) 9f else t % 4
        val front = if (news) 3 * arrive(0f, .7f, t) else beat * .95f
        val strong = if (searching) 0f else if (news) 1 - smooth(.5f, .9f, t) else smooth(0f, .4f, beat)
        for (j in 0 until ROWS) for (i in 0 until COLUMNS) {
            val x = ((i + (j % 2) * .5f) / (COLUMNS - .5f) - .5f) * 3.9f
            val z = (j / (ROWS - 1f) - .5f) * 3
            val far = hypot(x - scan.x, z - scan.z)
            val edge = 1 - smooth(.55f, 1.05f, hypot(x / 2.05f, z / 1.65f))
            val n = j * COLUMNS + i
            var beam = 0f
            if (search > 0) {
                val seen = scan.view(atan2(z - scan.z, x - scan.x)) * (far * 1.6f).coerceAtMost(1f)
                if (searching && seen > scan.kept[n])
                    scan.kept[n] = minOf(seen, scan.kept[n] + 5 * scan.dt)
                // Light runs out along the view, so that a still head does not look like a stop.
                val run = (far - t % 1.5f * 1.7f) / .35f
                beam = seen * search * (.8f + .35f * exp(-run * run))
            }
            val wide = (far - front) / .3f
            val wave = if (strong > 0) exp(-wide * wide) * strong else 0f
            val kept = scan.kept[n]
            val rest = .2f + .5f * kept
            val k = 640 / (5.9f + x * sin + z * cos) * u
            floor.add(
                center.x + (x * cos - z * sin) * k,
                horizon + 2.15f * k,
                (2 + .5f * kept * (1 - usual) + 1.7f * beam + (if (news) 1.5f else .9f) * wave) * k / 108.5f,
                edge * (rest + (.5f - rest) * usual + .5f * beam + .45f * wave),
                edge * (1.2f * beam + .8f * wave),
            )
        }
        val stations =
            if (searching) emptyList()
            else if (alone) listOf(sight)
            else if (plan == null || view == null) empty
            else places.map { plan.spot(it.at.p, view) }
        val dot = at(scan.x, scan.h, scan.z)
        // The word goes to the other side of the headset where it would touch a station.
        val far = 20 * u + me.size.width / 2f
        fun taken(x: Float): Int {
            if (abs(x - center.x) + me.size.width / 2f > center.x) return 3
            if (plan == null) return 0
            return stations.maxOfOrNull {
                val top = at(it)
                when {
                    abs(top.x - x) >= me.size.width / 2f + 16 * u || dot.y <= top.y - 26 * u -> 0
                    dot.y < top.y + 26 * u -> 2
                    // Its line down to the floor counts too, but hides less of the word.
                    dot.y < at(it, 0f).y + 14 * u -> 1
                    else -> 0
                }
            } ?: 0
        }
        val side = if (glide?.left == true) -far else far
        if (glide != null && taken(dot.x + side) > taken(dot.x - side)) glide.left = !glide.left
        val name = dot + Offset(side, 2 * u)
        fun late(i: Int) = plan?.late?.get(i) ?: 0f
        fun begins(i: Int) = .1f + .22f * late(i)
        fun known(i: Int) =
            look == RoomLook.MEASURED && plan != null && (!listed || places[i].seen > 0)
        fun filled(i: Int) =
            if (alone) smooth(1.2f, 1.9f, since)
            else if (!known(i)) 0f
            else if (follows) smooth(begins(i), begins(i) + .17f, t)
            else smooth(.2f + late(i) * .25f, .7f + late(i) * .25f, t)
        if (plan != null && look != RoomLook.EMPTY) for (line in plan.lines) {
            val a = at(stations[line.a])
            val b = at(stations[line.b])
            // As on the PC: the way to a station that is not measured is only a hint.
            val sure = if (broken || known(line.a) && known(line.b)) 1f else .4f
            // The line stops outside an empty ring.
            fun outside(p: Offset, ring: Offset, i: Int) =
                maxOf(filled(i), smooth(13 * u, 18 * u, (p - ring).getDistance()))
            for (i in 1..line.late.size) {
                val k = i / (line.late.size + 1f)
                val s = line.late[i - 1]
                // The user has waited for the known place: its line comes at once.
                val run = smooth(.45f, .95f, t)
                val on =
                    if (!follows) smooth(s * .8f + .5f, s * .8f + 1, t) else if (s < run) 1f else 0f
                val far = (s - (t - 1.8f) / 1.5f) / .1f
                val tip = (s - run) / .08f
                val pulse =
                    if (broken) 0f
                    else if (follows && run < 1) 3 * exp(-tip * tip)
                    else exp(-far * far)
                val whole = if (broken) smooth(.12f, .3f, abs(k - .5f)) else 1f
                val loose = Offset(0f, 26 * u * (1 - whole) * sin(i * 2.4f))
                val point = a + (b - a) * k + loose
                // The line goes behind the word.
                val under =
                    abs(point.x - name.x) < me.size.width / 2f + 5 * u &&
                        abs(point.y - name.y) < me.size.height / 2f
                val open =
                    outside(point, a, line.a) *
                        outside(point, b, line.b) *
                        if (under) 1 - named else 1f
                val alpha = (if (broken) .25f + .4f * whole else .85f) * open * sure
                val lit = if (broken) 0f else (.35f + .6f * pulse).coerceAtMost(1.4f)
                floor.add(point.x, point.y, 1.9f * u * on * (1 + .4f * pulse), alpha * on, lit * open * sure)
            }
            if (distance != null && view != null && !broken)
                words(
                    distance,
                    a + (b - a) * view.part + Offset(view.dx, view.dy) * u,
                    if (follows) smooth(NAMED, NAMED + .4f, t) else smooth(.9f, 1.5f, t),
                )
        }
        floor.draw(drawContext.canvas.nativeCanvas)
        stations.forEachIndexed { i, p ->
            // One after the other they drop into their true directions.
            val begin = begins(i)
            if (follows && t < begin) return@forEachIndexed
            val drop = if (follows) arrive(begin, begin + .42f, t) else 1f
            val dot = at(p) - Offset(0f, 80 * u * (1 - drop))
            val on = filled(i)
            stem(
                at(p, 0f),
                dot,
                16 * u,
                (.35f + .65f * on) * there,
                u,
                if (follows) arrive(begin + .1f, begin + .5f, t) else 1f,
            )
            if (on < 1 && !(follows && known(i)))
                drawCircle(
                    if (broken) Ink.bad else Color.White,
                    RING * u,
                    dot,
                    (1 - on) * (.8f + .2f * sin(t * 2.2f - i * 1.4f)) * there,
                    Stroke(2 * u, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.2f * u, 4.18f * u))),
                )
            val grown = if (follows) settle(begin, begin + .42f, t) else 1f
            if (on > 0) light(dot, LIGHT * u * grown, on * there, 1.3f * on * there)
        }
        val reach = (78 + 30 * search) * u
        val half = .48f - .13f * search
        cone(dot, scan.way, reach, half, gaze, near * (1 - search))
        cone(dot, scan.way, reach, half, seeking, near * search)
        stem(at(scan.x, 0f, scan.z), dot, 10 * u, near, u)
        light(dot, 7.5f * u, near, .45f * search)
        if (named > 0) words(me, name, named)
    }
}

/**
 * The headset and the PC, and between them the light that asks to go over. It is as high as it
 * looks, from the upper edge of the two lights to the foot of their names.
 */
@Composable
internal fun LinkView(modifier: Modifier) {
    val time = seconds(Unit, 1.5f)
    val measurer = rememberTextMeasurer()
    val names =
        listOf(R.string.window_head, R.string.window_pc).map {
            measurer.measure(stringResource(it), Type.foot.copy(Ink.soft))
        }
    val foot = names.maxOf { it.firstBaseline - it.size.height / 2f } + inkOf(Type.foot).last
    val high = (END + NAME).dp + with(LocalDensity.current) { foot.toDp() }
    Canvas(modifier.height(high)) {
        val t = time.value
        val u = 1.dp.toPx()
        val a = Offset(center.x - 156 * u, END * u)
        val b = Offset(center.x + 156 * u, END * u)
        for (i in 0..26) {
            val k = i / 26f
            val far = (k - (t % 1.9f) / 1.5f + .1f) / .16f
            val go = exp(-far * far)
            light(a + (b - a) * (.096f + .808f * k), (2.1f + 1.3f * go) * u, .4f + .55f * go, .8f * go)
        }
        listOf(a, b).forEachIndexed { i, p ->
            light(p, END * u, 1f, 1f)
            words(names[i], p + Offset(0f, NAME * u))
        }
    }
}

/** How large the light at each end is, and how far below it the name stands, dp. */
private const val END = 8.5f
private const val NAME = 40f
