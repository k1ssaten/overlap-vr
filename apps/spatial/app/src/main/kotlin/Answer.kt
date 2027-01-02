@file:JvmName("Answer")

package io.github.haor.overlap

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.haor.overlap.AnswerPublication.Companion.changeAnswer
import io.github.haor.overlap.AnswerPublication.Companion.readAnswer
import io.github.haor.overlap.Foreground.visible
import io.github.haor.overlap.Link.listed
import io.github.haor.overlap.Link.replies
import io.github.haor.overlap.core.Leap
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.PendingSweep
import io.github.haor.overlap.core.TrackedFit
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.turnOf
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.math.PI
import kotlin.math.abs

/** A measurement goes on when the world moves less than this, m and rad. */
private const val MIXED = .03
private const val TURNED = PI / 180

/** Live queries for a caller that must wait for a pending change. */
internal class AnswerRead(private val state: AnswerState) {
    val tracker get() = state.fit.tracker
    val recovered get() = state.fit.recovered
    val survey get() = state.archive.survey
    val sweep get() = state.archive.seen
    val finishing get() = state.capture.finishing
    val revisit get() = state.search.revisit
    val requested get() = state.search.requested
    val report get() = state.search.report
    val attempt get() = state.search.attempt
    val request get() = state.search.requestStatus()
}

/** Only worker signals and job identities can cross a display query or a camera session. */
internal class AnswerJobs(private val state: AnswerState) {
    val sweep get() = state.archive.seen
    val unanswered get() = state.archive.unanswered
    val room get() = state.archive.survey?.summary
    val revisit get() = state.search.revisit
    val lookout get() = state.search.lookout
    val nextLook get() = state.search.nextLook
    val seeking get() = state.search.seeking
    val watching get() = state.search.watching

    // These operations change worker flags only. The work itself must run outside outgoing.
    fun reviewUnanswered(job: SurveyReview) = state.archive.reviewUnanswered(job)
    fun shortLook(work: () -> Unit) = state.search.shortLook(work)
    fun beginWatch(task: Revisit) = state.search.beginWatch(task)
    fun endWatch(task: Revisit, failed: Boolean) = state.search.endWatch(task, failed)
}

/** The application state is reachable only on the receiver of a change. */
internal class AnswerPublication private constructor() {
    val answers = AnswerState()
    val fits = answers.fit
    val archive = answers.archive
    val capture = answers.capture
    val returns = answers.search

    companion object {
        private val writer = AnswerPublication()
        private val reader = AnswerRead(writer.answers)
        val jobs = AnswerJobs(writer.answers)
        private var published by mutableStateOf(writer.answers.view())
        private var depth = 0

        // Link can call back before the outer operation returns.
        val current: AnswerView
            get() = if (Thread.holdsLock(outgoing)) writer.answers.view() else published

        @OptIn(ExperimentalContracts::class)
        inline fun <T> readAnswer(work: AnswerRead.() -> T): T {
            contract { callsInPlace(work, InvocationKind.EXACTLY_ONCE) }
            return synchronized(outgoing) { reader.work() }
        }

        @OptIn(ExperimentalContracts::class)
        inline fun <T> changeAnswer(work: AnswerPublication.() -> T): T {
            contract { callsInPlace(work, InvocationKind.EXACTLY_ONCE) }
            requireOutgoing()
            depth++
            try {
                return writer.work()
            } finally {
                finish()
            }
        }

        private fun finish() {
            if (--depth != 0) return
            val next = writer.answers.view()
            if (next != published) published = next
        }
    }
}

internal val answerView
    get() = AnswerPublication.current

@OptIn(ExperimentalContracts::class)
internal inline fun <T> withAnswer(work: AnswerPublication.() -> T): T {
    contract { callsInPlace(work, InvocationKind.EXACTLY_ONCE) }
    return synchronized(outgoing) { changeAnswer(work) }
}

// Before SteamVR starts, only a fresh observation of the remembered room can restore it.
internal val recoveryList
    get() = Link.session.forRecovery(answerView.room?.fit?.list)

val Hub.remembersRoom: Boolean
    get() {
        val known = answerView.room ?: return false
        val list = Link.session.forRecovery(known.fit.list)
        return list.size >= 2 && known.matches(list)
    }

/** Recent finder evidence for both windows. Empty while there is no verdict. */
val Hub.recallStation
    get() = answerView.recallStation

internal fun Hub.updateRecallStation(): Unit = changeAnswer {
    returns.refreshStation({ cameraService && currentRoom() && !lost }, ::bootTime)
}

/**
 * One outline alone brought the room back: its turn is not checked before another station is seen.
 * Waits for a return in progress. A page that shows a fit takes both from one [answerView].
 */
internal val Hub.approximate
    get() = readAnswer { answerView.approximate }

internal val missing
    get() = answerView.usableFit == null

val Hub.found
    get() = answerView.measurement.fit
/** What the user may be told of the errors, m. The measurement itself does not change with it. */
internal val Hub.readings
    get() = replies.readings
val Hub.locked
    get() = answerView.measurement.count
/** The room that the headset looks for, as it was measured. Nobody knows yet how it is turned. */
internal fun Hub.knownPlan(): Plan? =
    answerView.room?.let { s ->
        s.fit.drawn.map { it.at.p }.takeIf { it.isNotEmpty() }?.let { Plan(it, s.floor, null) }
    }

internal val Hub.windowPlaces
    get() = answerView.measurement.windowPlaces(Link.places)

private fun AnswerPublication.replacing(): (Boolean) -> Unit {
    val key = capture.queueWrite(Link::completedSweep) ?: return {}
    return { ok ->
        withAnswer {
            if (capture.written(key, ok)) Hub.releasePrevious()
        }
    }
}

// Do not let another capture take the result while its last write is pending.
internal val finishingCapture
    get() = readAnswer { finishing }

/** An update of the system has ended the use of the last measurement, and there is no other yet. */
internal val Hub.systemUpdated
    get() = answerView.outdated

internal val Hub.sweepStorage
    get() = answerView.storage

internal val Hub.saved
    get() = answerView.saved

internal val Hub.waitingForList
    get() = answerView.run { pictures?.count != null && measurement.fit == null }

internal val Hub.rejection
    get() = answerView.run {
        pictures?.takeIf { measurement.fit == null && it.rejects(Link.session, bootTime()) }?.rejection
    }

/** A failed fit can still identify the one disputed position, only for the current list. */
internal val Hub.conflictingStation
    get() = answerView.pictures?.takeIf { it.tried === Link.session.guide }?.conflict

/** An offline fit in another tracking frame must first be recognized in this one. */
internal val Hub.placingSweep
    get() = answerView.let {
        it.measurement.fit == null && it.pictures?.placingIn(Link.session, room) == true
    }

internal fun AnswerPublication.saveOffline(record: PendingSweep) {
    archive.savingOffline()
    val written = replacing()
    Remembered.savePending(record, Visit.start) { ok ->
        withAnswer {
            answers.savedOffline(record, ok)
            written(ok)
        }
    }
}

val Hub.resumeUntil
    get() = answerView.resume?.until ?: 0.0

internal val Hub.resumeGuide
    get() = answerView.resume?.fromGuide == true

/** True if a running solver must lose its world before it can save or send stale pictures. */
internal fun Hub.displaced(jump: Leap.Jump? = null): Boolean = changeAnswer {
    // No tracker yet exists to move the old pictures with a jump.
    if (found == null && (jump != null || archive.seen?.reliesOnMap(room) == true))
        archive.dropMapEvidence()
    val by = jump?.by
    // The pictures of a held look are from before this change.
    returns.displaced()
    // Only a change that covers the end of the old world can carry that answer forward.
    val covered = fits.coversBreak(jump)
    val old = fits.takeBefore(jump)?.takeIf { it.first.fits(recoveryList.ifEmpty { Play.layout }) }
    if (old == null) {
        if (covered) return false
        if (found != null && archive.seen?.offline == null) archive.lostPlacement()
        val pending =
            archive.seen?.room == room ||
                returns.revisit?.search?.result != null ||
                measuringStations && !returns.glancing && !returns.watching
        if (pending || capture.left != null) {
            val p = checkNotNull(head)
            if (by == null || norm(sub(by.at(p), p)) > MIXED || abs(turnOf(by.r)[1]) > TURNED) {
                capture.discardInterrupted()
                if (pending) {
                    note("the world has moved while the stations were measured")
                    return true
                }
            } else {
                fits.recordJump(jump)
                if (pending) return false
            }
        }
    }
    val k = old ?: fits.tracker ?: return false
    if (by == null) {
        if (old == null) recheck()
        if (jump != null) note("the world may have moved")
    } else {
        val p = checkNotNull(head)
        k.keep.leap(bootTime(), by)
        note(
            "the world has moved by %.0f mm and %.1f deg: the stations follow"
                .format(1e3 * norm(sub(by.at(p), p)), degrees(turnOf(by.r)[1]))
        )
        renew(k)
    }
    return false
}

internal fun recheck(): Unit = changeAnswer {
    val k = fits.tracker ?: return
    returns.end()
    k.recheck(bootTime())
    Link.changed(recheck = true)
}

internal fun Hub.renew(k: TrackedFit<Found>, rollback: Boolean = false) = changeAnswer {
    val count = maxOf(locked, k.first.count.done)
    Link.changed()
    install(
        k.first.moved(room, k.keep.move),
        k,
        null,
        count,
        if (rollback) Tell.ROLLBACK else Tell.CORRECTION,
    )
}

internal fun Hub.growAnswer(session: StationSession): Boolean = changeAnswer {
    val k = fits.tracker ?: return false
    if (!fits.recovered || archive.survey?.grow(k, session) != true) return false
    renew(k)
    return true
}

internal fun AnswerPublication.install(
    f: Found,
    k: TrackedFit<Found>?,
    crops: RetainedSweep?,
    count: Int,
    why: Tell,
    fromRecovery: Boolean = false,
) {
    if (why == Tell.MEASURED) sinceFit.watched()
    answers.install(f, k, crops, count, why == Tell.MEASURED, fromRecovery)
    if (listed) Link.tell(f, why)
}

internal fun Hub.discardFit(at: Double?, sleep: Boolean, gapAt: Double?) = changeAnswer {
    val gap = gapAt?.takeIf { found == null && !measuringStations }
    val waiting =
        archive.seen?.afterWorldChange(room, gap, answerView.measurement.at.takeIf { sleep && found == null })
    val carry = waiting == null && at != null && currentRoom()
    answers.worldChanged(at, sleep, carry, waiting, ::bootTime)
}

/** Waits for a return in progress. Its published view is too old to decide on a new measurement. */
internal val Hub.relyingOnMap
    get() = readAnswer { answerView.reliesOnMap(room) }

internal fun Hub.resumeFit(): Unit = changeAnswer {
    // The closing lens fit may still be running when the comparison arrives.
    if (found == null) archive.afterSleep(room, ::bootTime, wake, sinceFit)
    if (found == null && !measuringStations) {
        if (archive.crossedGap(room, ::bootTime, sinceFit)) {
            returns.end()
            Link.changed()
            note("same map after a pose gap, keeping the offline measurement")
        }
    }
    if (!fits.checkingSleep) return
    val now = bootTime()
    val old = fits.compared(sinceFit.afterSleep(now, wake.awake(now))) ?: return
    val fit = old.saved.fit ?: return
    val full = archive.survey ?: return
    if (fit.uncertain || !fit.fits(recoveryList) || !full.matches(recoveryList)) return
    val k = old.tracker
    val position = head ?: return
    if (!k.resume(full.known, now, position)) return
    val back = fit.moved(room, Move.NONE)
    restoreAfterSleep(old.saved.copy(fit = back), k)
}

internal fun Hub.restoreAfterSleep(saved: Measurement, k: TrackedFit<Found>) = changeAnswer {
    val back = checkNotNull(saved.fit)
    answers.restoreAfterSleep(saved, k)
    Link.changed(recheck = true)
    // The PC must see the recheck flag before the answer, even on a changed local frame.
    if (pc != null) Link.sendHeads()
    if (listed && !growAnswer(Link.session)) Link.tell(back)
    returns.report?.back(bootTime(), "map")
    note("same map after sleep, keeping the stations until the next sighting")
}

internal fun AnswerPublication.clearMeasurement(retry: RetainedSweep? = null) {
    answers.clear(retry, ::bootTime)
}

/** After the start the stored room changes only here. The next start must not read another one. */
internal fun AnswerPublication.keepRoom(next: Survey?) {
    archive.keepRoom(next)
    if (next == null) Remembered.forget() else Remembered.save(next, Visit.start, replacing())
}

/** The deferred copies wait for the helper. A headset that never finishes needs them the most. */
internal fun Hub.afterVisit(job: SurveyReview) = withAnswer { archive.queueReview(job) }

internal fun Hub.housingFor(list: List<Station>) =
    readAnswer { survey?.housingFor(list) }

/** The room of the last time. A measurement of today is better. */
internal fun Hub.remember() =
    Remembered.load({ record ->
        withAnswer { if (answers.loadPictures(record, ::bootTime)) Link.changed() }
    }, {
        withAnswer { answers.systemChanged() }
    }) { s ->
        withAnswer { if (answers.loadRoom(s)) Link.changed() }
    }

/**
 * The PC has a list only while SteamVR runs. Somebody who opens this app before SteamVR gets the
 * room of the last time with the saved list. The PC still has to confirm that list, see Link.
 */
internal val Hub.mayRecall
    get() = listed || visible || inRoom && recallRoom

/** The app looks for the room of the last time. This stays true in the pauses between two looks. */
internal val Hub.recalling
    get() = mayRecall && remembersRoom

/** A guide or a check in the room has the cameras, or a measurement waits for them. */
internal val Hub.roomBusy
    get() = cameraTurns.asked || inRoom && !recallRoom && !placingSweep

internal fun Hub.releasePrevious(): Unit = changeAnswer {
    val old = answers.closeCapture(room, ::bootTime) ?: return
    capture.preservingInterruption {
        val withdraw = found != null
        answers.restore(old, ::bootTime)
        Link.invalidate(withdraw)
        if (listed) reconcile(layout, different = true) else if (old.provisional) withdrawProvisional()
    }
    if (old.places.isNotEmpty() && locked > 0) {
        Numbers.restore(old.numbers)
        Link.progress("idle", emptyList(), places = old.places)
    }
    if (usableFit != null && listed) {
        replies.deferAnswer()
        if (!lost) Link.sendDue()
    }
    Link.changed()
}

internal val Hub.rechecking
    get() = answerView.rechecking

/** The place of an exact survey holds in this world. A limited one must not replace it. */
internal val Hub.holdsExact
    get() = answerView.holdsExact

internal val Hub.usableFit
    get() = answerView.usableFit

/** Losing a provisional list leaves the original, unbounded measurement intact. */
internal fun Hub.withdrawProvisional(): Unit = changeAnswer {
    if (answers.withdrawProvisional(::bootTime)) Link.invalidate(withdraw = true)
}

/** Return true if the PC must withdraw a fit. Keep recent crops for a corrected list. */
internal fun Hub.reconcile(l: List<Station>, different: Boolean): Boolean = changeAnswer {
    answers.reconcile(room, l, different, ::bootTime) {
        note("the fit no longer matches the station list")
    }
}
