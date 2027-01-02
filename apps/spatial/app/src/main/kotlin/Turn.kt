package io.github.haor.overlap

import android.animation.ValueAnimator
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.zIndex
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The way between two pages: the first page is level 0, the settings are 1, a page of the settings
 * is 2. One page fades, then the other one comes, and nothing moves. One number tells how far the way
 * is, and the light of each page follows from it alone. So a way that turns back early runs backwards
 * from where it is.
 */
internal object Turn {
    private const val IN = 200
    private const val OUT = 160

    /** The old words go first, as everywhere in the window: never do two pages show at once. */
    fun light(away: Float) = (1 - 2 * abs(away)).coerceAtLeast(0f)

    /** A page stays until the way from it ends: nothing is built again if the user turns back. */
    fun holds(level: Int, goal: Int, at: Float) = level == goal || abs(level - at) < 1

    /** How long the way takes, ms. 0: the new page is there at once, also when it is two levels away. */
    fun time(at: Float, goal: Int, moves: Boolean): Int {
        val far = abs(goal - at)
        return if (!moves || far >= 2) 0 else ((if (goal > at) IN else OUT) * far).roundToInt()
    }
}

/** On the way to the page at level [goal]. Read the place only while drawing: it changes with each frame. */
@Stable
internal class Way(val goal: Int, private val at: () -> Float) {
    fun away(level: Int) = level - at()

    fun holds(level: Int) = Turn.holds(level, goal, at())

    /** For what looks the same at [level] and at all levels below it. */
    fun upTo(level: Int) = Way(minOf(goal, level)) { minOf(at(), level.toFloat()) }
}

@Composable
internal fun wayTo(goal: Int): Way {
    val at = remember { mutableFloatStateOf(goal.toFloat()) }
    val time =
        remember(goal) {
            val moves = ValueAnimator.areAnimatorsEnabled()
            val time = Snapshot.withoutReadObservation { Turn.time(at.floatValue, goal, moves) }
            if (time == 0) at.floatValue = goal.toFloat()
            time
        }
    LaunchedEffect(goal) {
        if (time > 0)
            animate(at.floatValue, goal.toFloat(), animationSpec = tween(time)) { now, _ ->
                at.floatValue = now
            }
    }
    return remember(goal) { Way(goal) { at.floatValue } }
}

/** Nobody can press a page that goes. */
private val going =
    Modifier.clearAndSetSemantics {}
        .pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        }

/**
 * One of the pages, or a part of one. Only its layer fades: nothing in it is measured or drawn again.
 * The page where the user is now lies on top, or the one that goes would catch its presses.
 */
@Composable
internal fun Leaf(
    way: Way,
    level: Int,
    modifier: Modifier = Modifier,
    page: @Composable BoxScope.() -> Unit,
) {
    val here by remember(way, level) { derivedStateOf { way.holds(level) } }
    if (!here) return
    Box(
        modifier.then(if (level == way.goal) Modifier.zIndex(1f) else going).graphicsLayer {
            alpha = Turn.light(way.away(level))
        },
        content = page,
    )
}

/** A page leaves with the words that it had. */
@Composable
internal fun <T : Any> kept(now: T?): T? {
    val last = remember { mutableListOf<T>() }
    if (now != null) {
        last.clear()
        last += now
    }
    return last.firstOrNull()
}
