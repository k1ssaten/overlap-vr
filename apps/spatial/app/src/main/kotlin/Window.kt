package io.github.haor.overlap

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.haor.overlap.WindowAction.*
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private val WIDE = 1000.dp
private val HIGH = 520.dp
internal val GAP = 16.dp
/** The light of a page under a sheet, and how far it is out of focus. */
private const val BACK = .5f
private val BLUR = 9.dp

/**
 * The page is 43 degrees wide, so that nobody has to turn the head to read it. The system opens
 * each window at 65 degrees and does not ask for our size: what is left around the page is clear.
 */
private const val DP = .775f

/** The old words go first. Two lines on top of each other cannot be read. */
internal val softly = fadeIn(tween(260, 170)) togetherWith fadeOut(tween(170))

internal val LocalRedraw = staticCompositionLocalOf<WindowRedraw?> { null }

/** PICO keeps the frozen copy until all replacement layers have rendered. */
internal class WindowRedraw {
    private var frame by mutableIntStateOf(0)
    private val draws = IntArray(6)

    // A new draw command inside each layer, including layers whose contents have not changed.
    private fun mark(part: Int): Modifier {
        var last = -1
        return Modifier.drawWithContent {
            drawContent()
            val current = frame
            if (current == 0) return@drawWithContent
            if (last != current) {
                last = current
                draws[part]++
            }
            val ink = if (current % 2 == 0) Color.White else Color.Black
            drawRect(ink, center + Offset(3f * part, 0f), Size(2f, 2f), alpha = .035f)
        }
    }

    val root = mark(0)
    val cardGlass = mark(1)
    val footGlass = mark(2)
    val card = mark(3)
    val foot = mark(4)
    val sheet = mark(5)

    suspend fun run() {
        // On 6.4 the Activity restarted from 12 ms before to 17 ms after the thaw.
        // Keep drawing for a second so even a late replacement layer gets another frame.
        val first = withFrameNanos { it }
        do {
            frame++
        } while (withFrameNanos { it - first < 1_000_000_000L })
    }

    // These are Compose draws. The runtime does not report completion per layer to the app.
    fun report() {
        Hub.note(
            "window redraw H frames=$frame root,cardGlass,footGlass,card,foot,sheet=" +
                draws.joinToString(",")
        )
    }
}

/**
 * The window of the system is clear. In it float the page and, below it, a capsule. Both get
 * smaller with a small window, like a picture: every place in them stays where the design has it.
 * Under a [sheet] the page steps back: it is out of focus, so that the edge cuts no words that
 * somebody could read, but it is still there.
 */
@Composable
internal fun Frame(
    foot: @Composable RowScope.() -> Unit,
    sheet: UpdateSheet? = null,
    page: @Composable BoxScope.() -> Unit,
) {
    // The page comes back when the words of the sheet have gone.
    val light by
        animateFloatAsState(
            if (sheet != null) BACK else 1f,
            tween(260, if (sheet != null) 0 else 130),
            label = "light",
        )
    val redraw = LocalRedraw.current
    val behind =
        Modifier.graphicsLayer {
            alpha = light
            val soft = BLUR.toPx() * (1 - light) / (1 - BACK)
            renderEffect = if (soft > .5f) BlurEffect(soft, soft, TileMode.Decal) else null
        }
    val below = Modifier.graphicsLayer { alpha = light }
    BoxWithConstraints(Modifier.fillMaxSize().then(redraw?.root ?: Modifier), Alignment.Center) {
        val density = LocalDensity.current
        val fit = minOf(DP, maxWidth / (WIDE + 4.dp), maxHeight / (HIGH + GAP + 62.dp))
        CompositionLocalProvider(
            LocalDensity provides Density(density.density * fit, density.fontScale)
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(GAP),
            ) {
                Box(Modifier.size(WIDE, HIGH).sheet(48.dp).then(redraw?.cardGlass ?: Modifier)) {
                    Box(
                        Modifier.matchParentSize().then(behind).then(redraw?.card ?: Modifier),
                        content = page,
                    )
                }
                Box(
                    Modifier.widthIn(max = WIDE).foot().then(redraw?.footGlass ?: Modifier),
                    Alignment.Center,
                ) {
                    Row(
                        below.shrink().then(redraw?.foot ?: Modifier)
                            .padding(start = 26.dp, end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        content = foot,
                    )
                }
            }
            Over(sheet)
        }
    }
}

/** Long words make the whole line smaller. A word that is cut off tells nothing. */
internal fun Modifier.shrink() = layout { line, limits ->
    val wide = line.maxIntrinsicWidth(limits.maxHeight)
    val all = line.measure(limits.copy(minWidth = wide, maxWidth = wide))
    val fit = minOf(1f, limits.maxWidth / wide.toFloat())
    layout((wide * fit).roundToInt(), all.height) {
        all.placeWithLayer(0, 0) {
            scaleX = fit
            scaleY = fit
            transformOrigin = TransformOrigin(0f, .5f)
        }
    }
}

/** The words of a page and what the user can press. */
@Composable
internal fun BoxScope.Side(
    title: String,
    text: String,
    alarm: String? = null,
    done: Boolean = false,
    lead: String? = null,
    /** The height of other words in the lower corner, in pixels. */
    corner: Int = 0,
    actions: (@Composable () -> Unit)? = null,
) {
    val free = HIGH - with(LocalDensity.current) { corner.toDp() }
    val last = if (alarm == null && lead == null && text.isEmpty()) Type.page else Type.body
    Column(
        Modifier.align(above(corner))
            .padding(start = 60.dp)
            // Up to where the picture of the room begins.
            .width(440.dp)
            .heightIn(max = free)
            .verticalScroll(rememberScrollState())
            .padding(vertical = 28.dp)
            .seen(inkOf(Type.page), if (actions == null) inkOf(last) else null)
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (done) Ticked(38.dp)
            Text(phrased(title, 10), style = Type.page)
        }
        if (lead != null)
            Text(phrased(inSentences(lead), 17), Modifier.padding(top = 12.dp), style = Type.body, color = Ink.text)
        if (text.isNotEmpty())
            Text(phrased(inSentences(text), 17), Modifier.padding(top = 12.dp), style = Type.body)
        if (alarm != null)
            Text(phrased(inSentences(alarm), 17), Modifier.padding(top = 12.dp), style = Type.body, color = Ink.bad)
        if (actions != null)
            FlowRow(
                Modifier.padding(top = 38.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                actions()
            }
    }
}

/** What the first page shows. */
private class Home(
    val page: WindowPage,
    val state: WindowState,
    val asked: Ask?,
    val places: List<Station>,
    val update: AppUpdate?,
)

/** All pages of the window lie on one card. [choices] is not null while the user is in the settings. */
@Composable
internal fun Window(
    page: WindowPage,
    state: WindowState,
    asked: Ask?,
    places: List<Station>,
    chain: @Composable RowScope.() -> Unit,
    update: AppUpdate? = null,
    sheet: UpdateSheet? = null,
    choices: Choices? = null,
    act: (WindowAction) -> Unit,
) {
    var taken by remember { mutableIntStateOf(0) }
    val corner by animateIntAsState(if (update != null) taken else 0, tween(260), label = "corner")
    val doubt = choices?.doubt()
    val home = kept(if (choices == null) Home(page, state, asked, places, update) else null)
    val settings = kept(choices)
    val list = kept(choices?.takeIf { doubt == null })
    val question = kept(doubt)
    val way = wayTo(if (choices == null) 0 else if (doubt == null) 1 else 2)
    val end = remember(way) { way.upTo(1) }
    BackHandler(choices != null) { choices?.back() }
    val foot: @Composable RowScope.() -> Unit = {
        chain()
        LastButton(
            end,
            {
                if (home != null)
                    Press(
                        stringResource(PREFERENCES.label),
                        bare = true,
                        enabled = home.state.settings,
                    ) {
                        act(PREFERENCES)
                    }
            },
            {
                if (settings != null)
                    Press(
                        stringResource(R.string.back_to_page),
                        bare = true,
                        enabled = !settings.removing,
                    ) {
                        settings.back()
                    }
            },
        )
    }
    Frame(foot, sheet) {
        val whole = Modifier.matchParentSize()
        Leaf(way, 0, whole) { if (home != null) First(home, corner, { taken = it }, act) }
        Leaf(way, 1, whole) { if (list != null) Settings(list) }
        Leaf(way, 2, whole) { if (question != null && settings != null) Question(question, settings) }
    }
}

/**
 * The button at the end of the capsule. The capsule takes its new length once, in the moment
 * between the two words.
 */
@Composable
private fun LastButton(
    way: Way,
    first: @Composable BoxScope.() -> Unit,
    inner: @Composable BoxScope.() -> Unit,
) {
    val second by remember(way) { derivedStateOf { way.away(1) < .5f } }
    Layout({
        Leaf(way, 0, page = first)
        Leaf(way, 1, page = inner)
    }) { words, limits ->
        val all = words.map { it.measure(limits) }
        val long = if (second) all.last() else all.first()
        layout(long.width, long.height) { for (word in all) word.place(0, 0) }
    }
}

@Composable
private fun BoxScope.First(
    home: Home,
    corner: Int,
    taken: (Int) -> Unit,
    act: (WindowAction) -> Unit,
) {
    val page = home.page
    // The words of the known place change softly: nobody has pressed anything.
    AnimatedContent(
        page,
        Modifier.matchParentSize(),
        { softly using null },
        contentKey = {
            if (it.title == R.string.window_restore || it.title == R.string.restored) it.title
            else 0
        },
        label = "words",
    ) { shown ->
        Box(Modifier.fillMaxSize()) { PageWords(shown, home.state, corner, act) }
    }
    UpdateLine(home.update, taken) { act(UPDATE) }
    if (home.asked != null)
        // Its middle is that of the words beside it: both are as high as they look.
        Column(
            Modifier.align(Alignment.CenterEnd)
                .width(504.dp)
                .seen(inkOf(Type.code, digits(home.asked.code)), null),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(digits(home.asked.code), style = Type.code)
            LinkView(Modifier.padding(top = 50.dp).width(WIDE / 2))
        }
    else
        RoomView(
            home.places,
            when {
                page.title == R.string.window_restore -> RoomLook.SEARCH
                home.places.isEmpty() || !home.state.measured -> RoomLook.EMPTY
                home.state.status == "moved" -> RoomLook.BROKEN
                else -> RoomLook.MEASURED
            },
            // The middle of the picture is a little right of the middle of its half.
            Modifier.align(Alignment.CenterEnd).size(504.dp, HIGH),
        )
}

@Composable
private fun BoxScope.PageWords(
    page: WindowPage,
    state: WindowState,
    corner: Int,
    act: (WindowAction) -> Unit,
) {
    val offer = state.offerPower(page)
    Side(
        if (page.number != null) stringResource(page.title, page.number, page.all)
        else stringResource(page.title),
        when {
            page.text == null -> ""
            page.number != null -> stringResource(page.text, page.number)
            else -> stringResource(page.text)
        },
        done = page.title == R.string.restored,
        lead = page.lead?.let { stringResource(it) },
        corner = corner,
        actions =
            if (page.main == null && page.more == null && !offer) null
            else {
                {
                    for (action in listOfNotNull(page.main, page.more)) Press(
                        stringResource(action.label),
                        go = action == page.main && action.urgent,
                    ) {
                        act(action)
                    }
                    if (offer) Press(stringResource(R.string.background_allow)) { act(BACKGROUND) }
                }
            },
    )
}

/** How far the three parts are, in the order in which the user meets them. */
@Composable
internal fun Chain(
    pc: String?,
    state: WindowState,
    found: Found?,
    places: List<Station>,
    part: Double?,
) {
    val count = found?.count?.done ?: state.locked
    val station = state.stationMark(count, places.size)
    val link = state.linkMark()
    val steam = state.steamMark()
    val marks = listOf(station.first, link.first, steam.first)
    // One mark is bright: the step that comes next.
    val next = marks.indexOfFirst { it != Mark.Ready }
    @Composable
    fun Part(i: Int, name: String, fact: String) {
        MarkView(marks[i], i == next, part.takeIf { i == 0 })
        Text(name, Modifier.padding(start = 10.dp), style = Type.foot, maxLines = 1)
        Text(
            fact,
            Modifier.padding(start = 9.dp).widthIn(max = 260.dp),
            style = Type.foot,
            color = Ink.soft,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    Part(
        0,
        stringResource(R.string.window_stations),
        when (val id = station.second) {
            R.string.window_measured -> stringResource(id, count)
            else -> stringResource(id)
        },
    )
    Steps(marks[0] == Mark.Ready)
    Part(
        1,
        stringResource(R.string.window_pc),
        if (link.second == R.string.window_connected) pcName(checkNotNull(pc))
        else stringResource(link.second),
    )
    Steps(marks[1] == Mark.Ready)
    Part(2, "SteamVR", stringResource(steam.second))
    Parting()
}

/** The line before the button at the end of a capsule. That one has 21 dp of its own before its word. */
@Composable
internal fun Parting() =
    Canvas(Modifier.padding(start = 27.dp, end = 6.dp).size(1.dp, 20.dp)) {
        drawRect(Color.White.copy(alpha = .22f))
    }

/** The way from one part to the next. Points in a row would look like the sign for a menu. */
@Composable
private fun Steps(done: Boolean) =
    Canvas(Modifier.padding(horizontal = 20.dp).size(24.dp, 2.dp)) {
        drawRoundRect(if (done) Ink.done else Ink.faint, cornerRadius = CornerRadius(size.height / 2))
    }

/** Dashed: not yet. Turning light: at work. Full: done. */
@Composable
internal fun MarkView(
    mark: Mark,
    next: Boolean,
    part: Double? = null,
    modifier: Modifier = Modifier,
    /** So many pictures in one second, at most, while the light turns. */
    rate: Int = 200,
) {
    val time = if (mark == Mark.Busy && part == null) seconds(mark, 0f, rate) else null
    // The light is drawn once. After that only its layer turns, and nothing around it is drawn again.
    val turn =
        if (time == null) modifier
        else modifier.graphicsLayer { rotationZ = time.value * 220 % 360 }
    Canvas(turn.size(21.dp)) {
        val r = size.minDimension / 2
        val line = Stroke(r * .2f)
        when (mark) {
            Mark.Waiting -> dashes(if (next) Color.White else Color.White.copy(alpha = .5f))
            Mark.Busy -> {
                drawCircle(Ink.faint, r * .86f, style = line)
                val box = Size(r * 1.72f, r * 1.72f)
                drawArc(
                    Color.White,
                    -90f,
                    (part?.toFloat() ?: .3f) * 360,
                    false,
                    Offset(r * .14f, r * .14f),
                    box,
                    style = Stroke(line.width, cap = StrokeCap.Round),
                )
            }
            Mark.Ready -> {
                drawCircle(Ink.done)
                val bend = center + Offset(-.14f, .31f) * r
                val width = r * .2f
                drawLine(Ink.onDone, center + Offset(-.42f, .04f) * r, bend, width, StrokeCap.Round)
                drawLine(Ink.onDone, bend, center + Offset(.42f, -.29f) * r, width, StrokeCap.Round)
            }
            Mark.Attention -> {
                drawCircle(Ink.bad)
                drawLine(
                    Ink.onBad,
                    center - Offset(0f, r * .5f),
                    center + Offset(0f, r * .1f),
                    r * .22f,
                    StrokeCap.Round,
                )
                drawCircle(Ink.onBad, r * .135f, center + Offset(0f, r * .46f))
            }
        }
    }
}

/** It is done now: the mark jumps up in front of the words. */
@Composable
internal fun Ticked(size: Dp) {
    val time = seconds(Unit, 1f)
    val wide = size / 21.dp
    MarkView(
        Mark.Ready,
        false,
        modifier =
            Modifier.size(size).wrapContentSize().graphicsLayer {
                val k = wide * settle(.12f, .5f, time.value)
                scaleX = k
                scaleY = k
            },
    )
}

internal fun DrawScope.dashes(color: Color) {
    val r = size.minDimension / 2 * .86f
    val dash = (2 * Math.PI * r / 20).toFloat()
    drawCircle(
        color,
        r,
        style =
            Stroke(
                size.minDimension * .1f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(dash, dash)),
            ),
    )
}

@Composable
internal fun windowAddress(): String {
    val address by
        produceState("") {
            while (true) {
                value = withContext(Dispatchers.IO) { ownAddress() }
                delay(3000)
            }
        }
    return address
}
