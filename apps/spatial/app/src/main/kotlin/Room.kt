package io.github.haor.overlap

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.integerResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.platform.LengthUnit
import com.pico.spatial.ui.platform.LocalPhysicalLengthConverter
import com.pico.spatial.ui.platform.LocalStageImmersionManager
import com.pico.spatial.ui.platform.StageImmersionListener
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.pico.spatial.ui.platform.containers.closeStage
import io.github.haor.overlap.core.Advice
import io.github.haor.overlap.core.typicalMM
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
fun Room(door: Int) {
    val activity = RoomDoor.at(door) ?: return
    val arrival = activity.arrival ?: return
    key(arrival) { Room(door, activity, arrival) }
}

@Composable
private fun Room(door: Int, activity: RoomDoor, arrival: RoomDoor.Arrival) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val navigator = LocalSpatialNavigator.current
    val immersion = LocalStageImmersionManager.current
    val model = remember { Visit.enter(context, door, arrival.id) }
    if (model == null) {
        if (activity.arrival === arrival) activity.finish()
        return
    }
    val leave: () -> Unit = leave@{
        if (activity.arrival !== arrival || !Visit.accepts(arrival.id) || Visit.door != door)
            return@leave
        Visit.leave(arrival.id) { navigator.closeStage() }
    }
    val stand = remember { model.Stand(scope, leave) }
    BackHandler {
        Hub.note("press hs.room_back")
        stand.finish()
    }
    DisposableEffect(stand) {
        val listener =
            object : StageImmersionListener {
                override fun onImmersionChanged(level: Int) {
                    if (stand.current() && activity.arrival === arrival) Visit.covered(door, level)
                }
            }
        immersion.addImmersionListener(listener)
        Foreground.show()
        onDispose {
            immersion.removeImmersionListener(listener)
            if (stand.current() && activity.arrival === arrival) Visit.closed(door, arrival.id)
            Foreground.hide()
            stand.close()
        }
    }
    val recalling = Visit.reason == Visit.Reason.RECALL
    val tags = if (recalling) 0 else Scene.TAGS
    SpatialView(
        modifier = Modifier.fillMaxSize(),
        initial = { content, attachments ->
            try {
                stand.build(
                    content,
                    checkNotNull(attachments.entity("say")),
                    List(tags) { checkNotNull(attachments.entity("tag-$it")) },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Hub.note("fault hs.room_draw")
                Hub.note("the room could not be drawn: $e")
                withContext(Dispatchers.Main.immediate) {
                    if (stand.current() && activity.arrival === arrival && Visit.door == door)
                        Visit.leave(arrival.id, inWindow = true)
                }
            }
        },
        attachments = {
            repeat(tags) { k ->
                AttachmentPanel(id = "tag-$k") {
                    val density = LocalDensity.current.density
                    val meter =
                        LocalPhysicalLengthConverter.current.dpToLength(1.dp, LengthUnit.Meters)
                    val tag = stand.caption.tags[k].value
                    // The panel keeps one size, or it would jump when the number gets longer.
                    Box(
                        Modifier.size(400.dp, 50.dp).onSizeChanged {
                            stand.caption.resizeTag(
                                k,
                                it.width / density,
                                it.height / density,
                                meter,
                            )
                        },
                        if (tag?.left == true) Alignment.CenterEnd else Alignment.CenterStart,
                    ) {
                        if (tag != null) {
                            val hand = remember { MutableInteractionSource() }
                            val pointed by hand.collectIsHoveredAsState()
                            if (tag.choice != null) {
                                LaunchedEffect(pointed) { stand.caption.pointed = pointed }
                                DisposableEffect(Unit) { onDispose { stand.caption.pointed = false } }
                            }
                            StationTag(
                                tag,
                                Modifier.hoverable(hand).onSizeChanged {
                                    stand.caption.tagWide[k] = it.width / density
                                }.graphicsLayer { alpha = stand.caption.clears[k].floatValue },
                            ) {
                                Hub.note("press hs.remove_station")
                                model.removeStation(it)
                            }
                        }
                    }
                }
            }
            // The panel that comes last gets the focus: keys and tools of the system then find the
            // card, not an empty tag.
            AttachmentPanel(id = "say") {
                val density = LocalDensity.current.density
                val meter =
                    LocalPhysicalLengthConverter.current.dpToLength(1.dp, LengthUnit.Meters)
                val asked = Hub.ask
                val words =
                    if (recalling) model.say ?: Say.look
                    else if (asked == null)
                        guideWords(model.say, model.lost, awaitingPose = stand.awaitingPose)
                    else null
                LaunchedEffect(words?.title, words?.more, asked != null) {
                    val label =
                        words?.title?.let { context.resources.getResourceEntryName(it) }
                            ?: "ask_title"
                    val detail =
                        words?.more?.let { context.resources.getResourceEntryName(it) } ?: "none"
                    Hub.note("page hs.$label detail=$detail room=$door")
                }
                val finish: () -> Unit = {
                    Hub.note("press hs.room_finish")
                    stand.finish()
                }
                // A shrinking attachment draws at its old top left for one frame. Keep
                // room for the highest card, but avoid the stations with the actual size.
                val waits = asked == null && !recalling && words?.waits == true
                val fits = remember(waits) { !waits || stand.caption.fits() }
                val bar = waits && (stand.caption.folded.value || !fits)
                LaunchedEffect(bar) { if (bar) stand.caption.folded.value = true }
                // The next pair gets its card again.
                LaunchedEffect(waits || words?.enough == true) {
                    if (!waits && words?.enough != true) stand.caption.folded.value = false
                }
                Box(
                    Modifier.sizeIn(minWidth = cardWidth + 4.dp, minHeight = 400.dp)
                        .wrapContentSize()
                        .onSizeChanged {
                            stand.caption.resize(it.width / density, it.height / density, meter)
                        }
                        .drawWithContent {
                            drawContent()
                            stand.caption.kind =
                                when {
                                    recalling -> CardKind.FOLLOWS
                                    waits && !bar -> CardKind.AT_STATION
                                    else -> CardKind.LOW
                                }
                        }
                ) {
                    if (asked != null) Question(asked)
                    else if (recalling) Recall(checkNotNull(words), finish)
                    else if (bar) FinishBar(checkNotNull(words), model.progress, finish)
                    else
                        Words(
                            checkNotNull(words),
                            model.progress,
                            finish,
                            model::keepMeasuring,
                            model.removal,
                        ) {
                            Hub.note("press hs.undo")
                            model.undoRemoval(it)
                        }
                }
            }
        },
    )
}

/** The first pose or camera frame can take longer than the room itself to arrive. */
@Composable
fun guideWords(
    s: Say?,
    lost: Boolean,
    awaitingPose: Boolean = false,
): Say {
    LaunchedEffect(Unit) {
        if (Visit.reason == Visit.Reason.MEASURE) Hub.note("guide words composed")
    }
    immediateWords(s, lost, awaitingPose, Hub.poseFailure)?.let {
        return it
    }
    val slow by
        produceState(false) {
            delay(20_000)
            value = true
        }
    return preparingWords(s, awaitingPose, slow)
}

/** The name beside a station. A small cross grows out of it when the user looks closely at the station. */
@Composable
internal fun StationTag(tag: Scene.Caption.Tag, modifier: Modifier = Modifier, remove: (StationChoice) -> Unit = {}) =
    Row(
        modifier.height(46.dp).sheet(23.dp).padding(start = if (tag.done) 14.dp else 19.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (tag.done) MarkView(Mark.Ready, false, modifier = Modifier.padding(end = 10.dp))
        Text(stringResource(R.string.station_number, tag.number), style = Type.foot, maxLines = 1)
        if (tag.far != null)
            Text(
                stringResource(R.string.station_far, tag.far / 10.0),
                Modifier.padding(start = 10.dp),
                style = Type.foot.copy(Ink.soft, fontWeight = FontWeight.Normal),
                maxLines = 1,
            )
        // The last one stays while the cross goes away.
        var choice by remember { mutableStateOf(tag.choice) }
        if (tag.choice != null) choice = tag.choice
        val open by
            animateFloatAsState(
                if (tag.choice != null) 1f else 0f,
                if (tag.choice != null) spring(.62f, 260f) else tween(160),
                label = "cross",
            )
        val wide = 19 + 27 * open
        Box(Modifier.width(wide.coerceAtLeast(19f).dp).fillMaxHeight(), Alignment.Center) {
            val station = tag.choice ?: choice.takeIf { open > .05f }
            if (station != null)
                Cross(open.coerceIn(0f, 1f), enabled = tag.choice != null) { remove(station) }
        }
    }

/** Two lines without a ground. Under the ray they rise a little, as every bare button does. */
@Composable
private fun Cross(open: Float, enabled: Boolean, act: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val focused by source.collectIsFocusedAsState()
    val pressed by source.collectIsPressedAsState()
    val near = hovered || focused
    val up by animateFloatAsState(if (near && !pressed) 2f else 0f, tween(140), label = "rise")
    val light by animateFloatAsState(if (near || pressed) 1f else .62f, tween(140), label = "light")
    val name = stringResource(R.string.remove_station)
    Box(
        Modifier.fillMaxSize()
            .clip(CircleShape)
            .clickable(source, null, enabled, name, Role.Button, onClick = act),
        Alignment.Center,
    ) {
        Canvas(
            Modifier.size(14.dp).semantics { contentDescription = name }.graphicsLayer {
                translationY = -up.dp.toPx()
                alpha = light * ((open - .35f) / .5f).coerceIn(0f, 1f)
                val size = if (pressed) .82f else 1f
                scaleX = size
                scaleY = size
            }
        ) {
            val a = size.width * .14f
            val b = size.width - a
            val line = size.width * .135f
            drawLine(Ink.text, Offset(a, a), Offset(b, b), line, StrokeCap.Round)
            drawLine(Ink.text, Offset(b, a), Offset(a, b), line, StrokeCap.Round)
        }
    }
}

@Composable
internal fun Words(
    s: Say,
    count: Count,
    leave: () -> Unit,
    keep: () -> Unit,
    removal: Removal? = null,
    undo: (Removal) -> Unit = {},
) {
    val looking = s.title == R.string.find || s.title == R.string.advice_find
    val lost = s.title == R.string.find_far
    // The cameras can be closed already. No station is the present one then.
    val rest = s.end || s.title == R.string.checking
    val found = if (s.end) Hub.found else null
    val more = s.offer && s.more != R.string.locked_more
    Card(
        stringResource(s.title, s.number, s.all),
        s.more?.let { stringResource(it, s.number) },
        heard = s.heard,
        picture =
            when {
                looking || lost -> ({ StationSign(lost) })
                s.advice == Advice.Action.NEAR -> ({ Figure(Motion.NEAR) })
                s.advice == Advice.Action.MIDDLE -> ({ Figure(Motion.MIDDLE, maxOf(count.all, 2)) })
                else -> null
            },
        first = removal == null && count.all == 0,
        last = removal != null || !s.end || more,
        // In the end without any station there is nothing to tell and nothing to press.
        foot = if (s.end && count.done == 0 && !s.offer && removal == null) null else if (removal != null) ({
            Text(
                stringResource(R.string.station_removed, removal.number),
                Modifier.padding(end = 5.dp),
                style = Type.foot.copy(Ink.soft, fontWeight = FontWeight.Normal),
                maxLines = 1,
            )
            Press(stringResource(R.string.undo), bare = true) { undo(removal) }
        }) else ({
            val next = !rest && count.done < count.all
            if (count.all > 0)
                Marks(count, rest, Modifier.padding(end = if (next || more || !s.end && !s.enough) 13.dp else 0.dp))
            if (!s.end) {
                if (next) Text(
                    stringResource(R.string.station_number, count.done + 1),
                    Modifier.padding(start = 5.dp, end = if (s.enough) 0.dp else 14.dp),
                    style = Type.foot.copy(Ink.soft, fontWeight = FontWeight.Normal),
                    maxLines = 1,
                )
                if (s.enough) Finish(leave)
                else Press(stringResource(R.string.cancel), bare = true, act = leave)
            } else if (more)
                Press(stringResource(R.string.keep_measuring), bare = true, act = keep)
        }),
        actions =
            if (!s.end) null
            else ({
                if (found != null && s.offer) Result()
                Press(
                    stringResource(R.string.finish),
                    Modifier.padding(top = 26.dp).fillMaxWidth(),
                    go = true,
                    act = leave,
                )
            }),
    )
}

/** One mark for each station, in the order in which they were measured. */
@Composable
private fun Marks(count: Count, rest: Boolean, modifier: Modifier = Modifier) =
    Row(modifier, Arrangement.spacedBy(9.dp)) {
        // The networks need the GPU while a station is measured.
        for (mark in count.marks(rest)) MarkView(mark, false, rate = 15)
    }

/**
 * Finish in a capsule. It looks like the settings below the window, in the light blue of a station
 * that is done. A hand that trembles can hit it beside its word too.
 */
@Composable
private fun Finish(act: () -> Unit) {
    Parting()
    Press(stringResource(R.string.finish), Modifier.reach(104.dp), color = Ink.done, bare = true, act = act)
}

/** The button is at least so [wide], but takes only the room of its word in the line. */
private fun Modifier.reach(wide: Dp) = layout { button, limits ->
    val own = button.maxIntrinsicWidth(limits.maxHeight).coerceIn(limits.minWidth, limits.maxWidth)
    val all = maxOf(own, wide.roundToPx())
    val placed = button.measure(limits.copy(minWidth = all, maxWidth = all))
    layout(own, placed.height) { placed.place((own - all) / 2, 0) }
}

/**
 * What is left of the card while the user looks for one more station: how far they are, and Finish.
 * It can be wider than a card, so that six marks and a long language keep their size.
 */
@Composable
internal fun FinishBar(s: Say, count: Count, finish: () -> Unit) =
    Box(Modifier.padding(2.dp).widthIn(max = 560.dp).foot(), Alignment.Center) {
        Row(
            Modifier.shrink().padding(start = beside(false).dp, end = beside(true).dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Marks(count, true)
            Text(
                stringResource(s.title, s.number, s.all),
                Modifier.padding(start = 13.dp),
                style = Type.foot,
                maxLines = 1,
            )
            Finish(finish)
        }
    }

/** The known place comes back by itself: a few words that leave the room to the light. */
@Composable
internal fun Recall(s: Say, leave: () -> Unit) =
    Card(
        stringResource(s.title),
        s.more?.let { stringResource(it) },
        done = s.title == R.string.restored,
        first = true,
        foot = { Press(stringResource(R.string.cancel), bare = true, act = leave) },
    )

/** How exact it is, as two things with a name. An error without one looks like that of all. */
@Composable
private fun Result() {
    val told = Hub.readings
    val errors =
        listOfNotNull(
            told?.stationError?.let { it to R.string.error_stations },
            told?.handError?.let { it to R.string.error_hands },
        )
    if (errors.isEmpty()) return
    Row(Modifier.padding(top = 20.dp).fillMaxWidth()) {
        for ((error, name) in errors)
            Number(
                "±${typicalMM(error)}",
                stringResource(R.string.millimeters),
                stringResource(name),
            )
    }
}

@Composable
private fun RowScope.Number(value: String, unit: String, name: String) =
    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
        Row {
            Text(value, Modifier.alignByBaseline(), style = Type.number, maxLines = 1)
            Text(
                unit,
                Modifier.padding(start = 5.dp).alignByBaseline(),
                style = Type.foot.copy(Ink.soft, fontWeight = FontWeight.Normal),
                maxLines = 1,
            )
        }
        Centred(name, style = Type.foot.copy(Ink.soft, fontWeight = FontWeight.Normal))
    }

/** The room at an end of a capsule, dp. A [button] has 21 more of its own beside its words. */
internal fun beside(button: Boolean) = if (button) 6 else 26

/** Six digits in two groups on one line. */
fun digits(code: String) = "${code.take(3)}\u00a0${code.drop(3)}"

/** A name from the network must not add lines or change the direction of the question. */
@Composable
fun pcName(name: String): String {
    val label =
        name
            .filterNot {
                it.isISOControl() ||
                    it.category == CharCategory.FORMAT ||
                    it.category == CharCategory.LINE_SEPARATOR ||
                    it.category == CharCategory.PARAGRAPH_SEPARATOR
            }
            .trim()
    return if (label.isEmpty()) stringResource(R.string.unnamed_pc) else label
}

/** A PC wants to connect. The guide waits behind the question and goes on after it. */
@Composable
internal fun Question(asked: Ask) {
    Card(stringResource(R.string.ask_title), stringResource(R.string.ask_text), actions = {
        Text(
            digits(asked.code),
            Modifier.padding(top = 14.dp),
            style = Type.code.copy(fontSize = 56.sp, lineHeight = 66.sp),
        )
        Press(
            stringResource(R.string.allow),
            Modifier.padding(top = 20.dp).fillMaxWidth(),
            go = true,
        ) {
            Hub.note("press hs.pair")
            asked.answer(true)
        }
        Press(stringResource(R.string.deny), Modifier.padding(top = 10.dp).fillMaxWidth()) {
            Hub.note("press hs.deny")
            asked.answer(false)
        }
    })
}

/** New words come softly. The sheet under them stays: the glass of the system does not fade. */
@Composable
private fun Modifier.soft(words: Any): Modifier {
    val seen = remember(words) { Animatable(0f) }
    LaunchedEffect(seen) { seen.animateTo(1f, tween(250)) }
    return graphicsLayer { alpha = seen.value }
}

/**
 * All cards have one width: a card that changes its size with each sentence is a restless one. Each
 * language has its own, because the same sentence is up to three times as long as in Chinese.
 */
private val cardWidth
    @Composable get() = integerResource(R.integer.card_width).dp

@Composable
private fun Card(
    title: String,
    more: String?,
    done: Boolean = false,
    /** The second text goes out of view and leaves its place empty. */
    heard: Boolean = false,
    /** The capsule below begins, or ends, with a button. */
    first: Boolean = false,
    last: Boolean = true,
    picture: (@Composable () -> Unit)? = null,
    foot: (@Composable RowScope.() -> Unit)? = null,
    actions: (@Composable ColumnScope.() -> Unit)? = null,
) {
    Column(
        Modifier.padding(2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(
            Modifier.width(cardWidth)
                .sheet(42.dp)
                .padding(
                    start = 30.dp,
                    top = if (picture == null) 34.dp else 30.dp,
                    end = 30.dp,
                    bottom = if (actions == null) 34.dp else 30.dp,
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            picture?.invoke()
            val soft = Modifier.soft(title)
            val told by animateFloatAsState(if (heard) 0f else 1f, tween(250), label = "told")
            // Compose keeps the last baseline of a line that has gone, and the card would keep its height.
            // So the button is no part of what is measured, and a card with one line less begins anew.
            key(more == null) {
                Column(
                    soft.seen(
                        if (picture == null) inkOf(Type.card) else null,
                        if (actions == null) inkOf(if (more == null) Type.card else Type.small) else null,
                    ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (done) Ticked(30.dp)
                        Centred(phrased(title, 9), style = Type.card, title = true, snug = true)
                    }
                    if (more != null)
                        Centred(
                            phrased(inSentences(more), 13),
                            Modifier.graphicsLayer { alpha = told }.padding(top = 6.dp),
                            Type.small,
                        )
                }
            }
            actions?.invoke(this)
        }
        if (foot != null)
            Box(Modifier.widthIn(max = cardWidth).foot(), Alignment.Center) {
                Row(
                    Modifier.shrink().padding(start = beside(first).dp, end = beside(last).dp),
                    verticalAlignment = Alignment.CenterVertically,
                    content = foot,
                )
            }
    }
}
