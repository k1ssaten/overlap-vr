package io.github.haor.overlap

import android.os.Build
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.paddingFromBaseline
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** What the page of settings can do. */
internal class Choices(
    val selected: String?,
    val removing: Boolean,
    val failed: Boolean,
    val language: String,
    val select: (String?) -> Unit,
    val forget: (String) -> Unit,
    val speak: (String) -> Unit,
    val close: () -> Unit,
    /** Null in a build that does not look for new versions. */
    val upgrade: Upgrade? = null,
) {
    /** From the question to the settings, and from there to the first page. */
    fun back() {
        if (removing) return
        if (Hub.allowedPCs.none { it.id == selected }) close()
        select(null)
    }

    /** Null when no PC is chosen, or when it is gone. */
    @Composable
    fun doubt(): Doubt? {
        val pcs = Hub.allowedPCs
        val i = pcs.indexOfFirst { it.id == selected }
        if (i < 0) return null
        val name = "${pcName(pcs[i].name)}  ${markOf(pcs, i)}".trimEnd()
        return Doubt(pcs[i].id, name, pcs[i].id == Link.currentPCId, removing, failed)
    }
}

/** The PC that the user may remove. */
internal class Doubt(
    val id: String,
    val name: String,
    val inUse: Boolean,
    val removing: Boolean,
    val failed: Boolean,
)

/** What tells two PCs with one name apart. Empty when the name is enough. */
@Composable
private fun markOf(pcs: List<AllowedPC>, index: Int): String {
    val name = pcName(pcs[index].name)
    if (pcs.count { pcName(it.name) == name } == 1) return ""
    val id = pcs[index].id
    val suffix = id.takeLast(4)
    val unique = pcs.count { it.id.endsWith(suffix) } == 1
    if (id.length > 4 && suffix.all(Char::isLetterOrDigit) && unique) return "#$suffix"
    return "(${index + 1})"
}

/** [begin] opens the sheet that tells what is new and how far it is. */
internal class Upgrade(
    val version: String?,
    val checking: Boolean,
    val failed: Boolean,
    val begin: () -> Unit,
)

@Composable
internal fun BoxScope.Question(doubt: Doubt, c: Choices) =
    Side(
        stringResource(R.string.forget_title),
        stringResource(if (doubt.inUse) R.string.forget_text else R.string.forget_away, doubt.name),
        if (doubt.failed) stringResource(R.string.forget_failed) else null,
    ) {
        val text =
            when {
                doubt.removing -> R.string.forgetting
                doubt.failed -> R.string.retry
                else -> R.string.forget
            }
        Press(stringResource(text), enabled = !doubt.removing, color = Ink.bad) { c.forget(doubt.id) }
        Press(stringResource(R.string.keep_pc), enabled = !doubt.removing) { c.back() }
    }

@Composable
internal fun Settings(c: Choices) {
    val pcs = Hub.allowedPCs
    Row(Modifier.fillMaxSize().padding(horizontal = 36.dp)) {
        Group(Modifier.weight(1f), stringResource(R.string.settings), true) {
            pcs.forEachIndexed { i, pc ->
                val name = if (i == 0) stringResource(R.string.allowed_pcs) else ""
                Line(name, pcName(pc.name), markOf(pcs, i)) {
                    Press(stringResource(R.string.forget), small = true) { c.select(pc.id) }
                }
            }
            Line(stringResource(R.string.this_headset_name), "${Build.MODEL} ${Hub.headsetCode}")
            if (Hub.pc == null) {
                // The PC asks for it, so the line stays without a network too.
                Line(
                    stringResource(R.string.address),
                    windowAddress().ifEmpty { stringResource(R.string.address_none) },
                )
            }
            Line(
                stringResource(R.string.version_name),
                c.upgrade?.version?.let { "${BuildConfig.VERSION_NAME} → $it" } ?: BuildConfig.VERSION_NAME,
                action = c.upgrade?.let { { Check(it) } },
            )
            if (c.upgrade != null)
                Choice(
                    stringResource(R.string.update_auto),
                    Updates.automatic,
                ) {
                    Updates.automatic = it
                }
        }
        Group(
            Modifier.padding(start = 20.dp).width(330.dp),
            stringResource(R.string.language),
            false,
        ) {
            val languages =
                listOf(
                    "" to stringResource(R.string.language_system),
                    "zh-Hans" to "简体中文",
                    "zh-Hant" to "繁體中文",
                    "en" to "English",
                    "ja" to "日本語",
                    "ko" to "한국어",
                )
            for ((tag, name) in languages) {
                val on = tag == c.language
                Row(
                    Modifier.padding(horizontal = 8.dp)
                        .fillMaxWidth()
                        .heightIn(min = ROW)
                        .clip(RoundedCornerShape(20.dp))
                        .background(Color.White.copy(alpha = if (on) .12f else 0f))
                        .selectable(on, role = Role.RadioButton) { c.speak(tag) }
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(name, Modifier.weight(1f), style = Type.row)
                    if (on) Tick()
                }
            }
        }
    }
}

/** All rows have one height, and so many of them fit that the margins of the page stay alike. */
private val ROW = 56.dp

/** One button that tells what the last check has found. */
@Composable
private fun Check(u: Upgrade) {
    if (u.version != null) Press(stringResource(R.string.update_do), small = true, act = u.begin)
    else {
        var asked by remember { mutableStateOf(false) }
        if (asked && !u.checking)
            LaunchedEffect(Unit) {
                delay(Updates.manualDelay)
                asked = false
            }
        val done = asked && !u.checking && !u.failed
        val text =
            when {
                u.checking -> R.string.update_looking
                u.failed -> R.string.update_unknown
                done -> R.string.update_latest
                else -> R.string.update_check
            }
        Press(stringResource(text), small = true, enabled = !u.checking && !asked) {
            asked = true
            Updates.checkNow()
        }
    }
}

/** A line that is on or off. The whole line can be pressed. */
@Composable
private fun Choice(name: String, on: Boolean, set: (Boolean) -> Unit) =
    Row(
        Modifier.padding(horizontal = 8.dp)
            .fillMaxWidth()
            .heightIn(min = ROW)
            .clip(RoundedCornerShape(20.dp))
            .toggleable(on, role = Role.Switch, onValueChange = set)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(name, Modifier.weight(1f), style = Type.row, color = Ink.soft)
        val at by animateFloatAsState(if (on) 1f else 0f, tween(170), label = "switch")
        Canvas(Modifier.padding(start = 16.dp).size(54.dp, 32.dp)) {
            val r = size.height / 2
            drawRoundRect(
                lerp(Color.White.copy(alpha = .2f), Ink.done, at),
                cornerRadius = CornerRadius(r),
            )
            drawCircle(
                lerp(Color.White, Ink.onDone, at),
                r * .72f,
                Offset(r + at * (size.width - 2 * r), r),
            )
        }
    }

/** It ends at the right edge of its field, like the buttons and the values. */
@Composable
private fun Tick() =
    Canvas(Modifier.size(22.dp)) {
        val u = size.width / 22
        val bend = Offset(12.9f, 15.6f) * u
        drawLine(Color.White, Offset(8.7f, 11.6f) * u, bend, 2.2f * u, StrokeCap.Round)
        drawLine(Color.White, bend, Offset(20.9f, 7f) * u, 2.2f * u, StrokeCap.Round)
    }

@Composable
private fun Group(
    modifier: Modifier,
    title: String,
    first: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.verticalScroll(rememberScrollState()).padding(vertical = 44.dp)) {
        Text(
            title,
            // It begins above the words below it. A large title and a small one stand on one line.
            Modifier.padding(start = 24.dp).paddingFromBaseline(36.5.dp, 11.5.dp),
            style = if (first) Type.heading else Type.small,
        )
        Column(
            Modifier.padding(top = 20.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(26.dp))
                .background(Ink.plate)
                .padding(vertical = 8.dp),
            content = content,
        )
    }
}

@Composable
private fun Line(
    name: String,
    value: String,
    mark: String = "",
    action: (@Composable () -> Unit)? = null,
) =
    Row(
        Modifier.fillMaxWidth().heightIn(min = ROW).padding(horizontal = 24.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(name, Modifier.weight(1f), style = Type.row, color = Ink.soft)
        Row(Modifier.padding(start = 16.dp).weight(1.6f)) {
            Text(
                value,
                Modifier.weight(1f),
                style = Type.row,
                textAlign = TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // A long name must not push out the only part that differs.
            if (mark.isNotEmpty())
                Text(
                    mark,
                    Modifier.padding(start = 10.dp).widthIn(min = 70.dp),
                    style = Type.row,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                )
        }
        if (action != null) Box(Modifier.padding(start = 16.dp)) { action() }
    }
