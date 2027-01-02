package io.github.haor.overlap

import android.animation.ValueAnimator
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

/** What the user shall do with the body. The headset starts at [x], [z] and goes to 0, [goal]. */
enum class Motion(internal val x: Float, internal val z: Float, internal val goal: Float) {
    /** Closer to the stations. */
    NEAR(0f, -1.3f, .15f),
    /** To the place in the middle before the two outer stations. */
    MIDDLE(1.6f, -.35f, -.35f),
}

private const val LOOP = 5.4f
/** With no animations: the headset is there, and has looked at both. */
private const val THERE = 4.2f
private const val LONG = 21
private const val WIDE = 23
private const val DEEP = 9
private const val OUTER = 2f
private const val HIGH = 2.4f
private const val BACK = .9f

/**
 * The motion in the room of the window: the headset goes to the light on the floor, and then looks
 * at one outer station after the other. [count] is the number of stations in the room.
 */
@Composable
fun Figure(motion: Motion, count: Int = 2) {
    val time = seconds(motion, THERE, 60)
    val points = remember { Points(WIDE * DEEP + LONG) }
    Canvas(Modifier.padding(bottom = 14.dp).size(248.dp, 136.dp)) {
        val u = size.width / 248
        val t = time.value % LOOP
        val still = !ValueAnimator.areAnimatorsEnabled()
        fun scale(z: Float) = 292 / (7.4f + z) * u
        fun at(x: Float, h: Float, z: Float) =
            Offset(center.x + x * scale(z), 8 * u + (2.62f - h) * scale(z))
        val gone = smooth(.45f, 1.75f, t)
        val shown = if (still) 1f else minOf(smooth(0f, .35f, t), 1 - smooth(LOOP - .4f, LOOP - .05f, t))
        val x = motion.x * (1 - gone)
        val z = motion.z + (motion.goal - motion.z) * gone

        // The place to go to shines until the headset is there. Then a wave runs out from it.
        val calls = (1 - gone) * (.75f + .25f * sin(t * 4.2f))
        val since = t - 1.6f
        val wave = if (still || since < 0) 0f else .8f * (1 - smooth(.5f, 1.3f, since))
        for (j in 0 until DEEP) for (i in 0 until WIDE) {
            val dx = ((i + (j % 2) * .5f) / (WIDE - .5f) - .5f) * 5.6f
            val dz = (j / (DEEP - 1f) - .5f) * 2.7f
            val edge = 1 - smooth(.5f, 1.02f, hypot(dx / 2.9f, dz / 1.5f))
            val far = hypot(dx, dz - motion.goal)
            val ring = (far - since * 1.5f) / .26f
            val lit = (1 - smooth(.34f, .74f, far)) * maxOf(calls, .55f * gone) + wave * exp(-ring * ring)
            val p = at(dx, 0f, dz)
            val size = (1.2f + .75f * lit) * scale(dz) / 42
            points.add(p.x, p.y, size, edge * (.34f + .6f * lit), edge * lit * shown)
        }
        val left = at(-OUTER, HIGH, BACK)
        val right = at(OUTER, HIGH, BACK)
        for (i in 2..LONG - 2) {
            val p = left + (right - left) * (i / LONG.toFloat())
            points.add(p.x, p.y, u, .42f, 0f)
        }
        points.draw(drawContext.canvas.nativeCanvas)

        fun station(x: Float, lit: Float, alpha: Float = 1f) {
            val top = at(x, HIGH, BACK)
            stem(at(x, 0f, BACK), top, 7 * u, (.4f + .35f * lit) * alpha, .65f * u)
            light(top, (4.1f + 1.1f * lit) * u, (.62f + .38f * lit) * alpha, 1.35f * lit)
        }
        // One between the two ends is faint: the user need not look at it.
        if (count > 2) station(0f, 0f, .55f)
        station(-OUTER, smooth(2.05f, 2.45f, t) * shown)
        station(OUTER, smooth(3.5f, 3.9f, t) * shown)

        fun way(station: Float) = atan2(BACK - z, station - x)
        val first = Scan.AHEAD + (way(-OUTER) - Scan.AHEAD) * smooth(1.75f, 2.2f, t)
        val way = first + (way(OUTER) - way(-OUTER)) * smooth(2.95f, 3.65f, t)
        val head = at(x, 1.45f, z)
        cone(head, way, 58 * u, .36f, seeking, shown)
        stem(at(x, 0f, z), head, 6 * u, shown, .65f * u)
        light(head, 4.6f * u, shown, .35f * shown)
    }
}

/**
 * A station as an idea: a soft square of points, and through it the two sweeps with which a real
 * one lights the room. Lost: only its edge is left.
 *
 * The points are two pictures, dark and lit, and only a band of light moves over them: a card that
 * draws a hundred points in each frame takes the time from all that moves in the room.
 */
@Composable
internal fun StationSign(lost: Boolean) {
    val time = seconds(lost, 1.25f, 30)
    Spacer(
        Modifier.padding(bottom = 10.dp).size(150.dp).drawWithCache {
            val u = size.width / 162
            fun points(draw: DrawScope.(Offset, Float) -> Unit) =
                ImageBitmap(size.width.toInt(), size.height.toInt()).also {
                    CanvasDrawScope().draw(this, layoutDirection, Canvas(it), size) {
                        for (i in -5..5) for (j in -5..5) {
                            val d = (abs(i / 5f).pow(5) + abs(j / 5f).pow(5)).pow(.2f)
                            if (d <= 1.1f) draw(center + Offset(i * 14.2f, j * 14.2f) * u, d)
                        }
                    }
                }
            fun rest(far: Float) = if (lost) .2f + .5f * far else .34f + .34f * (1 - far)
            val dark = points { at, d ->
                val far = smooth(.1f, 1.1f, d)
                light(at, (if (lost) 1.2f + 1.9f * far else 3.8f - 2 * far) * u, rest(far))
            }
            if (lost) return@drawWithCache onDrawBehind { drawImage(dark) }
            val lit = points { at, d ->
                val far = smooth(.1f, 1.1f, d)
                light(at, (5.2f - 2 * far) * u, .5f / (1 - rest(far)), .7f * (1 - .6f * far))
            }
            val wide = 71 * u
            val band =
                Brush.horizontalGradient(
                    *Array(17) {
                        val x = it / 8f - 1
                        (x + 1) / 2 to Color.Black.copy(alpha = exp(-(x * 2).pow(2)))
                    },
                    startX = -.76f * wide,
                    endX = .76f * wide,
                )
            val whole = Paint()
            onDrawBehind {
                drawImage(dark)
                val turn = time.value % 5 / 2.5f
                val at = (-1.7f + 3.4f * smooth(0f, 1f, turn % 1)) * wide
                drawContext.canvas.saveLayer(Rect(Offset.Zero, size), whole)
                drawImage(lit)
                rotate(if (turn < 1) 0f else 90f) {
                    translate(center.x + at, center.y) {
                        drawRect(band, -center * 4f, size * 4f, blendMode = BlendMode.DstIn)
                    }
                }
                drawContext.canvas.restore()
            }
        }
    )
}
