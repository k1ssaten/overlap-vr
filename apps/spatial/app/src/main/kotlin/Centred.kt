package io.github.haor.overlap

import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.LastBaseline
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import kotlin.math.ceil

/**
 * A comma at the end of a line hangs: the sentence goes on below, and the signs of both lines stand in one
 * middle. The mark that ends a sentence is a part of its line, or a long line would come close to the edge.
 */
private const val LOW = "，、,"

/** What a line has at its ends that nobody sees as a part of it, px. */
internal class Blank(val left: Float, val right: Float, val low: Int) {
    /** So far the line goes to the right to stand in the middle as it looks. */
    val shift
        get() = (right - left) / 2
}

/**
 * The blank of the line of [text] from [from] to [to]. [advance] is how wide the field of the sign at
 * a place is, and [ink] from where to where it is drawn there: a bracket fills only one half of its
 * field. [Blank.low] is where the low marks at the end begin.
 */
internal fun blank(
    text: String,
    from: Int,
    to: Int,
    advance: (Int) -> Float,
    ink: (Int) -> ClosedFloatingPointRange<Float>,
): Blank {
    // The system does not count a space at the end of a line.
    fun empty(i: Int) = text[i].isWhitespace() || text[i] == '\u2060'
    var end = to
    var right = 0f
    while (end > from && (empty(end - 1) || text[end - 1] in LOW)) {
        end--
        if (!empty(end)) right += advance(end)
    }
    val first = (from until end).firstOrNull { !empty(it) } ?: return Blank(0f, 0f, to)
    return Blank(ink(first).start, right + advance(end - 1) - ink(end - 1).endInclusive, end)
}

/** A paint that draws like [style], for what the layout of a text does not tell. */
@Composable
private fun paintOf(style: TextStyle): Paint {
    val density = LocalDensity.current
    val locales = LocalConfiguration.current.locales
    return remember(style, density, locales) {
        Paint().apply {
            typeface = Typeface.create(Typeface.DEFAULT, style.fontWeight?.weight ?: 400, false)
            textSize = with(density) { style.fontSize.toPx() }
            textLocales = locales
        }
    }
}

/**
 * Signs that reach as high and as low as a usual line of the language. With the text itself, each line
 * would stand a little elsewhere.
 */
private val signs
    @Composable
    get() =
        when (LocalConfiguration.current.locales[0].language) {
            "zh" -> "测量基站"
            "ja" -> "測定基準"
            "ko" -> "측정확인"
            else -> "H"
        }

/** From where to where the signs of a line are drawn, px below its baseline. */
@Composable
internal fun inkOf(style: TextStyle, text: String = signs): IntRange {
    val paint = paintOf(style)
    return remember(text, paint) {
        Rect().also { paint.getTextBounds(text, 0, text.length, it) }.let { it.top..it.bottom }
    }
}

/**
 * As high as a group looks: from the signs of its [first] line to those of its [last] one. The blank
 * of a line above and below them is not the same in each language, and nobody sees it as a part of
 * the group. Null: there it has a thing without a blank.
 */
internal fun Modifier.seen(first: IntRange?, last: IntRange?) = layout { group, limits ->
    val all = group.measure(limits)
    val from = if (first == null) 0 else all[FirstBaseline] + first.first
    val to = if (last == null) all.height else all[LastBaseline] + last.last
    layout(all.width, to - from) { all.place(0, -from) }
}

private class Centring {
    var all: TextLayoutResult? = null
    var blanks = emptyList<Blank>()
    /** The widest line, as it looks. */
    var wide = 0
}

/**
 * Text in the middle. Each line is centred by what can be seen of it, because a full-width mark at
 * its end is half empty and would push the line aside. In a [title] the break of a line does the
 * work of a comma, so that is not drawn there. The text itself keeps it for a screen reader.
 *
 * [snug]: only as wide as it looks, for a text beside a mark.
 */
@Composable
internal fun Centred(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle,
    color: Color = Color.Unspecified,
    title: Boolean = false,
    snug: Boolean = false,
    maxLines: Int = Int.MAX_VALUE,
) {
    val lines = remember { Centring() }
    val paint = paintOf(style)
    Text(
        text,
        modifier
            .layout { words, limits ->
                val all = words.measure(limits)
                val seen = if (snug) lines.wide.coerceAtMost(all.width) else all.width
                layout(seen, all.height) { all.place((seen - all.width) / 2, 0) }
            }
            .drawWithContent {
                val all = lines.all
                if (all == null || lines.blanks.all { it.shift == 0f }) return@drawWithContent drawContent()
                val last = all.lineCount - 1
                for ((i, blank) in lines.blanks.withIndex()) {
                    val ends =
                        if (title && i < last && blank.low < all.getLineEnd(i, true))
                            all.getHorizontalPosition(blank.low, true) + blank.shift
                        else 2 * size.width
                    clipRect(
                        -size.width,
                        if (i == 0) -size.height else all.getLineTop(i),
                        ends,
                        if (i == last) 2 * size.height else all.getLineBottom(i),
                    ) {
                        translate(blank.shift) { this@drawWithContent.drawContent() }
                    }
                }
            },
        color = color,
        style = style,
        textAlign = TextAlign.Center,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        onTextLayout = { l ->
            val shown = l.layoutInput.text.text
            val at = Rect()
            fun ink(i: Int): ClosedFloatingPointRange<Float> {
                paint.getTextBounds(shown, i, i + 1, at)
                return at.left.toFloat()..at.right.toFloat()
            }
            lines.all = l
            lines.blanks =
                List(l.lineCount) {
                    blank(shown, l.getLineStart(it), l.getLineEnd(it, true), { i -> l.getBoundingBox(i).width }, ::ink)
                }
            lines.wide =
                lines.blanks
                    .withIndex()
                    .maxOf { (i, b) -> ceil(l.getLineRight(i) - l.getLineLeft(i) - b.left - b.right) }
                    .toInt()
        },
    )
}
