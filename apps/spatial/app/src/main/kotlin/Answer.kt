@file:JvmName("Answer")

package io.github.haor.overlap

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.haor.overlap.core.Accuracy
import io.github.haor.overlap.core.BackdropMemory
import io.github.haor.overlap.core.Backdrops
import io.github.haor.overlap.core.Cue
import io.github.haor.overlap.core.Guide
import io.github.haor.overlap.core.DriftTracker
import io.github.haor.overlap.core.TrackedFit
import io.github.haor.overlap.core.Leap
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.NoOutput
import io.github.haor.overlap.core.NoUnit
import io.github.haor.overlap.core.Pause
import io.github.haor.overlap.core.PendingSweep
import io.github.haor.overlap.core.Places
import io.github.haor.overlap.core.Pose
import io.github.haor.overlap.core.Progress
import io.github.haor.overlap.core.Recall
import io.github.haor.overlap.core.ReturnLog
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.Standing
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.canReplace
import io.github.haor.overlap.core.conflictingStation
import io.github.haor.overlap.core.corrects
import io.github.haor.overlap.core.exact
import io.github.haor.overlap.core.handSD
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.WallsFirst
import io.github.haor.overlap.core.turnOf
import io.github.haor.overlap.Foreground.visible
import io.github.haor.overlap.Link.listed
import io.github.haor.overlap.Link.replies
import java.util.Locale
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt

/** A full search lasts this long, s. */
private const val ALONE = 60.0
/** So many short looks may fail before a full search in the background, see [Revisit.misses]. */
private const val MISSES = 16
/** With a survey a full search ends when it meets no station for this long, s. */
private const val VAIN = 10.0
/** A measurement goes on when the world moves less than this, m and rad. */
private const val MIXED = .03
private const val TURNED = PI / 180

internal val answers = AnswerState()
internal val fits = answers.fit
internal val archive = answers.archive
internal val capture = answers.capture
internal val returns = answers.search

/** All changes run under outgoing. Link can call back before the outer operation returns. */
internal object AnswerPublication {
    private var published by mutableStateOf(answers.view())
    private var depth = 0

    val current: AnswerView
        get() = if (Thread.holdsLock(outgoing)) answers.view() else published

    fun begin() {
        requireOutgoing()
        depth++
    }

    fun finish() {
        if (--depth != 0) return
        val next = answers.view()
        if (next != published) published = next
    }
}

internal val answerView
    get() = AnswerPublication.current

@OptIn(ExperimentalContracts::class)
internal inline fun <T> changeAnswer(work: () -> T): T {
    contract { callsInPlace(work, InvocationKind.EXACTLY_ONCE) }
    AnswerPublication.begin()
    try {
        return work()
    } finally {
        AnswerPublication.finish()
    }
}

@OptIn(ExperimentalContracts::class)
internal inline fun <T> withAnswer(work: () -> T): T {
    contract { callsInPlace(work, InvocationKind.EXACTLY_ONCE) }
    return synchronized(outgoing) { changeAnswer(work) }
}

// Before SteamVR starts, only a fresh observation of the remembered room can restore it.
internal val recoveryList
    get() = Link.session.forRecovery(archive.survey?.fit?.list)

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

/** Where the stations of the known room are now, also one that no picture has shown yet. */
internal fun Hub.knownBodies(): List<Target> =
    synchronized(outgoing) {
        val k = fits.tracker ?: return emptyList()
        val shape = k.first.bodies.firstOrNull()?.shape ?: archive.survey?.known?.shape
        // One outline alone does not tell the direction well enough to draw the other station.
        if (k.provisional || k.first.others.isNotEmpty()) k.first.bodies
        else k.indices.map { Target(k.keep.body(it), 1.0, true, shape) }
    }

/** One outline alone brought the room back: its turn is not checked before another station is seen. */
internal val Hub.approximate
    get() = answerView.approximate

internal val Hub.seeking
    get() = returns.seeking

internal val Hub.watchesForPlace
    get() = returns.watching

internal val missing
    get() = answerView.usableFit == null

/** Writes one line for each return, also for one that a sleep has ended. */
private fun Hub.followReturn() {
    val now = bootTime()
    val over =
        synchronized(outgoing) {
            returns.followReturn(now, { epoch }, listed, missing) ?: return
        }
    note(over.line(now, Cost.heat()))
}

/** Only one owner has the cameras at a time, so all sessions of this work belong to the return. */
private inline fun counted(log: ReturnLog?, work: () -> Unit) {
    val count = Ml.openings.count
    val seconds = Ml.openings.seconds(bootTime())
    log?.begins()
    try {
        work()
    } finally {
        log?.ends(Ml.openings.count - count, Ml.openings.seconds(bootTime()) - seconds)
    }
}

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

private fun replacing(): (Boolean) -> Unit {
    requireOutgoing()
    val key = capture.queueWrite(Link::completedSweep) ?: return {}
    return { ok ->
        withAnswer {
            if (capture.written(key, ok)) Hub.releasePrevious()
        }
    }
}

// Do not let another capture take the result while its last write is pending.
internal val finishingCapture
    get() = synchronized(outgoing) { capture.finishing }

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

internal fun saveOffline(record: PendingSweep) {
    requireOutgoing()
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

internal fun Hub.renew(k: TrackedFit<Found>, rollback: Boolean = false) {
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

internal fun install(
    f: Found,
    k: TrackedFit<Found>?,
    crops: RetainedSweep?,
    count: Int,
    why: Tell,
    fromRecovery: Boolean = false,
) {
    requireOutgoing()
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

internal val Hub.relyingOnMap
    get() = answerView.let { it.byMap || it.pictures?.reliesOnMap(room) == true }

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

internal fun Hub.restoreAfterSleep(saved: Measurement, k: TrackedFit<Found>) {
    val back = checkNotNull(saved.fit)
    answers.restoreAfterSleep(saved, k)
    Link.changed(recheck = true)
    // The PC must see the recheck flag before the answer, even on a changed local frame.
    if (pc != null) Link.sendHeads()
    if (listed && !growAnswer(Link.session)) Link.tell(back)
    returns.report?.back(bootTime(), "map")
    note("same map after sleep, keeping the stations until the next sighting")
}

internal fun clearMeasurement(retry: RetainedSweep? = null) {
    requireOutgoing()
    answers.clear(retry, ::bootTime)
}

/** After the start the stored room changes only here. The next start must not read another one. */
internal fun keepRoom(next: Survey?) {
    requireOutgoing()
    archive.keepRoom(next)
    if (next == null) Remembered.forget() else Remembered.save(next, Visit.start, replacing())
}

/** The deferred copies wait for the helper. A headset that never finishes needs them the most. */
internal fun Hub.afterVisit(job: SurveyReview) = withAnswer { archive.queueReview(job) }

internal fun Hub.housingFor(list: List<Station>) =
    synchronized(outgoing) { archive.survey?.housingFor(list) }

/** A new survey can use an undisputed placement as a check, never a recovered or stale one. */
internal fun Hub.referenceFor(world: String, list: List<Station>, eye: DoubleArray): Standing? =
    synchronized(outgoing) {
        val k = fits.tracker ?: return null
        val old = answerView.measurement.fit ?: return null
        if (
            room != world ||
                old.room != world ||
                old.uncertain ||
                !old.canCheck(list) ||
                fits.recovered ||
                k.provisional ||
                k.checking ||
                !k.keep.exact ||
                !k.keep.undisputed
        )
            return null
        old.standing(k.keep.error(bootTime(), eye))
    }

internal fun Hub.finishVisit(s: RetainedSweep, job: SurveyReview) {
    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
    val held: RetainedSweep
    val original =
        withAnswer {
            held = archive.beginReview(s) ?: return
            answerView.measurement.fit
        }
    val prior =
        withAnswer {
            val old = archive.survey?.takeIf { it.fit === original && job.current() && archive.seen === held }
            // The answer came before the last pictures. The rest of this work can take ten seconds.
            old?.let {
                val memory = job.surroundings()
                val views = memory.around(it.known.bodies, fits.changes)
                val rivals = memory.unlisted(it.known.bodies, held.sight.spotted, fits.changes)
                if (views.all { group -> group.isEmpty() } && rivals.isEmpty()) it
                else it.seeing(views, rivals = rivals).also(::keepRoom)
            }
        }
    if (original == null || prior == null) {
        val result = job.review(source = held.sight) { archive.seen === held } ?: return
        // The list can still come. Its answer must use the lens of all pictures.
        withAnswer {
            if (job.current() && archive.seen === held) {
                val record =
                    held.offline?.let { PendingSweep(result.sight, it.count, it.floor, it.headY) }
                // Reprojection can split a group below the number of views needed for a fit.
                if (record?.complete == false) return
                archive.reviewed(held, result.sight, record)
                record?.let(::saveOffline)
            }
        }
        return
    }
    // lateAnswer only runs networks on retained crops. Never open a camera for a correction.
    fun refine(trial: Sightings): Progress? =
        try {
            lateAnswer(kit, brain, original.list, trial) { job.current() && archive.seen === held }
                ?.takeIf { it.corrects(prior.known) }
        } catch (e: Exception) {
            Log.w(TAG, "closed survey fit", e)
            null
        }
    val result = job.review(::refine) { archive.seen === held } ?: return
    withAnswer {
        if (
            !job.current() || archive.seen !== held ||
                answerView.measurement.fit !== original || archive.survey !== prior
        )
            return
        val change = result.corrected
        val ready = result.survey(prior, fits.changes)
        if (change != null) {
            val fit = ready.fit
            val known = ready.known
            val position = head ?: return
            if (!fit.fits(layout.ifEmpty { Play.layout })) return
            val tracker = TrackedFit(fit, known, original.at, position, tracking = sinceFit)
            val oldTracker = fits.tracker?.keep ?: return
            val now = bootTime()
            if (!tracker.keep.estimate(now, position).canReplace(oldTracker.estimate(now, position)))
                return
            Link.changed()
            install(fit, tracker, held.freshRetry(sight = result.sight), locked, Tell.CORRECTION)
            note(
                "camera-free correction: ${known.shape.name}, hand SD %.1f mm"
                    .format(1e3 * known.handSD)
            )
        }
        keepRoom(ready)
    }
}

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

/** The walls alone may still bring the room back. [since]: when the networks were ready to be built. */
internal fun Hub.wallsMayFind(first: WallsFirst, since: Double): Boolean {
    if (!recalling || roomBusy || !missing) return false
    val task = returns.revisit
    if (task != null && (task.byMap || !task.search.canPlace)) return false
    val now = bootTime()
    return first.waits(
        now,
        since,
        wake.opensIn(now),
        task?.firstAllowed ?: Double.NaN,
        task?.walls ?: 0,
    )
}

/** A guide or a check in the room has the cameras, or a measurement waits for them. */
internal val Hub.roomBusy
    get() = cameraTurns.asked || inRoom && !recallRoom && !placingSweep

/** What needs no user: the answer for a list that came late, and a look after a sleep. */
internal fun Hub.scheduleBackgroundWork() {
    followReturn()
    withAnswer {
        updateRecallStation()
        replies.expire()
        if (returns.expired(bootTime())) Link.changed()
        // A cancelled visit can own the only reference to a pair of image crops.
        capture.expire(::bootTime)
        if (measuringStations) return
        // The user can stay in the finished room for longer than the crops are kept.
        archive.expire(::bootTime)
    }
    val held = archive.seen
    held?.pending?.let { job ->
        tryStartHelper { finishVisit(held, job) }
        return
    }
    archive.unanswered?.let { job ->
        tryStartHelper { archive.reviewUnanswered(job) }
        return
    }
    if (pc != null && !mayRecall) return
    val session = Link.session
    val list = session.forRecovery(archive.survey?.fit?.list)
    if (list.size < 2) return
    val world = room
    // A remembered room is never a list for a new measurement. The current sweep goes first.
    val retry =
        synchronized(outgoing) {
            val aligned = replies.fits && !rechecking
            archive.seen?.takeIf { it.retry(session, world, usableFit, aligned) }
        }
    if (
        retry == null &&
            !roomBusy &&
            mayRecall &&
            (archive.seen == null || found != null || placingSweep) &&
            recall(world, list)
    )
        return
    if (session !== Link.session || !listed) return
    // A compatible placement stays in force while a new list uses the very same crops.
    if (found != null && retry == null) {
        val k =
            synchronized(outgoing) {
                val current = fits.tracker ?: return
                // Two bodies without their surroundings can be too rough for the PC for ever.
                current.takeUnless {
                    it.keep.lost || fits.recovered && returns.revisit == null && it.needsSurvey
                }
            }
        if (inRoom || pc == null) return
        if (k == null) {
            if (
                !visible &&
                    !Updates.pauseRecall &&
                    !session.provisional &&
                    bootTime() > returns.nextLook &&
                    camerasMayOpen()
            )
                tryStartHelper { counted(synchronized(outgoing) { returns.report }) { lookAlone(world, list) } }
        } else if (
            !visible &&
                (k.byMap ||
                    say == "aligned" ||
                    say == "relook" ||
                    say == "slept" ||
                    say == "glance" ||
                    say == "remeasure") && inView(k) && camerasMayOpen()
        )
            tryStartHelper { returns.shortLook { glance(world, k) } }
        else if (session.guide.size > 2 && !Updates.pauseRecall && say == "aligned") {
            val look = synchronized(outgoing) {
                if (returns.revisit != null || returns.requested || fits.tracker !== k) return
                Link.looks.plan(k, found ?: return, session, track.now(), bootTime())
            } ?: return
            if (Cost.heat()?.let { it < 3 } == true && camerasMayOpen()) tryStartHelper {
                inspectStation(world, session, k, look)
            }
        }
        return
    }
    if (retry != null) {
        synchronized(outgoing) { if (!retry.due(list, bootTime())) return }
        if (!camerasMayOpen()) return
        tryStartHelper { solveRetained(world, session, list, retry) }
    } else if (
        !inRoom &&
            !visible &&
            !waitingForList &&
            !Updates.pauseRecall &&
            !Link.session.provisional &&
            bootTime() > returns.nextLook &&
            camerasMayOpen()
    ) {
        tryStartHelper { counted(synchronized(outgoing) { returns.report }) { lookAlone(world, list) } }
    }
}

internal fun Hub.inspectStation(
    world: String,
    session: StationSession,
    k: TrackedFit<Found>,
    look: StationLooks.Look,
) {
    returns.shortLook {
        inspect(look) {
            !inRoom && pc != null && !Updates.pauseRecall && say == "aligned" &&
                Link.session === session && room == world &&
                synchronized(outgoing) {
                    fits.tracker === k && found === look.fit &&
                        returns.revisit == null && !returns.requested && currentRoom()
                } && (visible || !inView(k))
        }
    }
}

internal fun Hub.solveRetained(
    world: String,
    session: StationSession,
    list: List<Station>,
    retry: RetainedSweep,
) {
    fun current() = retry === archive.seen && list === layout && room == world && currentRoom()
    if (!current() || !camerasMayOpen()) return
    var conflict: String? = null
    var rejection: Rejection? = null
    var completed = false
    try {
        val p =
            lateAnswer(
                kit,
                brain,
                list,
                retry.sight,
                rejected = { rejection = it },
                wanted = ::current,
            )
        if (!current()) {
            note("late answer cancelled: pictures, list or room changed")
            return
        }
        if (p == null && rejection == null) return
        completed = true
        val bad = retry.sight.conflictingStation(layoutOf(list))
        if (bad != null && (p == null || retry.sight.misplaced(p) != bad)) {
            // A diagnostic can veto an untrustworthy diagonal. It cannot authorize a fit.
            if (!session.provisional) {
                conflict = list[bad].id
                note("the retained sweep disagrees with listed station ${bad + 1}")
            }
            return
        }
        if (p != null) {
            if (!p.trackable || p.known?.exact == false) {
                val verdict = if (p.trackable) "limited" else "rejected"
                val sd = p.known?.handSD?.times(1000)
                val horizontal = p.known?.initialVariance?.let { sqrt(it) * 1000 }
                note(
                    "late answer $verdict: total hand SD %.2f mm, horizontal %.2f mm, unverified=%s, cost/pair %.2f"
                        .format(Locale.ROOT, sd, horizontal, p.unverified, p.lateFit?.costPerReading)
                )
            }
            if (!p.trackable) rejection = Rejection.ACCURACY
            else if (!answer(world, list, p, retry.sight, retry.surroundings)) {
                completed = cameraReady()
                note(
                    "late answer not installed: ready=$completed current=${current()} exact=$holdsExact"
                )
            }
        }
    } finally {
        withAnswer {
            if (current()) {
                archive.solved(retry, list, bootTime(), completed, rejection, conflict)
                if (completed) Link.changed()
            }
        }
    }
}

// A second body must go through the joint solve, even when the precise network alone
// would already see the edge of its predicted outline.
private fun TrackedFit<Found>.forLook(): Map<Int, Move> {
    requireOutgoing()
    val station = returns.revisit?.search?.result?.best?.stations?.singleOrNull()
    return due(if (station != null) station..station else indices, ::bootTime)
}

internal fun Hub.inView(k: TrackedFit<Found>): Boolean {
    val pose = track.now() ?: return false
    if (!calm(pose)) return false
    return synchronized(outgoing) { k.forLook() }.any { k.glance.shows(pose, it.value) }
}

/** Use a short look at known stations to correct drift during play. */
internal fun Hub.glance(world: String, k: TrackedFit<Found>) {
    val keep = k.keep
    val epoch: Int
    val reach: Double
    val memory: Survey?
    val learn: Set<Int>
    val bodies =
        synchronized(outgoing) {
            if (fits.tracker !== k) return
            epoch = keep.epoch
            reach = keep.reach
            // A room placement can be refined by DriftTracker before the finder gets its turn.
            memory =
                archive.survey.takeIf {
                    returns.revisit?.search?.result == null || returns.revisit?.checkingRoom == true
                }
            learn =
                if (
                    returns.revisit == null &&
                        !k.provisional &&
                        !k.checking &&
                        (k.first === memory?.fit || k.first.others.isEmpty())
                )
                    keep.canLearn(bootTime())
                else emptySet()
            k.forLook()
        }
    val go = {
        alive &&
            !visible &&
            listed &&
            room == world &&
            synchronized(outgoing) { fits.tracker === k && keep.epoch == epoch } &&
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
                synchronized(outgoing) {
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

fun Hub.tried(world: String) =
    listed &&
        !placingSweep &&
        answerView.pictures?.let {
            (it.room == world || it.needsPlacement(world)) && it.tried === layout
        } == true

/** Let the helper try the corrected list before the guide starts the cameras again. */
fun Hub.correcting() =
    synchronized(outgoing) {
        found == null && archive.seen != null && listed && layout.size >= 2 && !tried(room)
    }

private fun Hub.tryStartHelper(work: () -> Unit) {
    if (!cameraTurns.look()) return
    Thread(
            {
                try {
                    work()
                } catch (_: InterruptedException) {} catch (e: Throwable) {
                    if (e !is Exception && e !is LinkageError) throw e
                    Log.e(TAG, "helper", e)
                    note("help ended: $e")
                } finally {
                    cameraTurns.end()
                }
            },
            "helper",
        )
        .start()
}

/** After sleep, measure again while the user looks around. */
internal fun Hub.lookAlone(world: String, list: List<Station>) {
    fun wanted() =
        alive &&
            room == world &&
            !visible &&
            !Updates.pauseRecall &&
            listed &&
            (list === layout || stillGood(list, layout)) &&
            mayUseCamera()
    if (!wanted() || !camerasMayOpen()) return
    val begun = bootTime()
    val attempt = synchronized(outgoing) { returns.attempt }
    note("looks for the stations by itself ($attempt)")
    // The user can look at one station now and at the other one much later.
    val sight = resume(world, start = null) ?: sightings()
    var done = false
    try {
        newMeasure(context, kit, brain, list, sight, quiet = true, wanted = ::wanted).use { m ->
            // Meanwhile one look at a known station cannot help.
            fun vain() =
                sight.groups == 0 && bootTime() - begun > VAIN && archive.survey?.matches(layout) == true
            while (
                wanted() && !m.ended && m.problem == null && bootTime() - begun < ALONE && !vain()
            ) {
                Thread.sleep(200)
                if (!wanted() || m.ended) break
                progress("quiet")
                val p = m.progress()
                if (!p.steady || p.stations.count { it.seen >= Guide.PICTURES } < 2) continue
                m.report().forEach { note("alone: $it") }
                done = true
                answer(world, list, p, sight, m.surroundings() ?: sight.backdrops)
                return
            }
            note("nothing found: ${m.problem ?: m.report()[0]}")
        }
    } finally {
        progress("idle")
        // Two places without an answer may disagree. One alone cannot.
        if (!done && sight.groups == 1) leave(world, sight, fromGuide = false)
        synchronized(outgoing) {
            if (world == room) returns.rest(bootTime())
        }
    }
}

/**
 * Withdraw an answer with a new revision before showing fewer places. Undo publishes another
 * revision, never an old packet.
 */
internal fun Hub.withdrawStation(start: VisitStart, at: DoubleArray): () -> Unit = changeAnswer {
    val world = room
    val numbers = Numbers.snapshot()
    val result = answerView.measurement
    val tracker = fits.tracker
    val remembered = archive.survey
    val pictures = archive.seen
    val complete = start.complete
    val answered = start.answered
    val restoreGuide = Link.restorePoint()
    if (complete) {
        capture.withdraw(start, world)
        Remembered.withdraw(start)
    }
    clearMeasurement()
    archive.startCapture()
    start.complete = false
    start.answered = false
    Link.invalidate(withdraw = result.fit != null)
    Numbers.restore(numbers.filter { distance2(it, at) >= .25 })
    Link.changed()
    return {
        changeAnswer undo@{
            if (room != world || !currentRoom()) return@undo
            Numbers.restore(numbers)
            val fit = result.fit
            // A changed list needs its own solve. Never put a stale assignment on the wire.
            val restored =
                answers.undoRemoval(result, tracker, pictures, remembered) {
                    Link.session.guide.ifEmpty { Play.layout }
                }
            if (!restored) return@undo
            start.complete = complete
            start.answered = answered
            if (complete) {
                val record = pictures?.offline
                if (record != null) saveOffline(record)
                else if (remembered != null) keepRoom(remembered)
            }
            restoreGuide()
            if (fit != null && listed) Link.tell(fit)
            Link.changed()
        }
    }
}

/** What the guide has seen, also without a list. */
fun Hub.keep(
    world: String,
    sight: Sightings,
    cue: Cue,
    surroundings: BackdropMemory = sight.backdrops,
    rejected: List<Station>? = null,
) =
    withAnswer {
        if (world != room || !currentRoom()) return@withAnswer
        // MORE can precede publication of this cue. The previous preview can still have one place.
        val places = cue.finishedPlaces()
        if (places.size < 2) return@withAnswer
        if (found == null) {
            // A user can finish at MORE, before the guide publishes the fit.
            val record =
                if (
                    capture.replacing ||
                        rejected != null ||
                        Link.session.measurement == null ||
                        archive.seen?.offline != null
                )
                    PendingSweep(sight, places.size, floor, head?.get(1) ?: Double.NaN, surroundings)
                else null
            archive.keepSweep(world, sight, rejected, record)
            if (record != null) {
                sinceFit.watched()
                saveOffline(record)
            }
        }
        fits.keepPlaces(places, bootTime())
    }

fun Hub.sightings() = kit.sightings(memory.eyes, memory.calibration)

fun Hub.leave(world: String, sight: Sightings, fromGuide: Boolean = true) =
    withAnswer {
        if (world == room) capture.leave(world, sight, fromGuide, ::bootTime)
    }

internal fun Hub.releasePrevious() {
    requireOutgoing()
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

/** Every exit, including cancellation and a worker error, releases the old measurement here. */
internal fun Hub.finishCapture(world: String, unfinished: Sightings?) =
    withAnswer {
        answers.finishSweep(world, room)
        releasePrevious()
        // Resume belongs to this attempt, even when cancellation restored a working fit.
        if (unfinished != null && unfinished.groups > 0) leave(world, unfinished)
    }

/** Take the pictures once, after the previous camera session has released them. */
internal fun Hub.resume(world: String, start: VisitStart?): Sightings? =
    withAnswer {
        val now = bootTime()
        if (start == null && capture.left?.fromGuide == true) return@withAnswer null
        val numbers = Numbers.snapshot()
        val old =
            if (start == null) capture.left?.resume(world, now) else start.take(capture.left, world, now)
        if (start != null && !start.complete) {
            val withdraw = found != null
            answers.beginCapture(start, room, windowPlaces, Link.session.provisional, numbers)
            Link.invalidate(withdraw)
        }
        capture.discardInterrupted()
        if (old == null) {
            if (start != null) Link.progress("idle", emptyList(), places = emptyList())
            return@withAnswer null
        }
        val cameras = memory.calibration
        // The lens of a first visit may not be stored yet when the user goes on at once.
        val own = cameras == null && old.calibration?.verified == true
        val sight =
            if (own || old.calibration === cameras) old
            else
                sightings().also {
                    it.adopt(old)
                    it.backdrops.keep(old.backdrops)
                }
        note("goes on with ${sight.groups} places")
        sight
    }

fun Hub.answer(
    world: String,
    list: List<Station>,
    p: Progress,
    sight: Sightings,
    /** The next return to this room can come at once, also before any later calculation. */
    surroundings: BackdropMemory,
    bodies: List<Target> = bodiesOf(p),
): Boolean {
    // The pictures exist. The wait after a pause is for opening the cameras only.
    // A list received after the sweep bypasses the guide's final check.
    if (!cameraReady() || !p.trackable) return false
    // Send the fit even if the PC gets the answer before the next tracking update.
    val excluded = sight.misplaced(p)
    val known = p.known?.let { if (excluded == null) it else it.without(excluded) }
    val sd = sqrt(known?.initialVariance ?: 0.0)
    fun reliable(stations: List<Station>) =
        if (excluded == null) stations else stations.filterIndexed { k, _ -> k != excluded }
    val confirmed = sight.confirmedViews(p)
    val marks = confirmed.keys.map { Target(p.stations[it].body, 1.0, true, p.shape) }
    val f =
        Found(
            world,
            reliable(answerOf(list, p)),
            othersOf(list, p).map(::reliable),
            p.margin,
            reliable(list),
            sd,
            bodies = bodies + marks,
            confirmed = confirmed.mapKeys { list[it.key].id },
            hand = known?.handSpread,
            seasoned = sight.seasoned,
            misplaced = excluded?.let { list[it].id },
            at = bootTime(),
        )
    withAnswer {
        if (!cameraService || room != world || !currentRoom()) return false
        val limited = known?.exact == false
        if (limited && holdsExact) return false
        val current = layout.ifEmpty { Play.layout }
        val held = archive.seen?.takeIf { it.sight === sight }
        val until = held?.until ?: Double.POSITIVE_INFINITY
        // A disconnect, levelling or a newly identified generation can race the solver.
        if (!answers.accepts(f, list, current, sight)) return false
        val provisional = Link.session.provisional
        val incomplete = held?.offline?.let { list.size < it.count } == true
        val deadline =
            if (incomplete) until else Link.session.deadline(bootTime(), until, sight.groups)
        if (held?.needsPlacement(world) == true) {
            val record = checkNotNull(held.offline)
            if (provisional || known == null || !p.steady || known.seen.size < 2) return false
            val views = surroundings.around(known.bodies)
            // A late fit alone says nothing about the current tracking frame.
            val rivals =
                if (incomplete) surroundings.unlisted(known.bodies)
                else surroundings.unlisted(known.bodies, p.spotted, emptyList())
            val previous =
                Survey(f.moved("", Move.NONE), known, record.floor, record.headY, views, rivals = rivals)
            val pending = archive.preparePlacement(previous, held, list)
            val now = bootTime()
            val tracker =
                if (previous.matches(list)) pending.onMap(f, previous, now, head, sinceFit)
                else null
            if (tracker != null) {
                val placed = archive.place(pending, Link.session, now)
                if (placed.until.isFinite()) keepRoom(previous)
                floorAgain(record.floor)
                val saved =
                    Measurement(f.count.done, tracker.keep.seen, f, f.shown.filter { it.seen > 0 })
                restoreAfterSleep(saved, tracker)
                return true
            }
            // A changed survey needs its own placement. Its station indices may also differ.
            val withdraw = found != null
            clearMeasurement(pending)
            if (withdraw) Link.invalidate(withdraw = true)
            Link.changed()
            note("offline measurement fitted, waiting for the current room")
            return true
        }
        if (held == null && staysWith(f, p)) return true
        val k = head?.let { p0 -> known?.let { TrackedFit(f, it, bootTime(), p0, tracking = sinceFit) } }
        val crops =
            RetainedSweep(
                world,
                sight,
                deadline,
                list,
                offline = held?.offline?.takeIf { provisional || incomplete },
            )
        returns.end()
        returns.saw(f.bodies.size)
        head?.let { y ->
            known
                ?.takeIf { !provisional && !incomplete && p.steady && it.seen.size >= 2 }
                // The next return to this room starts from the best survey of it.
                ?.takeUnless {
                    limited && archive.survey?.let { s -> s.known.exact && s.fit.fits(current) } == true
                }
                ?.let {
                    Survey(
                        f,
                        it,
                        floor,
                        y[1],
                        surroundings.around(it.bodies, fits.changes),
                        mapFrame?.stationary,
                        surroundings.unlisted(it.bodies, p.spotted, fits.changes),
                    )
                }
                ?.let(::keepRoom)
        }
        if (capture.replacing && archive.survey == null) {
            // A complete fit may have no saved surroundings yet.
            val record =
                PendingSweep(sight, f.bodies.size, floor, head?.get(1) ?: Double.NaN, surroundings)
            install(
                f,
                k,
                crops.freshRetry(offline = record, until = Double.POSITIVE_INFINITY),
                f.bodies.size,
                Tell.MEASURED,
            )
            saveOffline(record)
        } else install(f, k, crops, f.bodies.size, Tell.MEASURED)
    }
    if (!sight.unverified && sight.calibration == null) p.eyes?.let { memory.eyes = it }
    return true
}

/**
 * The user has measured again in the same world. If the earlier answer is clearly better and the new
 * one does not speak against it, the whole earlier one stays in force: places, room and surroundings.
 * The PC gets it once more, as the end of this visit. Only the lens of this visit is learned, see
 * [afterVisit].
 */
internal fun Hub.staysWith(next: Found, p: Progress): Boolean {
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
    synchronized(outgoing) {
        archive.survey?.takeIf { it.fit === answerView.measurement.fit }
            ?.let { p.corrects(it.known) } != false
    }

internal val Hub.rechecking
    get() = answerView.rechecking

/** The place of an exact survey holds in this world. A limited one must not replace it. */
internal val Hub.holdsExact
    get() = answerView.holdsExact

internal val Hub.usableFit
    get() = answerView.usableFit

internal class Estimate(
    val error: DriftTracker.Estimate,
    val surveySD: Double,
    val age: Double,
    val accuracy: Accuracy?,
)

internal fun Hub.estimate(): Estimate? {
    requireOutgoing()
    val k = fits.tracker?.keep ?: return null
    val position = head ?: return null
    val t = bootTime()
    return Estimate(k.estimate(t, position), k.surveySD, t - k.seen, k.accuracy(t, position))
}

/** The names of the stations that a look would help most with, see [DriftTracker.unseen]. */
internal fun Hub.unseen(): List<String> {
    requireOutgoing()
    return fits.tracker?.let { it.first.namesAt(it.unseen) }.orEmpty()
}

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

/**
 * The user asks for a look. Good places stay in force: only the next check of them comes sooner.
 */
fun Hub.lookNow() {
    synchronized(outgoing) {
        note("the user asks for a look")
        answers.requestLook(::bootTime)
        Link.changed()
    }
}

private fun mappedStation(pose: Pose) =
    synchronized(outgoing) { fits.tracker?.takeIf { it.byMap && !it.keep.lost }?.shows(pose) }

/**
 * While waiting for the other station the first one can still get normal DriftTracker checks. The same
 * holds after a gap: DriftTracker looks where the stations were, this looks wherever they are now.
 */
private fun Hub.recall(world: String, list: List<Station>): Boolean {
    val manual: Boolean
    val waiting: Boolean
    val gone: Boolean
    val failed: Boolean
    val task =
        withAnswer {
            val full = archive.survey ?: return false
            if (world != room || list !== recoveryList || measuringStations) return true
            gone = found == null || fits.tracker?.keep?.lost == true
            waiting =
                gone || fits.tracker?.checking == true || fits.tracker?.provisional == true ||
                    fits.tracker?.keep?.needsRecall == true
            // DriftTracker was faster.
            if (!waiting && returns.revisit?.search?.result == null) returns.end()
            manual = waiting && returns.due(bootTime())
            // Let DriftTracker check a known station even while automatic room searches rest.
            if (!manual && Updates.pauseRecall) return false
            if (!waiting && returns.revisit == null) return false
            if (returns.revisit == null && !full.matches(list)) return false
            (returns.revisit
                    ?: returns.begin(
                        full,
                        fits.tracker?.keep?.disputed == true,
                        onMap = if (relyingOnMap) ::mappedStation else null,
                    ))
                .also { failed = it.misses >= MISSES && (it.met || !it.search.canPlace) }
        }
    task.trigger.missing = gone
    if (gone) {
        val now = bootTime()
        val log = synchronized(outgoing) { returns.reportReturn(now, displaySince) { epoch } }
        if (
            returns.lookout.holds(now, true) &&
                !Updates.pauseRecall &&
                cameraReady() &&
                !lost
        ) {
            tryStartHelper { counted(log) { watch(world, task, log) } }
            return true
        }
    }
    // A late map can complete a short look between two camera sessions.
    if (
        !manual &&
            !task.byMap &&
            task.search.waitingForMap &&
            task.survey.stationary != null &&
            mapFrame != null
    ) {
        val search = task.search.resume()
        if (
            search.confirmMap(task.survey.stationary, mapFrame, bootTime()) != null &&
                camerasMayOpen()
        ) {
            withAnswer {
                if (owns(world, task))
                    conclude(world, task, null, search, false, task.firstAllowed, returns.report)
            }
            return true
        }
    }
    val pose = track.now() ?: return true
    if (task.trigger.due(pose, manual, task.search, ::camerasMayOpen)) {
        // Repeated weak outlines may never identify a station. Give DriftTracker its normal check
        // instead of spending another finder session on the same mount.
        if (task.byMap && !manual && failed && listed && !visible && !inRoom) {
            val k = synchronized(outgoing) { fits.tracker } ?: return true
            if (inView(k)) {
                task.trigger.attempted(pose)
                task.trigger.tryStation(pose, task.search)
                return false
            }
        }
        val log = synchronized(outgoing) { returns.report }
        tryStartHelper { counted(log) { recover(world, task, pose, manual, log) } }
        return true
    }
    // The survey can be of no use, for example after a station got another mount. Between the
    // short looks a full search must get its turn, or nothing would ever come back.
    if (gone && failed && bootTime() > returns.nextLook) return false
    return gone || task.byMap || !task.checkingRoom && task.search.expected(pose)
}

/**
 * Look for the known place with open cameras until it is back, see [Lookout]. This begins as soon as
 * the display is on. The networks load while the cameras must still stay closed.
 */
internal fun Hub.watch(world: String, task: Revisit, log: ReturnLog) {
    val began = epoch
    val first = task.search.result
    val begun = bootTime()
    val owner =
        object : Held {
            @Volatile var shown = false

            // A list that has come late can place the saved pictures without any camera.
            private fun open() =
                returns.lookout.holds(bootTime(), missing) &&
                    owns(world, task) &&
                    archive.seen?.retry(Link.session, world, usableFit, replies.fits && !rechecking) != true

            override fun awake() = alive && epoch == began && room == world && mayUseCamera()

            override fun wanted() =
                !roomBusy &&
                    mayRecall &&
                    !Updates.pauseRecall &&
                    awake() &&
                    synchronized(outgoing) { open() }

            override fun begins() {
                shown = true
                if (task.firstAllowed.isNaN()) task.firstAllowed = bootTime()
                if (first == null) progress("quiet")
            }

            override fun settle(search: Recall): Recall? {
                if (!wanted() || !camerasMayOpen()) return null
                return withAnswer {
                    if (!open()) return null
                    conclude(world, task, first, search, false, begun, log)
                    task.search.resume().takeIf { open() }
                }
            }

            override fun missed(pictures: Int, met: Boolean, body: Boolean) =
                synchronized(outgoing) {
                    if (returns.revisit === task) task.missed(bootTime(), pictures, met, body)
                }

            override fun wallsMissed() {
                task.walls++
            }
        }
    if (!owner.wanted()) return
    var problem: String? = null
    try {
        returns.beginWatch(task)
        val look =
            HeldLook(
                context,
                kit,
                brain,
                track,
                returns.lookout,
                task.trigger,
                task.search,
                wallSurvey = task.survey.takeUnless { task.byMap },
                log,
                owner,
            )
        look.use {
            while (it.going) {
                if (owner.shown) recallSight = it.progress()
                Thread.sleep(25)
            }
        }
        problem = look.problem
        // The cameras are closed and both workers have joined. Use a stronger observation
        // already in flight without another exposure or a wait for the next wall.
        val previous = task.search
        val correction =
            if (problem != null) null
            else look.correction(previous)?.takeIf { owner.awake() && camerasMayOpen() }
        withAnswer {
            if (returns.revisit === task && missing) task.search = task.search.after(look.rest())
            else if (
                correction != null &&
                    epoch == began &&
                    owns(world, task) &&
                    task.search === previous &&
                    task.survey === archive.survey
            )
                conclude(world, task, previous.result, correction, false, begun, log)
        }
    } catch (e: Throwable) {
        if (e !is InterruptedException) problem = "$e"
        throw e
    } finally {
        returns.endWatch(task, problem != null)
        recallSight = null
        if (owner.shown) {
            synchronized(outgoing) { returns.tried(bootTime()) }
            if (first == null) progress("idle")
        }
        if (!returns.lookout.lasts(bootTime())) note("recall: short looks from now on")
    }
}

internal fun Hub.recover(
    world: String,
    task: Revisit,
    pose: Pose,
    manual: Boolean,
    log: ReturnLog?,
) {
    fun wanted() =
        alive &&
            !roomBusy &&
            mayRecall &&
            (manual || !Updates.pauseRecall) &&
            room == world &&
            returns.revisit === task &&
            mayUseCamera()
    if (!wanted() || !camerasMayOpen()) return
    if (task.search.result == null) brain.hold()
    var probes = true
    synchronized(outgoing) {
        if (returns.revisit !== task) return
        probes = task.trigger.attempted(pose)
        if (task.firstAllowed.isNaN()) task.firstAllowed = bootTime()
    }
    val first = task.search.result
    val search = task.search.resume()
    val begun = bootTime()
    try {
        if (first == null) progress("quiet")
        val automatic = search.canPlace && !manual
        // Where the head was at the last picture. It can turn while the look waits for calm.
        var seenFrom = pose
        if (automatic && probes && !task.byMap) {
            val reader = Backdrops(search.rig)
            val probe = Places.Probe()
            try {
                val view = roomView(context, track, reader, ::wanted, probe)
                if (view == null) {
                    // The finder would get no better pictures now.
                    if (task.trigger.blank(pose)) return
                    seenFrom = track.now() ?: pose
                } else {
                    seenFrom = view.pose
                    task.trigger.saw(view.pose)
                    if (!wanted()) probe.stop("cancelled")
                    else {
                        probe.reason = "read"
                        search.room(reader.read(view), floor, probe)
                            ?: search.confirmMap(
                                task.survey.stationary,
                                mapFrame,
                                bootTime(),
                                probe,
                            )
                    }
                }
            } finally {
                note(probe.line(bootTime() - begun))
            }
        }
        // Only a failed room check needs the networks. A new room should not start
        // a continuous search merely because the user looks at a blank wall.
        var pictures = 0
        if (!automatic || task.trigger.tryStation(seenFrom, search)) {
            if (!wanted() || !camerasMayOpen()) return
            val finder =
                CameraMeasure(
                    context,
                    kit,
                    brain,
                    track,
                    null,
                    Sightings(search.rig),
                    true,
                    ::wanted,
                    ::camerasMayOpen,
                    search,
                )
            finder.use { m ->
                while (wanted() && !m.ended && bootTime() - begun < 20) {
                    recallSight = m.progress()
                    Thread.sleep(25)
                }
                note("recall: ${m.problem ?: m.report().first()}")
            }
            pictures = finder.finderPictures ?: return
        }
        if (!wanted() || !camerasMayOpen()) return
        withAnswer {
            if (!owns(world, task)) return
            log?.looked(pictures)
            task.missed(bootTime(), pictures, search.met, search.sawBody)
            conclude(world, task, first, search, manual, begun, log)
        }
    } finally {
        recallSight = null
        synchronized(outgoing) { returns.tried(bootTime()) }
        if (first == null) progress("idle")
    }
}

/** False: another search, a change of world or of the list has overtaken this one. */
internal fun Hub.owns(world: String, task: Revisit) =
    returns.revisit === task &&
        !roomBusy &&
        recoveryList.size >= 2 &&
        currentRoom() &&
        world == room &&
        (pc == null || mayRecall) &&
        task.survey.matches(recoveryList) &&
        cameraService

/** Publish what a look has found, or tell why not. Only [owns] permits this. */
internal fun Hub.conclude(
    world: String,
    task: Revisit,
    first: Recall.Result?,
    search: Recall,
    manual: Boolean,
    begun: Double,
    log: ReturnLog?,
) {
    requireOutgoing()
    val position = head ?: return
    val result = search.result
    if (search.conflict) {
        note("recall: a station is not where the survey had it")
        returns.conflict()
        keepRoom(task.survey.afterPush(search.pushedStation, Link.session.measurement))
        clearMeasurement()
        Link.invalidate(withdraw = true)
        return
    }
    if (first?.byRoom == true && result?.paired != true) {
        // One background check only. A lone outline must not replace the room.
        returns.end()
        fits.tracker?.keep?.ask(bootTime())
        return
    }
    if (result == null) {
        if (!manual) task.trigger.missed()
        // Commit only the geometry of an uncancelled first look.
        if (search.hasView) task.search = search.resume()
        return
    }
    if (result === first) return
    // Tracking or the measurement may have changed while the walls were compared.
    if (result.confirmedBy != null && (result.confirmedBy !== mapFrame || task.survey !== archive.survey))
        return
    val candidate = task.survey.place(world, result, recoveryList, at = bootTime())
    val old = fits.tracker
    val preferMap = old?.preferMap(task.survey.known, result, bootTime(), position) == true
    if ((preferMap || placingSweep || old?.keep?.needsRecall == true) && !result.paired) {
        // No placement was published. Keep the first burst and allow more room probes.
        task.search = search.resume(awaitPair = true)
        return
    }
    // After a gap the old places can be right, or wrong by any amount.
    val unsure = old != null && (old.keep.lost || old.checking)
    val far =
        unsure && candidate?.anotherWorld(checkNotNull(found), position, result.sd) == true
    fun rememberStation() {
        // A move detected by the cameras can be later than both the map and the collected views.
        if (far || archive.survey !== task.survey || archive.seen?.offline != null) return
        val views =
            if (!task.pairOnly && (task.search.canPlace || task.checkingRoom))
                search.extended(frameSince) { note(it) }
            else null
        task.survey.updated(result, mapFrame?.stationary, views)?.let(::keepRoom)
    }
    if (
        !result.byRoom &&
            old != null &&
            unsure &&
            !old.keep.lost &&
            !old.provisional &&
            (!old.byMap || preferMap) &&
            !far &&
            candidate != null
    ) {
        // A lone body tells less than DriftTracker, which knows where to look.
        if (!result.exact && !old.byMap) return
        val off = candidate.unmoved(checkNotNull(found), position)
        if (off != null) {
            rememberStation()
            returns.end()
            old.unmoved(bootTime(), result.best.stations.first())
            sinceFit.watched()
            returns.saw(result.best.stations.size)
            Link.changed()
            note(
                "recall: the room did not move, off by %.0f mm, in %.2f s"
                    .format(1e3 * off, bootTime() - begun)
            )
            return
        }
    }
    if (preferMap) return
    returns.observed(task, search, result.paired)
    val pending = archive.seen?.takeIf { found == null && it.needsPlacement(world) }
    if (pending != null && !pending.placingIn(Link.session, world)) return
    if ((task.pairOnly || pending != null) && !result.paired) return
    if (candidate == null) return
    if (pending != null) {
        archive.place(pending, Link.session, bootTime()) { placed ->
            if (placed.until.isFinite())
                keepRoom(task.survey.updated(result, mapFrame?.stationary) ?: task.survey)
        }
    } else rememberStation()
    val f =
        if (far) {
            renameWorld("recall")
            candidate.moved(room, Move.NONE)
        } else candidate
    val k =
        TrackedFit(f, search.placed(result), bootTime(), position, result, tracking = sinceFit)
    if (result.byRoom) {
        // Keep the trigger's last pose. Only a later view of a station needs the finder.
        returns.foundByRoom(task, search)
        note("room found without networks in %.2f s".format(bootTime() - task.firstAllowed))
    }
    val count = if (result.exact) f.count.done else result.best.stations.size
    install(f, k, null, count, Tell.MEASURED, fromRecovery = true)
    log?.back(bootTime(), result)
    note("recovery accepted")
    if (result.paired) floorAgain(task.survey.floor + result.best.by.p[1])
    returns.saw(result.best.stations.size, result.paired)
    Link.changed()
    note(
        "recall%s: %d stations, %d ways, error %.0f mm in %.2f s"
            .format(
                if (result.exact) " by the surroundings" else "",
                locked,
                1 + f.others.size,
                k.keep.error(bootTime(), position) * 1000,
                bootTime() - begun,
            )
    )
}
