package io.github.haor.overlap

import android.util.Log
import io.github.haor.overlap.Foreground.visible
import io.github.haor.overlap.Link.listed
import io.github.haor.overlap.Link.replies
import io.github.haor.overlap.core.Pose
import io.github.haor.overlap.core.ReturnLog
import io.github.haor.overlap.core.WallsFirst

/** So many short looks may fail before a full search in the background, see [Revisit.misses]. */
private const val MISSES = 16

internal val Hub.seeking
    get() = returns.seeking

internal val Hub.watchesForPlace
    get() = returns.watching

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
    val count = Hub.openings.count
    val seconds = Hub.openings.seconds(bootTime())
    log?.begins()
    try {
        work()
    } finally {
        log?.ends(Hub.openings.count - count, Hub.openings.seconds(bootTime()) - seconds)
    }
}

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
