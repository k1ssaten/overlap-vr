package io.github.haor.overlap

import io.github.haor.overlap.AnswerPublication.Companion.changeAnswer
import io.github.haor.overlap.AnswerPublication.Companion.jobs
import io.github.haor.overlap.AnswerPublication.Companion.readAnswer
import io.github.haor.overlap.Foreground.visible
import io.github.haor.overlap.Link.listed
import io.github.haor.overlap.Link.replies
import io.github.haor.overlap.core.Accuracy
import io.github.haor.overlap.core.DriftTracker
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.NoOutput
import io.github.haor.overlap.core.NoUnit
import io.github.haor.overlap.core.Progress
import io.github.haor.overlap.core.Standing
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.TrackedFit
import io.github.haor.overlap.core.corrects
import io.github.haor.overlap.core.handSD
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.turnOf

/** Where the stations of the known room are now, also one that no picture has shown yet. */
internal fun Hub.knownBodies(): List<Target> =
    readAnswer {
        val k = tracker ?: return emptyList()
        val shape = k.first.bodies.firstOrNull()?.shape ?: survey?.known?.shape
        // One outline alone does not tell the direction well enough to draw the other station.
        if (k.provisional || k.first.others.isNotEmpty()) k.first.bodies
        else k.indices.map { Target(k.keep.body(it), 1.0, true, shape) }
    }

/** A new survey can use an undisputed placement as a check, never a recovered or stale one. */
internal fun Hub.referenceFor(world: String, list: List<Station>, eye: DoubleArray): Standing? =
    readAnswer {
        val k = tracker ?: return null
        val old = answerView.measurement.fit ?: return null
        if (
            room != world ||
                old.room != world ||
                old.uncertain ||
                !old.canCheck(list) ||
                recovered ||
                k.provisional ||
                k.checking ||
                !k.keep.exact ||
                !k.keep.undisputed
        )
            return null
        old.standing(k.keep.error(bootTime(), eye))
    }

internal fun Hub.inspectStation(
    world: String,
    session: StationSession,
    k: TrackedFit<Found>,
    look: StationLooks.Look,
) {
    jobs.shortLook {
        inspect(look) {
            !inRoom && pc != null && !Updates.pauseRecall && say == "aligned" &&
                Link.session === session && room == world &&
                readAnswer {
                    tracker === k && found === look.fit &&
                        revisit == null && !requested && currentRoom()
                } && (visible || !inView(k))
        }
    }
}

// A second body must go through the joint solve, even when the precise network alone
// would already see the edge of its predicted outline.
private fun AnswerRead.forLook(k: TrackedFit<Found>): Map<Int, Move> {
    val station = revisit?.search?.result?.best?.stations?.singleOrNull()
    return k.due(if (station != null) station..station else k.indices, ::bootTime)
}

internal fun Hub.inView(k: TrackedFit<Found>): Boolean {
    val pose = track.now() ?: return false
    if (!calm(pose)) return false
    return readAnswer { forLook(k) }.any { k.glance.shows(pose, it.value) }
}

/** Use a short look at known stations to correct drift during play. */
internal fun Hub.glance(world: String, k: TrackedFit<Found>) {
    val keep = k.keep
    val epoch: Int
    val reach: Double
    val memory: Survey?
    val learn: Set<Int>
    val bodies =
        readAnswer {
            if (tracker !== k) return
            epoch = keep.epoch
            reach = keep.reach
            // A room placement can be refined by DriftTracker before the finder gets its turn.
            memory =
                survey.takeIf {
                    revisit?.search?.result == null || revisit?.checkingRoom == true
                }
            learn =
                if (
                    revisit == null &&
                        !k.provisional &&
                        !k.checking &&
                        (k.first === memory?.fit || k.first.others.isEmpty())
                )
                    keep.canLearn(bootTime())
                else emptySet()
            forLook(k)
        }
    val go = {
        alive &&
            !visible &&
            listed &&
            room == world &&
            readAnswer { tracker === k && keep.epoch == epoch } &&
            mayUseCamera()
    }
    val reference = memory?.let { k.glance.against(it.known, it.backdrops, learn) }
    val looked =
        try {
            peek(context, k.glance, bodies, reach, track, go, reference)
        } catch (e: Throwable) {
            if (e !is Exception && e !is LinkageError) throw e
            // Only a cancelled look can skip the pause after an empty one.
            if (e is InterruptedException && !go()) return
            note("no look at the stations: $e")
            if (e is NoUnit || e is NoOutput) {
                withAnswer {
                    if (fits.tracker === k && keep.epoch == epoch) keep.unavailable(bootTime())
                }
                return
            }
            null
        }
    withAnswer {
        if (fits.tracker !== k || keep.epoch != epoch || !currentRoom()) return
        val position = head ?: return
        val basis =
            memory
                ?.takeIf {
                    it === archive.survey &&
                        (returns.revisit == null || returns.revisit?.checkingRoom == true) &&
                        !k.provisional &&
                        k.first.others.isEmpty()
                }
                ?.known
        if (looked?.dark == true) keep.interrupted()
        val outcome =
            k.glance(bootTime(), looked?.seen.orEmpty(), position, looked?.background, basis)
        val word = outcome.word
        if (
            memory != null &&
                archive.seen?.offline == null &&
                archive.survey === memory &&
                returns.revisit == null &&
                !outcome.uncertain &&
                (word == DriftTracker.Word.SAME || word == DriftTracker.Word.SLIPPED)
        ) {
            reference?.extended(keep)?.let { keepRoom(memory.seeing(it)) }
        }
        Link.changed(recheck = outcome.uncertain)
        if (outcome.afterGap) {
            val shift = outcome.change
            if (shift == null) note("world change after gap unknown: $word")
            else
                note(
                    "estimated world change after gap %.1f mm %.2f deg ($word)"
                        .format(
                            1e3 * norm(sub(shift.at(position), position)),
                            degrees(norm(turnOf(shift.r))),
                        )
                )
        }
        val background =
            when {
                looked == null -> "failed"
                memory != null && reference == null -> "mismatch"
                else -> looked.report(keep.backgroundStatus)
            }
        note(
            "kept: $word%s, error %.0f mm, next in %.0f s; bg=$background; ${looked?.text.orEmpty()}"
                .format(
                    if (word != DriftTracker.Word.SLIPPED) ""
                    else " by %.0f mm %.2f deg".format(1e3 * keep.shift, degrees(keep.turn)),
                    1e3 * outcome.sd,
                    keep.next - bootTime(),
                )
        )
        if (outcome.renew) {
            renew(k, outcome.rollback)
            // A correction ends the frame of the pending observations.
            returns.corrected(archive.survey, layout)
        }
        val clear = looked?.seen.orEmpty().filter { it.clear }.distinctBy { it.k }.size
        returns.checked(word, clear, keep, ::bootTime)
        if (outcome.afterGap && !k.checking) sinceFit.watched()
        if (keep.lost) {
            archive.lostPlacement()
            returns.end()
            if (outcome.rollback) {
                val old = archive.survey
                val moved =
                    if (k.provisional || k.first.uncertain) null
                    else old?.let { keep.pushedIn(it.known) }
                keepRoom(old?.afterPush(moved, Link.session.measurement))
            }
            returns.restartLooks()
        }
    }
}

/**
 * The user has measured again in the same world. If the earlier answer is clearly better and the new
 * one does not speak against it, the whole earlier one stays in force: places, room and surroundings.
 * The PC gets it once more, as the end of this visit. Only the lens of this visit is learned, see
 * [afterVisit].
 */
internal fun Hub.staysWith(next: Found, p: Progress): Boolean = changeAnswer {
    val k = fits.tracker ?: return false
    val old = answerView.measurement.fit ?: return false
    val eye = head ?: return false
    // The PC must have been content with it. A user whom it sends to measure again needs a new one.
    if (!replies.fits || old.uncertain || !sameLayout(old.list, next.list)) return false
    // A recovery adds its own error, and often it is the reason to measure again.
    if (fits.recovered || k.provisional || k.checking || !k.keep.undisputed) return false
    val told = k.keep.error(bootTime(), eye)
    val now = p.known?.handSD ?: return false
    val verdict = old.standing(told).against(next.standing(now), eye)
    note(
        "measured again: told %.0f then and %.0f mm now, hand %.0f mm apart, stations %.1f: %s"
            .format(
                1e3 * told,
                1e3 * now,
                1e3 * verdict.hand,
                verdict.view,
                verdict.why?.let { "the new one counts, $it" } ?: "the earlier one stays",
            )
    )
    if (!verdict.stays) return false
    returns.saw(old.bodies.size)
    install(old, k, archive.seen?.takeIf { it.until > bootTime() }, locked, Tell.MEASURED)
    return true
}

private fun Found.standing(sd: Double) =
    Standing(
        stations.map { it.at },
        bodies.firstOrNull()?.shape?.name,
        stations.indices.filter { stations[it].seen >= 4 },
        sd,
        seasoned,
    )

/** After an answer the user can look for a few more seconds. A weaker one must not replace it. */
internal fun Hub.improvedBy(p: Progress) =
    readAnswer {
        survey?.takeIf { it.fit === answerView.measurement.fit }
            ?.let { p.corrects(it.known) } != false
    }

internal class Estimate(
    val error: DriftTracker.Estimate,
    val surveySD: Double,
    val age: Double,
    val accuracy: Accuracy?,
)

internal fun Hub.estimate(): Estimate? {
    requireOutgoing()
    val k = readAnswer { tracker?.keep } ?: return null
    val position = head ?: return null
    val t = bootTime()
    return Estimate(k.estimate(t, position), k.surveySD, t - k.seen, k.accuracy(t, position))
}

/** The names of the stations that a look would help most with, see [DriftTracker.unseen]. */
internal fun Hub.unseen(): List<String> {
    requireOutgoing()
    return readAnswer { tracker?.let { it.first.namesAt(it.unseen) }.orEmpty() }
}
