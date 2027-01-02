package io.github.haor.overlap

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp

/** The words of the page stay in the middle, and go up only if they would touch the corner. */
internal fun above(corner: Int) = Alignment { size, space, _ ->
    val middle = (space.height - size.height) / 2
    IntOffset(0, minOf(middle, space.height - corner - size.height).coerceAtLeast(0))
}

private val LOW = 30.dp

/**
 * There is a newer version, and nothing more: the sheet that opens tells all the rest, also how far the
 * update is. [taken] hears how much of the page is no longer free, in pixels.
 */
@Composable
internal fun BoxScope.UpdateLine(update: AppUpdate?, taken: (Int) -> Unit, act: () -> Unit) {
    val low = with(LocalDensity.current) { LOW.roundToPx() }
    // It leaves with the words that it had.
    val last = remember { arrayOfNulls<AppUpdate>(1) }
    val here = update != null
    if (here) last[0] = update
    AnimatedVisibility(
        here,
        Modifier.align(Alignment.BottomStart).padding(start = 60.dp, bottom = LOW),
        fadeIn(tween(260)),
        fadeOut(tween(170)),
    ) {
        val u = last[0] ?: return@AnimatedVisibility
        Row(
            Modifier.widthIn(max = 470.dp).onSizeChanged { taken(it.height + low) },
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.update_ready, u.version), style = Type.foot)
            Press(stringResource(R.string.update_do), small = true, act = act)
        }
    }
}

@Composable
internal fun Bar(part: Float, modifier: Modifier) {
    val shown by animateFloatAsState(part, tween(250), label = "download")
    Canvas(modifier.height(4.dp)) {
        val round = CornerRadius(size.height / 2)
        drawRoundRect(Ink.faint, cornerRadius = round)
        if (shown > 0)
            drawRoundRect(
                Color.White,
                size = size.copy(width = (size.width * shown).coerceAtLeast(size.height)),
                cornerRadius = round,
            )
    }
}
