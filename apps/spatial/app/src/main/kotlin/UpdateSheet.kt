package io.github.haor.overlap

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.haor.overlap.AppUpdate.Stage

/** What lies over a page while the user reads about a newer version or follows the update. */
internal class UpdateSheet(val update: AppUpdate, val act: (WindowAction) -> Unit)

/**
 * The news, and below them the buttons. The buttons turn into the bar of the download. The sheet is
 * as high as its words: there is little room, and it must not look like a page with something missing.
 */
@Composable
internal fun BoxScope.Over(sheet: UpdateSheet?) {
    BackHandler(sheet != null) { sheet?.act?.invoke(WindowAction.HIDE_UPDATE) }
    // It leaves with the words that it had.
    val last = remember { arrayOfNulls<UpdateSheet>(1) }
    if (sheet != null) last[0] = sheet
    AnimatedVisibility(
        sheet != null,
        Modifier.matchParentSize(),
        fadeIn(tween(260, 90)),
        fadeOut(tween(170)),
    ) {
        val (u, act) = last[0]?.let { it.update to it.act } ?: return@AnimatedVisibility
        Box(
            // A press beside the sheet closes it.
            Modifier.clickable(null, null, onClick = { act(WindowAction.HIDE_UPDATE) }),
            Alignment.Center,
        ) {
            Column(
                // The middle of the page is above that of the page and its capsule.
                Modifier.padding(bottom = GAP + FOOT)
                    .width(SHEET)
                    .sheet(40.dp, thin)
                    .then(LocalRedraw.current?.sheet ?: Modifier)
                    .clickable(null, null, onClick = {})
                    .padding(horizontal = 44.dp, vertical = 38.dp)
            ) {
                val words = u.words()
                Changing(stringResource(words.title, u.version)) {
                    Text(phrased(it, 17), style = Type.card)
                }
                News(u, words.more)
                // The bar runs through all of the download and the check.
                val step = if (u.part != null) null else u.actions()
                Changing(step) { here ->
                    val kept = remember { arrayOf(u) }
                    if (here == step) kept[0] = u
                    Row(
                        Modifier.padding(top = 32.dp).fillMaxWidth().heightIn(min = 58.dp),
                        Arrangement.spacedBy(12.dp),
                        Alignment.CenterVertically,
                    ) {
                        kept[0].part?.let { Bar(it, Modifier.padding(end = 12.dp).width(190.dp)) }
                        for (action in kept[0].actions()) Press(
                            stringResource(action.label),
                            go = action.urgent,
                        ) {
                            act(action)
                        }
                        // The app is closed then. The user knows it before the start.
                        if (kept[0].stage == Stage.READY)
                            Text(
                                phrased(stringResource(R.string.update_reopen), 12),
                                Modifier.weight(1f).padding(start = 8.dp),
                                style = Type.foot,
                                color = Ink.soft,
                            )
                    }
                }
            }
        }
    }
}

private val SHEET = 600.dp

/** The old words go first, as in the window. */
@Composable
private fun <T> Changing(now: T, show: @Composable (T) -> Unit) =
    AnimatedContent(now, transitionSpec = { softly using null }, label = "step") { show(it) }

/** What is new. In the steps that need the user, [more] stands there instead. */
@Composable
private fun News(u: AppUpdate, more: Int?) {
    val reads = u.stage == Stage.READY || u.part != null
    if (reads && u.news.isEmpty()) return
    Changing(if (reads) null else more) {
        Box(Modifier.padding(top = 16.dp)) {
            if (it != null) Text(phrased(inSentences(stringResource(it)), 22), style = Type.small)
            // News are short. If they are not, all of them can still be read.
            else Lines(u.news, Modifier.verticalScroll(rememberScrollState()))
        }
    }
}

@Composable
private fun Lines(all: List<String>, modifier: Modifier) =
    Column(Modifier.heightIn(max = 250.dp).then(modifier), Arrangement.spacedBy(8.dp)) {
        for (line in all) Text(phrased(line, 22), style = Type.small)
    }
