package io.github.haor.overlap

import android.icu.text.BreakIterator
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

/**
 * One look for the window and for the cards in the room. White light tells what the user can do,
 * and blue light tells what is done or moves now. In both places 1 dp is the same small angle, so
 * that a word has one size: see [Frame] and [CardSize].
 */
internal object Ink {
    val text = Color.White
    val soft = Color.White.copy(alpha = .72f)
    val faint = Color.White.copy(alpha = .3f)
    val plate = Color.White.copy(alpha = .08f)
    /** Only for a button that the user must press now. */
    val go = Color(0xFF3D5BFF)
    val glow = Color(0xFF5472FF)
    val done = Color(0xFFA3B3FF)
    val onDone = Color(0xFF1B2150)
    val bad = Color(0xFFFFB4A9)
    val onBad = Color(0xFF5C130B)
}

/** Lines of Japanese and Korean end between words, and no line has only one or two signs. */
private val whole =
    LineBreak.Paragraph.copy(LineBreak.Strategy.Balanced, wordBreak = LineBreak.WordBreak.Phrase)

internal object Type {
    private val even = LineBreak.Heading.copy(wordBreak = LineBreak.WordBreak.Phrase)
    private val medium = TextStyle(color = Ink.text, fontWeight = FontWeight.Medium)
    val page = medium.copy(fontSize = 42.sp, lineHeight = 54.sp, lineBreak = even)
    val card = medium.copy(fontSize = 30.sp, lineHeight = 40.sp, lineBreak = even)
    val heading = medium.copy(fontSize = 36.sp, lineHeight = 48.sp)
    val body = TextStyle(Ink.soft, fontSize = 24.sp, lineHeight = 37.sp, lineBreak = whole)
    val small = TextStyle(Ink.soft, fontSize = 22.sp, lineHeight = 33.sp, lineBreak = even)
    val button = medium.copy(fontSize = 23.sp, lineHeight = 30.sp)
    val row = TextStyle(Ink.text, fontSize = 23.sp, lineHeight = 31.sp)
    val foot = medium.copy(fontSize = 21.sp, lineHeight = 28.sp, lineBreak = even)
    val number = TextStyle(Ink.text, fontSize = 44.sp, lineHeight = 52.sp)
    val code =
        TextStyle(Ink.text, fontSize = 90.sp, lineHeight = 100.sp, fontWeight = FontWeight.Light)
}

/**
 * A line of Chinese ends after a mark or at a space, not inside of a phrase. [wide] is how many
 * signs one line takes: a longer phrase breaks between words. The system does this for Japanese.
 */
@Composable
internal fun phrased(text: String, wide: Int): String {
    val chinese = LocalConfiguration.current.locales[0].language == "zh"
    return remember(text, wide, chinese) {
        single(text).let { if (chinese) inPhrases(it, wide, ::chineseWords) else it }
    }
}

/** The system knows the words of Chinese, but it breaks lines without them. */
private fun chineseWords(text: String): List<String> {
    val words = BreakIterator.getWordInstance(Locale.CHINESE).apply { setText(text) }
    val ends = generateSequence { words.next().takeIf { it != BreakIterator.DONE } }.toList()
    return (listOf(0) + ends).zipWithNext(text::substring)
}

/**
 * Dark enough for white words on a bright wall. It is almost black, because a tint with a color of
 * its own is a veil that hides what is behind the glass. Light seems to fall in from the upper
 * left: there more of the room comes through than in the far corner.
 */
private val tint = Color(0xFF0B0C14).let { Brush.linearGradient(listOf(it.copy(alpha = .47f), it.copy(alpha = .73f))) }
private val shine =
    Brush.linearGradient(
        0f to Color.White.copy(alpha = .05f),
        .5f to Color.White.copy(alpha = .01f),
        1f to Color.Transparent,
    )
private val edge =
    Brush.linearGradient(
        0f to Color.White.copy(alpha = .62f),
        .26f to Color.White.copy(alpha = .16f),
        .58f to Color.White.copy(alpha = .06f),
        1f to Color.White.copy(alpha = .26f),
    )

/** What is behind it, blurred by the system, under a dark tint with a thin light edge. */
internal fun Modifier.sheet(radius: Dp, rim: Brush = edge): Modifier {
    val shape = RoundedCornerShape(radius)
    return clip(shape)
        .glass()
        .background(tint)
        .background(shine)
        .border(.9.dp, rim, shape)
}

/** The edge of a sheet that lies on another one. That has the light of the room already. */
internal val thin = SolidColor(Color.White.copy(alpha = .14f))

/**
 * A flat button. Its height is the same everywhere, so that it is easy to hit with a ray. A [bare] one
 * has no ground, also not under the ray: its words rise a little.
 */
@Composable
internal fun Press(
    label: String,
    modifier: Modifier = Modifier,
    go: Boolean = false,
    enabled: Boolean = true,
    color: Color = Ink.text,
    bare: Boolean = false,
    small: Boolean = false,
    act: () -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val focused by source.collectIsFocusedAsState()
    val pressed by source.collectIsPressedAsState()
    val rest = if (go) Ink.go else Color.White.copy(alpha = .15f)
    val ground by
        animateColorAsState(
            when {
                bare -> Color.Transparent
                pressed -> if (go) Color(0xFF6E85FF) else Color.White.copy(alpha = .3f)
                hovered || focused -> if (go) Color(0xFF5570FF) else Color.White.copy(alpha = .23f)
                else -> rest
            },
            label = "button",
        )
    val up by
        animateFloatAsState(if (bare && (hovered || focused) && !pressed) 3f else 0f, tween(140), label = "rise")
    Box(
        modifier
            .heightIn(min = if (small || bare) 46.dp else 58.dp)
            .clip(CircleShape)
            .background(ground)
            .clickable(source, null, enabled, role = Role.Button, onClick = act)
            .padding(horizontal = if (small || bare) 21.dp else 32.dp, vertical = 6.dp)
            .graphicsLayer { translationY = -up.dp.toPx() },
        Alignment.Center,
    ) {
        Centred(
            label,
            style = if (small || bare) Type.foot else Type.button,
            color = if (enabled) color else color.copy(alpha = .4f),
            maxLines = 2,
        )
    }
}

/** The capsule below a window or a card. */
internal fun Modifier.foot() = height(FOOT).sheet(FOOT / 2)

internal val FOOT = 58.dp
