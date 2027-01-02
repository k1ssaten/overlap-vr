package io.github.haor.overlap

import io.github.haor.overlap.core.Cue
import io.github.haor.overlap.core.Hint
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Step
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.Way
import io.github.haor.overlap.core.inView
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.samePlace
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.way

/** Two places that do not fit together. One alone cannot disagree with anything. */
fun apart(c: Cue) = c.hint == Hint.UNSURE && c.targets.size >= 2

// A failed parallax check needs a new sweep. Reusing the full set of crops can
// fill both rings before the user has had a chance to move.
fun keepPictures(cue: Cue) =
    !apart(cue) && cue.step != Step.DONE && cue.hint != Hint.CAMERA && cue.hint != Hint.PARALLAX

/** A disagreement can be checked against a corrected list. A bad lens cannot. */
fun awaitingCorrection(cue: Cue) =
    if (cue.step == Step.RETRY && apart(cue)) cue.targets.count { it.outlined && it.part >= 1 }
    else 0

/** A tap can follow a small refinement of the target. Match just one of the displayed outlines. */
fun StationChoice.selected(shown: List<Target>) =
    shown
        .filter { it.outlined && near(place, it.at) && samePlace(eye, it.at.p, place.p) }
        .minByOrNull { norm(sub(it.at.p, place.p)) }

/** The target order follows the head. Only new progress at a station extends the visit. */
class MoreProgress {
    private val best = ArrayList<Target>()
    private var last = Double.NaN

    val started
        get() = !last.isNaN()

    fun saved(now: Double) {
        last = now
    }

    fun idle(now: Double, targets: List<Target>): Boolean {
        if (!started) return false
        if (advanced(targets)) last = now
        return now - last >= 25.0
    }

    fun advanced(targets: List<Target>): Boolean {
        var changed = false
        for (t in targets) {
            if (t.part <= 0 || t.part >= 1) continue
            val i = best.indexOfFirst { near(it.at, t.at) }
            if (i < 0) best += t
            else if (t.part > best[i].part) best[i] = t
            else continue
            changed = true
        }
        return changed
    }
}

/**
 * The guide is content with two stations. When the user wants one more, this leads there in the
 * same way as to the second one. Null: every look is complete, or nothing was at the other places.
 */
fun onward(cue: Cue, head: Move): Cue? {
    if (cue.step != Step.DONE) return cue
    val open = cue.targets.filter { it.part < 1 }
    val next = open.firstOrNull { inView(head, it.at.p) } ?: open.firstOrNull() ?: return null
    val way = way(head, next.at.p)
    val step = if (way == Way.AHEAD) Step.HOLD else Step.OTHER
    return Cue(step, listOf(next) + (cue.targets - next), way, null, Hint.NONE)
}

/**
 * With an answer in hand, the guide speaks only of a station that is not done and that the user looks
 * at. Whether the solver is at rest changes several times in a second, and must not change the page.
 */
fun Cue.optional(head: Move): Cue {
    if (!canFinish || step == Step.DONE) return this
    val next =
        targets.firstOrNull {
            // A first box can be anything: the guide says when it is worth a look.
            it.part < 1 && inView(head, it.at.p) && (it.known || step == Step.HOLD)
        }
    return if (next == null)
        Cue(Step.MORE, targets.sortedByDescending { it.part }, Way.AHEAD, null, Hint.NONE)
    else Cue(Step.HOLD, listOf(next) + (targets - next), Way.AHEAD, null, Hint.NONE, canFinish = true)
}

/** So long after the ring has let go of a thing nobody hears that nothing was found, s. */
private const val QUIET = 3.0

/**
 * [released]: so long ago the ring has let go of a thing that is no station, s. The hint that the search
 * takes long has nothing to do with it, and would look like the answer to that thing.
 */
fun Cue.afterRelease(released: Double) =
    if (hint == Hint.FAR && (step == Step.FIND || step == Step.OTHER) && released < QUIET)
        Cue(step, targets, way, walk, Hint.NONE, canFinish)
    else this

/** The user is looking for a new station, with no direction to it yet. */
val Cue.betweenStations
    get() = step == Step.OTHER && targets.firstOrNull()?.let { it.outlined && it.part >= 1 } == true

/** Until the Stage is aligned, show the completed look relative to the current head. */
fun Cue.resumedFrame(head: Move, inWorld: Move): Move? =
    if (betweenStations) head * inWorld.back() else null

/** A place that is known already needs no search, only a way back to it. */
fun searching(cue: Cue) =
    when {
        cue.step != Step.FIND && cue.step != Step.OTHER -> Search.NONE
        cue.targets.firstOrNull()?.let { it.part < 1 } == true -> Search.NONE
        cue.hint == Hint.FAR -> Search.AGAIN
        else -> Search.LOOK
    }
