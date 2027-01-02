package io.github.haor.overlap

import android.util.Log
import io.github.haor.overlap.AnswerPublication.Companion.changeAnswer
import io.github.haor.overlap.AnswerPublication.Companion.jobs
import io.github.haor.overlap.AnswerPublication.Companion.readAnswer
import io.github.haor.overlap.Foreground.visible
import io.github.haor.overlap.Link.listed
import io.github.haor.overlap.core.BackdropMemory
import io.github.haor.overlap.core.Cue
import io.github.haor.overlap.core.Guide
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.PendingSweep
import io.github.haor.overlap.core.Progress
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.TrackedFit
import io.github.haor.overlap.core.canReplace
import io.github.haor.overlap.core.conflictingStation
import io.github.haor.overlap.core.corrects
import io.github.haor.overlap.core.exact
import io.github.haor.overlap.core.handSD
import java.util.Locale
import kotlin.math.sqrt

/** A full search lasts this long, s. */
private const val ALONE = 60.0

/** With a survey a full search ends when it meets no station for this long, s. */
private const val VAIN = 10.0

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
                else it.seeing(views, rivals = rivals).also(this::keepRoom)
            }
        }
    if (original == null || prior == null) {
        val result = job.review(source = held.sight) { jobs.sweep === held } ?: return
        // The list can still come. Its answer must use the lens of all pictures.
        withAnswer {
            if (job.current() && archive.seen === held) {
                val record =
                    held.offline?.let { PendingSweep(result.sight, it.count, it.floor, it.headY) }
                // Reprojection can split a group below the number of views needed for a fit.
                if (record?.complete == false) return
                archive.reviewed(held, result.sight, record)
                record?.let(this::saveOffline)
            }
        }
        return
    }
    // lateAnswer only runs networks on retained crops. Never open a camera for a correction.
    fun refine(trial: Sightings): Progress? =
        try {
            lateAnswer(kit, brain, original.list, trial) { job.current() && jobs.sweep === held }
                ?.takeIf { it.corrects(prior.known) }
        } catch (e: Exception) {
            Log.w(TAG, "closed survey fit", e)
            null
        }
    val result = job.review(::refine) { jobs.sweep === held } ?: return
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

internal fun Hub.solveRetained(
    world: String,
    session: StationSession,
    list: List<Station>,
    retry: RetainedSweep,
) {
    fun current() = retry === jobs.sweep && list === layout && room == world && currentRoom()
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
    val attempt = readAnswer { this.attempt }
    note("looks for the stations by itself ($attempt)")
    // The user can look at one station now and at the other one much later.
    val sight = resume(world, start = null) ?: sightings()
    var done = false
    try {
        newMeasure(context, kit, brain, list, sight, quiet = true, wanted = ::wanted).use { m ->
            // Meanwhile one look at a known station cannot help.
            fun vain() =
                sight.groups == 0 && bootTime() - begun > VAIN && jobs.room?.matches(layout) == true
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
        withAnswer {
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
                ?.let(this::keepRoom)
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
