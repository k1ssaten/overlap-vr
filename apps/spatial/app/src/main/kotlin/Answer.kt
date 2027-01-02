@file:JvmName("Answer")

package io.github.haor.overlap

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.haor.overlap.core.Accuracy
import io.github.haor.overlap.core.AskedLook
import io.github.haor.overlap.core.BackdropMemory
import io.github.haor.overlap.core.Backdrops
import io.github.haor.overlap.core.Cue
import io.github.haor.overlap.core.Guide
import io.github.haor.overlap.core.Keep
import io.github.haor.overlap.core.Kept
import io.github.haor.overlap.core.Leap
import io.github.haor.overlap.core.Lookout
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
import io.github.haor.overlap.core.Spotted
import io.github.haor.overlap.core.Standing
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.Wake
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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

internal enum class Rejection { LIST, ACCURACY }

/**
 * What was seen in one world of the headset. With it the answer for a list of stations that comes
 * later needs no new look.
 */
internal data class Seen(
    val room: String,
    val sight: Sightings,
    val until: Double = Double.POSITIVE_INFINITY,
    val tried: List<Station>? = null,
    val pending: ClosedSurvey? = null,
    val offline: PendingSweep? = null,
    val conflict: String? = null,
    val placing: Boolean = false,
    val rejection: Rejection? = null,
    private val gapAt: Double? = null,
    private val measuredBeforeSleep: Double? = null,
    private val mapRoom: String? = null,
) {
    // The pictures can cross a world change. The answer calculated in the old world cannot.
    fun afterWorldChange(
        previous: String? = null,
        gap: Double? = null,
        measuredAt: Double? = null,
    ) =
        if (offline == null || until.isFinite()) null
        else
            copy(
                sight = offline.sight,
                pending = null,
                tried = null,
                placing = false,
                gapAt = gap?.takeIf { room == previous && offline.complete },
                // The sleep clock can advance repeatedly before the next display interval.
                measuredBeforeSleep =
                    if (measuredAt == null || !offline.complete) null
                    else measuredBeforeSleep ?: measuredAt.takeIf { room == previous },
                mapRoom = null,
            )

    // A fresh map comparison must cover this gap and every transition since the sweep.
    fun acrossGap(world: String, now: Double, tracking: Pause): Seen? {
        val start = gapAt ?: return null
        if (room == world || tracking.afterSleep(now, now - start) != Pause.Room.FOUND) return null
        return copy(room = world, tried = null, placing = false)
    }

    fun reliesOnMap(world: String) = mapRoom == world || gapAt != null && room == world

    // The list can come minutes after the only fresh comparison. Keep the pictures in their
    // original frame so that ordinary placement is available at every step.
    fun afterSleep(world: String, now: Double, wake: Wake, tracking: Pause): Seen {
        if (measuredBeforeSleep == null || mapRoom != null) return this
        return when (tracking.afterSleep(now, wake.awake(now))) {
            Pause.Room.UNKNOWN -> this
            Pause.Room.FOUND -> copy(mapRoom = world)
            else -> withoutMap()
        }
    }

    fun withoutMap() =
        if (measuredBeforeSleep == null) this else copy(measuredBeforeSleep = null, mapRoom = null)

    fun onMap(
        fit: Found,
        full: Survey,
        now: Double,
        position: DoubleArray?,
        tracking: Pause,
    ): Kept<Found>? {
        val at = measuredBeforeSleep ?: return null
        if (mapRoom != fit.room || position == null || fit.uncertain) return null
        return Kept(fit, full.known, at, position, tracking = tracking).takeIf {
            it.resume(full.known, now, position)
        }
    }

    fun needsPlacement(world: String) = room != world && offline != null

    // Sleep can cancel the final lens fit before it rebuilds the surroundings in sight.
    val surroundings
        get() = offline?.surroundings ?: sight.backdrops

    fun rejects(session: StationSession, now: Double) =
        rejection != null &&
            tried != null &&
            tried === session.measurement &&
            session.settledFor(offline?.count ?: 2, now)

    fun placingIn(session: StationSession, world: String) =
        placing && needsPlacement(world) && tried != null && tried === session.measurement

    // Give the user time to put the headset on. The correction clock starts at recognition.
    fun placed(session: StationSession, now: Double): Seen {
        val partial = session.guide.size < checkNotNull(offline).count
        return copy(
            placing = false,
            measuredBeforeSleep = null,
            mapRoom = null,
            until = if (partial) until else session.deadline(now, until, sight.groups),
        )
    }

    fun reusable(world: String, now: Double, previous: Found, next: List<Station>) =
        (room == world || needsPlacement(world)) &&
            now < until &&
            (!until.isFinite() || previous.canRefit(next))

    fun retry(
        session: StationSession,
        world: String,
        fit: Found? = null,
        confirmed: Boolean = false,
    ): Boolean {
        if (!session.needsSolve(tried)) return false
        val foreign = room != world
        if (foreign && (!needsPlacement(world) || session.provisional)) return false
        // Old-frame crops cannot refine the current placement. Keep even a pending map check
        // through small corrections. In the capture frame, wait for the PC's confirmation.
        // Compare with the installed list so successive small corrections still accumulate.
        if (
            fit != null && fit.room == world && tried === fit.list &&
                (foreign || confirmed && until.isFinite()) &&
                !session.provisional && !requested && rejection == null && conflict == null &&
                sameSurvey(fit.list, session.live, distance = CORRECTION_LIMIT)
        )
            return false
        return true
    }

    private var interruptedList: List<Station>? = null
    private var interruptedAt = Double.NEGATIVE_INFINITY
    private var delay = .0
    private var requested = false

    fun due(list: List<Station>, now: Double) =
        list !== interruptedList || now - interruptedAt >= if (requested) 1.0 else delay

    fun request() {
        requested = true
    }

    fun afterSolve(
        list: List<Station>,
        now: Double,
        completed: Boolean,
        rejection: Rejection?,
        conflict: String?,
    ): Seen {
        if (completed)
            return copy(
                tried = list,
                conflict = conflict,
                placing = false,
                rejection = if (conflict != null) Rejection.LIST else rejection,
            )
        delay = if (list !== interruptedList) 5.0 else min(delay * 2, 60.0)
        interruptedList = list
        interruptedAt = now
        requested = false
        return this
    }
}

/** A full search lasts this long, s; the pause after it grows from REST. */
private const val ALONE = 60.0
private const val REST = 20.0
/** So many short looks may fail before a full search in the background, see [Revisit.misses]. */
private const val MISSES = 16
/** With a survey a full search ends when it meets no station for this long, s. */
private const val VAIN = 10.0
/** How long a measurement that the user has left can go on, s. */
private const val LEFT = 180.0
/** A measurement goes on when the world moves less than this, m and rad. */
private const val MIXED = .03
private const val TURNED = PI / 180

private var kept: Kept<Found>? = null
/** The last full measurement, also one from before the start of the app. */
private var survey by mutableStateOf<Survey?>(null)
// Before SteamVR starts, only a fresh observation of the remembered room can restore it.
private val recoveryList
    get() = Link.session.forRecovery(survey?.fit?.list)

val Hub.remembersRoom
    get() = recoveryList.size >= 2 && survey?.matches(recoveryList) == true

/** Recent finder evidence for both windows. Empty while there is no verdict. */
var Hub.recallStation by mutableStateOf("")
    private set

@Volatile private var revisit: Revisit? = null
    set(value) {
        field = value
        Hub.recallStation = ""
    }

internal fun Hub.updateRecallStation() {
    requireOutgoing()
    val sight = revisit?.takeUnless { it.checkingRoom }?.sight
    if (!cameraService || !currentRoom() || lost) sight?.clear()
    recallStation = sight?.at(bootTime()).orEmpty()
}

/** Where the stations of the known room are now, also one that no picture has shown yet. */
internal fun Hub.knownBodies(): List<Target> =
    synchronized(outgoing) {
        val k = kept ?: return emptyList()
        val shape = k.first.bodies.firstOrNull()?.shape ?: survey?.known?.shape
        // One outline alone does not tell the direction well enough to draw the other station.
        if (k.provisional || k.first.others.isNotEmpty()) k.first.bodies
        else k.indices.map { Target(k.keep.body(it), 1.0, true, shape) }
    }

/** One outline alone brought the room back: its turn is not checked before another station is seen. */
internal val Hub.approximate
    get() = synchronized(outgoing) { kept?.provisional == true }

// Small, measured changes of tracking frame while the survey is in progress.
private val changes = ArrayDeque<Leap.Jump>()

/** Use it with the lock of `outgoing`. */
internal val asked = AskedLook()
internal val Hub.seeking
    get() = asked.on || revisit?.let { !it.checkingRoom && !it.byMap } == true
private var recovered = false
/** The answer in the world before a jump, until the jump is measured, and when that was. */
private var before: Kept<Found>? = null
private var beforeAt = 0.0
/** The measurement at work is only a short look at known stations. */
@Volatile private var glancing = false

/** The cameras stay open because the place is missing. This gives way to all other work. */
@Volatile private var watching = false
internal val Hub.watchesForPlace
    get() = watching

private val lookout = Lookout()
/** What the time of [lookout] belongs to: this wear of the headset and this stream. */
private var searchOf: Pair<Long, Boolean>? = null
/** The log of the return in progress. */
private var report: ReturnLog? = null
private var reportOf = 0L
private var reported = Double.NaN

private val missing
    get() = measurement.fit == null || kept?.keep?.lost == true

/** Writes one line for each return, also for one that a sleep has ended. */
private fun Hub.followReturn() {
    val now = bootTime()
    val over =
        synchronized(outgoing) {
            val search = epoch to listed
            if (!missing || search != searchOf) {
                searchOf = search
                lookout.renew(now)
            }
            val r = report ?: return
            if (!r.over(missing, epoch == reportOf)) return
            if (!missing) r.back(now, "other")
            report = null
            r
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

private fun Hub.reportReturn(now: Double): ReturnLog {
    requireOutgoing()
    report?.let {
        return it
    }
    // The first search after the display went on includes the time until it could begin.
    val on = displaySince
    val wake = on.isFinite() && on != reported
    reported = on
    reportOf = epoch
    val cause = if (!wake) "lost" else if (epoch == 0L) "start" else "wake"
    return ReturnLog(cause, if (wake) on else now, now).also { report = it }
}

// The guide may have a count and a time before the PC supplies the list for a fit.
internal data class Measurement(
    val count: Int = 0,
    val at: Double = 0.0,
    val fit: Found? = null,
    val places: List<Station> = emptyList(),
) {
    constructor(places: List<Station>, at: Double, fit: Found? = null) :
        this(places.size, at, fit, places)

    fun windowPlaces(live: List<Station>) = if (count > 0) places else live

    /** Extra views can widen a sweep. Use them only if every measured station is still complete. */
    fun updated(spotted: List<Spotted>): Measurement? {
        val left = spotted.filter { it.enoughAlone }.mapNotNull { it.body }.toMutableList()
        val latest =
            places.map { station ->
                val i = left.indexOfFirst { near(station.at, it) }
                if (i < 0) return null
                Station("", 0, left.removeAt(i), number = station.number)
            }
        return copy(places = latest)
    }
}

private var measurement by mutableStateOf(Measurement())
val Hub.found
    get() = measurement.fit
/** What the user may be told of the errors, m. The measurement itself does not change with it. */
internal val Hub.readings
    get() = replies.readings
val Hub.locked
    get() = measurement.count
/** The room that the headset looks for, as it was measured. Nobody knows yet how it is turned. */
internal fun Hub.knownPlan(): Plan? =
    survey?.let { s ->
        s.fit.drawn.map { it.at.p }.takeIf { it.isNotEmpty() }?.let { Plan(it, s.floor, null) }
    }

internal val Hub.windowPlaces
    get() = measurement.windowPlaces(Link.places)

@Volatile private var seen: Seen? = null

internal enum class SweepStorage {
    NONE,
    SAVING,
    SAVED,
    FAILED,
    PREVIOUS,
}

/** Keep the old room out of the guide until the replacement is saved or the capture ends. */
internal data class PreviousMeasurement(
    val visit: VisitStart,
    val world: String,
    val result: Measurement,
    val tracker: Kept<Found>?,
    val remembered: Survey?,
    val pictures: Seen?,
    val storage: SweepStorage,
    val recovered: Boolean,
    val places: List<Station> = emptyList(),
    val provisional: Boolean = false,
    val numbers: List<DoubleArray> = emptyList(),
    val writes: Int = 0,
    val closed: Boolean = false,
    val capture: Any = Any(),
) {
    fun restore(current: String, now: Double): PreviousMeasurement? {
        // A failed first visit still has useful pictures in memory.
        if (
            visit.complete &&
                (!closed ||
                    writes > 0 ||
                    result.fit == null && remembered == null && pictures == null)
        )
            return null
        if (world == current) return this
        val waiting = pictures?.afterWorldChange()
        return copy(
            result = waiting?.offline?.let { Measurement(it.count, now) } ?: Measurement(),
            tracker = null,
            pictures = waiting,
            storage = if (waiting == null) SweepStorage.NONE else storage,
            recovered = false,
            places = emptyList(),
            numbers = emptyList(),
        )
    }
}

// The guide has exclusive use of the cameras from resume to finishCapture.
private var previous: PreviousMeasurement? = null

// The first pair finishes the visit. A later look can queue another write before the
// first one returns. Keep the old room until any write succeeds or all of them fail.
private fun replacing(): (Boolean) -> Unit {
    requireOutgoing()
    val old = previous ?: return {}
    if (!old.visit.complete) {
        old.visit.complete = true
        Link.completedSweep()
    }
    previous = old.copy(writes = old.writes + 1)
    return { ok ->
        synchronized(outgoing) {
            val active = previous
            if (active?.capture === old.capture) {
                if (ok) {
                    previous = null
                    loadRoom = false
                } else {
                    previous = active.copy(writes = active.writes - 1)
                    if (active.closed) Hub.releasePrevious()
                }
            }
        }
    }
}

// Do not let another capture take the result while its last write is pending.
internal val finishingCapture
    get() = synchronized(outgoing) { previous?.closed == true }

/** An update of the system has ended the use of the last measurement, and there is no other yet. */
private var outdated by mutableStateOf(false)
internal val Hub.systemUpdated
    get() = outdated

private var storage by mutableStateOf(SweepStorage.NONE)
internal val Hub.sweepStorage
    get() = storage

internal val Hub.saved
    get() =
        when (storage) {
            SweepStorage.SAVED -> true
            SweepStorage.FAILED,
            SweepStorage.PREVIOUS -> false
            SweepStorage.SAVING -> null
            SweepStorage.NONE -> true.takeIf { found != null }
        }

internal val Hub.waitingForList
    get() = seen?.offline != null && found == null

internal val Hub.rejection
    get() = seen?.takeIf { found == null && it.rejects(Link.session, bootTime()) }?.rejection

/** A failed fit can still identify the one disputed position, only for the current list. */
internal val Hub.conflictingStation
    get() = seen?.takeIf { it.tried === Link.session.guide }?.conflict

/** An offline fit in another tracking frame must first be recognized in this one. */
internal val Hub.placingSweep
    get() = found == null && seen?.placingIn(Link.session, room) == true

private fun saveOffline(record: PendingSweep) {
    requireOutgoing()
    storage = SweepStorage.SAVING
    outdated = false
    val written = replacing()
    Remembered.savePending(record, Visit.start) { ok ->
        synchronized(outgoing) {
            val result = if (ok) SweepStorage.SAVED else SweepStorage.FAILED
            val old = previous
            if (seen?.offline === record && storage == SweepStorage.SAVING) storage = result
            else if (old?.pictures?.offline === record && old.storage == SweepStorage.SAVING)
                previous = old.copy(storage = result)
            written(ok)
        }
    }
}

/** Pictures can cross a short interruption, but never a change of tracking world. */
internal class Unfinished(
    private val world: String,
    private val sight: Sightings,
    at: Double,
    val fromGuide: Boolean = true,
) {
    val until = at + LEFT

    fun resume(room: String, now: Double) = sight.takeIf { room == world && now < until }
}

private var left by mutableStateOf<Unfinished?>(null)

val Hub.resumeUntil
    get() = left?.until ?: 0.0

internal val Hub.resumeGuide
    get() = left?.fromGuide == true

/** True if a running solver must lose its world before it can save or send stale pictures. */
internal fun Hub.displaced(jump: Leap.Jump? = null): Boolean {
    requireOutgoing()
    // No tracker yet exists to move the old pictures with a jump.
    if (found == null && (jump != null || seen?.reliesOnMap(room) == true))
        seen = seen?.withoutMap()
    val by = jump?.by
    // The pictures of a held look are from before this change.
    if (revisit?.let { it.search.hasView || it.checkingRoom || it.held } == true) revisit = null
    // Only a change that covers the end of the old world can carry that answer forward.
    val covered = jump != null && jump.from < beforeAt
    val old = before?.takeIf { covered && it.first.fits(recoveryList.ifEmpty { Play.layout }) }
    if (jump != null) before = null
    if (old == null) {
        if (covered) return false
        if (found != null && seen?.offline == null) seen = null
        val pending =
            seen?.room == room ||
                revisit?.search?.result != null ||
                measuringStations && !glancing && !watching
        if (pending || left != null) {
            val p = checkNotNull(head)
            if (by == null || norm(sub(by.at(p), p)) > MIXED || abs(turnOf(by.r)[1]) > TURNED) {
                left = null
                if (pending) {
                    note("the world has moved while the stations were measured")
                    return true
                }
            } else {
                changes.addLast(jump)
                if (changes.size > 16) {
                    changes.removeFirst()
                    changes[0] = Leap.Jump(null, changes[0].from)
                }
                if (pending) return false
            }
        }
    }
    val k = old ?: kept ?: return false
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

internal fun recheck() {
    requireOutgoing()
    val k = kept ?: return
    revisit = null
    k.recheck(bootTime())
    Link.changed(recheck = true)
}

private fun Hub.renew(k: Kept<Found>, rollback: Boolean = false) {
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

internal fun Hub.growAnswer(session: StationSession): Boolean {
    requireOutgoing()
    val k = kept ?: return false
    if (!recovered || survey?.grow(k, session) != true) return false
    renew(k)
    return true
}

private fun install(f: Found, k: Kept<Found>?, crops: Seen?, count: Int, why: Tell) {
    requireOutgoing()
    val at =
        if (
            why == Tell.MEASURED &&
                (crops == null || seen?.sight !== crops.sight || measurement.at == 0.0)
        )
            f.at
        else measurement.at
    if (why == Tell.MEASURED) sinceFit.watched()
    measurement = Measurement(count, at, f, f.shown.filter { it.seen > 0 })
    kept = k
    seen = crops ?: seen?.takeIf { it.offline != null }
    if (listed) Link.tell(f, why)
}

// While the screen is off the old fit cannot be sent, used by a solver or read by the guide.
private class Sleeping(val saved: Measurement, val tracker: Kept<Found>)

private var sleeping: Sleeping? = null

internal fun Hub.discardFit(at: Double?, sleep: Boolean, gapAt: Double?) {
    requireOutgoing()
    // The sleep clock can advance again while the display stays off.
    val saved = if (sleep) kept?.let { Sleeping(measurement, it) } ?: sleeping else null
    if (at != null) beforeAt = at
    val gap = gapAt?.takeIf { found == null && !measuringStations }
    val waiting =
        seen?.afterWorldChange(room, gap, measurement.at.takeIf { sleep && found == null })
    clearMeasurement(waiting, kept.takeIf { waiting == null && at != null && currentRoom() })
    sleeping = saved.takeIf { waiting == null }
}

internal val Hub.relyingOnMap
    get() = synchronized(outgoing) { kept?.byMap == true || seen?.reliesOnMap(room) == true }

internal fun Hub.resumeFit() {
    requireOutgoing()
    // The closing lens fit may still be running when the comparison arrives.
    if (found == null) seen = seen?.afterSleep(room, bootTime(), wake, sinceFit)
    if (found == null && !measuringStations) {
        seen?.acrossGap(room, bootTime(), sinceFit)?.let {
            seen = it
            revisit = null
            Link.changed()
            note("same map after a pose gap, keeping the offline measurement")
        }
    }
    val old = sleeping ?: return
    val now = bootTime()
    val same = sinceFit.afterSleep(now, wake.awake(now))
    if (same == Pause.Room.UNKNOWN) return
    sleeping = null
    if (same != Pause.Room.FOUND || found != null) return
    val fit = old.saved.fit ?: return
    val full = survey ?: return
    if (fit.uncertain || !fit.fits(recoveryList) || !full.matches(recoveryList)) return
    val k = old.tracker
    val position = head ?: return
    if (!k.resume(full.known, now, position)) return
    val back = fit.moved(room, Move.NONE)
    restoreAfterSleep(old.saved.copy(fit = back), k)
}

private fun Hub.restoreAfterSleep(saved: Measurement, k: Kept<Found>) {
    val back = checkNotNull(saved.fit)
    measurement = saved
    kept = k
    recovered = true
    revisit = null
    Link.changed(recheck = true)
    // The PC must see the recheck flag before the answer, even on a changed local frame.
    if (pc != null) Link.sendHeads()
    if (listed && !growAnswer(Link.session)) Link.tell(back)
    report?.back(bootTime(), "map")
    note("same map after sleep, keeping the stations until the next sighting")
}

private fun clearMeasurement(retry: Seen? = null, previous: Kept<Found>? = null) {
    requireOutgoing()
    sleeping = null
    measurement = retry?.offline?.let { Measurement(it.count, bootTime()) } ?: Measurement()
    kept = null
    revisit = null
    recovered = false
    before = previous
    seen = retry
    left = null
    restartLooks()
}

private var looks = 0
@Volatile private var nextLook = 0.0

/** After the start the stored room changes only here. The next start must not read another one. */
private fun keepRoom(next: Survey?) {
    requireOutgoing()
    survey = next
    storage = SweepStorage.NONE
    outdated = false
    if (next == null) Remembered.forget() else Remembered.save(next, Visit.start, replacing())
}

/** A visit without an answer, from which only the cameras can be learned. */
@Volatile private var unanswered: ClosedSurvey? = null

/** The deferred copies wait for the helper. A headset that never finishes needs them the most. */
internal fun Hub.afterVisit(job: ClosedSurvey) {
    synchronized(outgoing) {
        val s = seen
        if (!job.current()) return
        if (s != null && s.sight === job.sight) seen = s.copy(pending = job) else unanswered = job
    }
}

internal fun Hub.housingFor(list: List<Station>) =
    synchronized(outgoing) { survey?.housingFor(list) }

/** A new survey can use an undisputed placement as a check, never a recovered or stale one. */
internal fun Hub.referenceFor(world: String, list: List<Station>, eye: DoubleArray): Standing? =
    synchronized(outgoing) {
        val k = kept ?: return null
        val old = measurement.fit ?: return null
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

private fun Hub.finishVisit(s: Seen, job: ClosedSurvey) {
    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
    val held = s.copy(pending = null)
    val original =
        synchronized(outgoing) {
            if (seen !== s) return
            seen = held
            measurement.fit
        }
    val prior =
        synchronized(outgoing) {
            val old = survey?.takeIf { it.fit === original && job.current() && seen === held }
            // The answer came before the last pictures. The rest of this work can take ten seconds.
            old?.let {
                val memory = job.surroundings()
                val views = memory.around(it.known.bodies, changes)
                val rivals = memory.unlisted(it.known.bodies, held.sight.spotted, changes)
                if (views.all { group -> group.isEmpty() } && rivals.isEmpty()) it
                else it.seeing(views, rivals = rivals).also(::keepRoom)
            }
        }
    if (original == null || prior == null) {
        val result = job.review(source = held.sight) { seen === held } ?: return
        // The list can still come. Its answer must use the lens of all pictures.
        synchronized(outgoing) {
            if (job.current() && seen === held) {
                val record =
                    held.offline?.let { PendingSweep(result.sight, it.count, it.floor, it.headY) }
                // Reprojection can split a group below the number of views needed for a fit.
                if (record?.complete == false) return
                seen = held.copy(sight = result.sight, offline = record)
                record?.let(::saveOffline)
            }
        }
        return
    }
    // lateAnswer only runs networks on retained crops. Never open a camera for a correction.
    fun refine(trial: Sightings): Progress? =
        try {
            lateAnswer(kit, brain, original.list, trial) { job.current() && seen === held }
                ?.takeIf { it.corrects(prior.known) }
        } catch (e: Exception) {
            Log.w(TAG, "closed survey fit", e)
            null
        }
    val result = job.review(::refine) { seen === held } ?: return
    synchronized(outgoing) {
        if (!job.current() || seen !== held || measurement.fit !== original || survey !== prior)
            return
        val change = result.corrected
        val ready = result.survey(prior, changes)
        if (change != null) {
            val fit = ready.fit
            val known = ready.known
            val position = head ?: return
            if (!fit.fits(layout.ifEmpty { Play.layout })) return
            val tracker = Kept(fit, known, original.at, position, tracking = sinceFit)
            val oldTracker = kept?.keep ?: return
            val now = bootTime()
            if (!tracker.keep.estimate(now, position).canReplace(oldTracker.estimate(now, position)))
                return
            Link.changed()
            install(fit, tracker, held.copy(sight = result.sight), locked, Tell.CORRECTION)
            AnchorLog.corrected(original, fit)
            note(
                "camera-free correction: ${known.shape.name}, hand SD %.1f mm"
                    .format(1e3 * known.handSD)
            )
        }
        keepRoom(ready)
    }
}

// A disk read started at launch can finish just after the user asks for a new survey.
private var loadRoom = true

/** The room of the last time. A measurement of today is better. */
internal fun Hub.remember() =
    Remembered.load({ record ->
        synchronized(outgoing) {
            if (!loadRoom) return@synchronized
            // A new process always has a new tracking frame. The user can press Start before
            // this read completes. The disk result then belongs to the suspended measurement.
            val loaded = Seen("", record.sight, offline = record)
            val result = Measurement(record.count, bootTime())
            val old = previous
            if (old != null) {
                if (old.pictures == null && old.remembered == null && old.result.fit == null)
                    previous =
                        old.copy(pictures = loaded, result = result, storage = SweepStorage.SAVED)
            } else if (seen == null && survey == null && found == null) {
                seen = loaded
                storage = SweepStorage.SAVED
                measurement = result
                Link.changed()
            }
        }
    }, {
        synchronized(outgoing) { if (loadRoom) outdated = true }
    }) { s ->
        synchronized(outgoing) {
            if (!loadRoom) return@synchronized
            val old = previous
            if (old != null) {
                if (old.remembered == null) previous = old.copy(remembered = s)
            } else if (survey == null) survey = s
            Link.changed()
        }
    }

/**
 * The PC has a list only while SteamVR runs. Somebody who opens this app before SteamVR gets the
 * room of the last time with the saved list. The PC still has to confirm that list, see Link.
 */
private val Hub.mayRecall
    get() = listed || visible || inRoom && recallRoom

/** The app looks for the room of the last time. This stays true in the pauses between two looks. */
internal val Hub.recalling
    get() = mayRecall && remembersRoom

/** The walls alone may still bring the room back. [since]: when the networks were ready to be built. */
internal fun Hub.wallsMayFind(first: WallsFirst, since: Double): Boolean {
    if (!recalling || roomBusy || !missing) return false
    val task = revisit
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
private val Hub.roomBusy
    get() = cameraTurns.asked || inRoom && !recallRoom && !placingSweep

/** What needs no user: the answer for a list that came late, and a look after a sleep. */
internal fun Hub.mind() {
    followReturn()
    synchronized(outgoing) {
        updateRecallStation()
        replies.expire()
        if (asked.expired(bootTime())) Link.changed()
        // A cancelled visit can own the only reference to a pair of image crops.
        if (left?.let { bootTime() >= it.until } == true) left = null
        if (measuringStations) return
        // The user can stay in the finished room for longer than the crops are kept.
        if (seen?.let { it.pending == null && bootTime() >= it.until } == true) seen = null
    }
    val held = seen
    held?.pending?.let { job ->
        help { finishVisit(held, job) }
        return
    }
    unanswered?.let { job ->
        help {
            unanswered = null
            job.review { true }
        }
        return
    }
    if (pc != null && !mayRecall) return
    val session = Link.session
    val list = session.forRecovery(survey?.fit?.list)
    if (list.size < 2) return
    val world = room
    // A remembered room is never a list for a new measurement. The current sweep goes first.
    val retry =
        synchronized(outgoing) {
            val aligned = replies.fits && !rechecking
            seen?.takeIf { it.retry(session, world, usableFit, aligned) }
        }
    if (
        retry == null &&
            !roomBusy &&
            mayRecall &&
            (seen == null || found != null || placingSweep) &&
            recall(world, list)
    )
        return
    if (session !== Link.session || !listed) return
    // A compatible placement stays in force while a new list uses the very same crops.
    if (found != null && retry == null) {
        val k =
            synchronized(outgoing) {
                val current = kept ?: return
                // Two bodies without their surroundings can be too rough for the PC for ever.
                current.takeUnless {
                    it.keep.lost || recovered && revisit == null && it.needsSurvey
                }
            }
        if (inRoom || pc == null) return
        if (k == null) {
            if (
                !visible &&
                    !Updates.pauseRecall &&
                    !session.provisional &&
                    bootTime() > nextLook &&
                    camerasMayOpen()
            )
                help { counted(synchronized(outgoing) { report }) { lookAlone(world, list) } }
        } else if (
            !visible &&
                (k.byMap ||
                    say == "aligned" ||
                    say == "relook" ||
                    say == "slept" ||
                    say == "glance" ||
                    say == "remeasure") && inView(k) && camerasMayOpen()
        )
            help {
                glancing = true
                try {
                    glance(world, k)
                } finally {
                    glancing = false
                }
            }
        else if (session.guide.size > 2 && !Updates.pauseRecall && say == "aligned") {
            val look = synchronized(outgoing) {
                if (revisit != null || asked.on || kept !== k) return
                Link.looks.plan(k, found ?: return, session, track.now(), bootTime())
            } ?: return
            if (Cost.heat()?.let { it < 3 } == true && camerasMayOpen()) help {
                glancing = true
                try {
                    inspect(look) {
                        !inRoom && pc != null && !Updates.pauseRecall && say == "aligned" &&
                            Link.session === session && room == world &&
                            synchronized(outgoing) {
                                kept === k && found === look.fit && revisit == null && !asked.on && currentRoom()
                            } && (visible || !inView(k))
                    }
                } finally {
                    glancing = false
                }
            }
        }
        return
    }
    if (retry != null) {
        synchronized(outgoing) { if (!retry.due(list, bootTime())) return }
        if (!camerasMayOpen()) return
        help {
            fun current() = retry === seen && list === layout && room == world && currentRoom()
            if (!current() || !camerasMayOpen()) return@help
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
                    return@help
                }
                if (p == null && rejection == null) return@help
                completed = true
                val bad = retry.sight.conflictingStation(layoutOf(list))
                if (bad != null && (p == null || retry.sight.misplaced(p) != bad)) {
                    // A diagnostic can veto an untrustworthy diagonal. It cannot authorize a fit.
                    if (!session.provisional) {
                        conflict = list[bad].id
                        note("the retained sweep disagrees with listed station ${bad + 1}")
                    }
                    return@help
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
                synchronized(outgoing) {
                    if (current()) {
                        seen = retry.afterSolve(list, bootTime(), completed, rejection, conflict)
                        if (completed) Link.changed()
                    }
                }
            }
        }
    } else if (
        !inRoom &&
            !visible &&
            !waitingForList &&
            !Updates.pauseRecall &&
            !Link.session.provisional &&
            bootTime() > nextLook &&
            camerasMayOpen()
    ) {
        help { counted(synchronized(outgoing) { report }) { lookAlone(world, list) } }
    }
}

// A second body must go through the joint solve, even when the precise network alone
// would already see the edge of its predicted outline.
private fun Kept<Found>.forLook(): Map<Int, Move> {
    requireOutgoing()
    val station = revisit?.search?.result?.best?.stations?.singleOrNull()
    return due(if (station != null) station..station else indices, ::bootTime)
}

private fun Hub.inView(k: Kept<Found>): Boolean {
    val pose = track.now() ?: return false
    if (!calm(pose)) return false
    return synchronized(outgoing) { k.forLook() }.any { k.glance.shows(pose, it.value) }
}

/** Use a short look at known stations to correct drift during play. */
private fun Hub.glance(world: String, k: Kept<Found>) {
    val keep = k.keep
    val epoch: Int
    val reach: Double
    val memory: Survey?
    val learn: Set<Int>
    val bodies =
        synchronized(outgoing) {
            if (kept !== k) return
            epoch = keep.epoch
            reach = keep.reach
            // A room placement can be refined by Keep before the finder gets its turn.
            memory =
                survey.takeIf { revisit?.search?.result == null || revisit?.checkingRoom == true }
            learn =
                if (
                    revisit == null &&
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
            synchronized(outgoing) { kept === k && keep.epoch == epoch } &&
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
                    if (kept === k && keep.epoch == epoch) keep.unavailable(bootTime())
                }
                return
            }
            null
        }
    synchronized(outgoing) {
        if (kept !== k || keep.epoch != epoch || !currentRoom()) return
        val position = head ?: return
        val basis =
            memory
                ?.takeIf {
                    it === survey &&
                        (revisit == null || revisit?.checkingRoom == true) &&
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
                seen?.offline == null &&
                survey === memory &&
                revisit == null &&
                !outcome.uncertain &&
                (word == Keep.Word.SAME || word == Keep.Word.SLIPPED)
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
                    if (word != Keep.Word.SLIPPED) ""
                    else " by %.0f mm %.2f deg".format(1e3 * keep.shift, degrees(keep.turn)),
                    1e3 * outcome.sd,
                    keep.next - bootTime(),
                )
        )
        if (outcome.renew) {
            renew(k, outcome.rollback)
            // A correction ends the frame of the pending observations.
            if (revisit?.checkingRoom == true) revisit = null
            else if (revisit != null)
                revisit = survey?.takeIf { it.matches(layout) }?.let { Revisit(it, false) }
        }
        asked.saw(looked?.seen.orEmpty().filter { it.clear }.distinctBy { it.k }.size)
        when (word) {
            Keep.Word.PUSHED -> asked.ends(AskedLook.End.OFF)
            Keep.Word.SAME,
            Keep.Word.SLIPPED -> if (revisit == null) asked.ends(AskedLook.End.DONE)
            else -> if (asked.on) keep.ask(bootTime() + 1)
        }
        if (outcome.afterGap && !k.checking) sinceFit.watched()
        if (keep.lost) {
            seen = null
            revisit = null
            if (outcome.rollback) {
                val old = survey
                val moved =
                    if (k.provisional || k.first.uncertain) null
                    else old?.let { keep.pushedIn(it.known) }
                keepRoom(old?.afterPush(moved, Link.session.measurement))
            }
            restartLooks()
        }
    }
}

fun Hub.tried(world: String) =
    listed &&
        !placingSweep &&
        seen?.let { (it.room == world || it.needsPlacement(world)) && it.tried === layout } == true

/** Let the helper try the corrected list before the guide starts the cameras again. */
fun Hub.correcting() =
    synchronized(outgoing) {
        found == null && seen != null && listed && layout.size >= 2 && !tried(room)
    }

private fun Hub.help(work: () -> Unit) {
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
private fun Hub.lookAlone(world: String, list: List<Station>) {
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
    val attempt = synchronized(outgoing) { looks + 1 }
    note("looks for the stations by itself ($attempt)")
    // The user can look at one station now and at the other one much later.
    val sight = resume(world, start = null) ?: sightings()
    var done = false
    try {
        newMeasure(context, kit, brain, list, sight, quiet = true, wanted = ::wanted).use { m ->
            // Meanwhile one look at a known station cannot help.
            fun vain() =
                sight.groups == 0 && bootTime() - begun > VAIN && survey?.matches(layout) == true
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
            if (world == room) nextLook = bootTime() + REST * (1 shl min(looks++, 4))
        }
    }
}

/**
 * Withdraw an answer with a new revision before showing fewer places. Undo publishes another
 * revision, never an old packet.
 */
internal fun Hub.withdrawStation(start: VisitStart, at: DoubleArray): () -> Unit {
    requireOutgoing()
    val world = room
    val numbers = Numbers.snapshot()
    val result = measurement
    val tracker = kept
    val remembered = survey
    val pictures = seen
    val complete = start.complete
    val answered = start.answered
    val restoreGuide = Link.restorePoint()
    if (complete) {
        // A queued write belongs to the withdrawn measurement. Its callback must not
        // commit the replacement or undo a subsequent cancellation.
        previous =
            PreviousMeasurement(
                start,
                world,
                Measurement(),
                null,
                null,
                null,
                SweepStorage.NONE,
                false,
            )
        Remembered.withdraw(start)
    }
    clearMeasurement()
    unanswered = null
    survey = null
    storage = SweepStorage.NONE
    start.complete = false
    start.answered = false
    Link.invalidate(withdraw = result.fit != null)
    Numbers.restore(numbers.filter { distance2(it, at) >= .25 })
    Link.changed()
    return undo@{
        requireOutgoing()
        if (room != world || !currentRoom()) return@undo
        Numbers.restore(numbers)
        val fit = result.fit
        // A changed list needs its own solve. Never put a stale assignment on the wire.
        if (fit != null && !fit.canUndo(pictures, Link.session.guide.ifEmpty { Play.layout }))
            return@undo
        measurement = result
        kept = tracker
        seen = pictures
        survey = remembered
        start.complete = complete
        start.answered = answered
        if (complete) {
            if (pictures?.offline != null) saveOffline(pictures.offline)
            else if (remembered != null) keepRoom(remembered)
        }
        restoreGuide()
        if (fit != null && listed) Link.tell(fit)
        Link.changed()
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
    synchronized(outgoing) {
        if (world != room || !currentRoom()) return@synchronized
        // MORE can precede publication of this cue. The previous preview can still have one place.
        val places = cue.finishedPlaces()
        if (places.size < 2) return@synchronized
        if (found == null) {
            // A user can finish at MORE, before the guide publishes the fit.
            val record =
                if (
                    previous != null ||
                        rejected != null ||
                        Link.session.measurement == null ||
                        seen?.offline != null
                )
                    PendingSweep(sight, places.size, floor, head?.get(1) ?: Double.NaN, surroundings)
                else null
            seen =
                Seen(
                    world,
                    sight,
                    tried = rejected,
                    offline = record,
                    rejection = rejected?.let { Rejection.LIST },
                )
            if (record != null) {
                sinceFit.watched()
                saveOffline(record)
            }
        }
        measurement = Measurement(places, bootTime(), measurement.fit)
    }

fun Hub.sightings() = kit.sightings(memory.eyes, memory.calibration)

fun Hub.leave(world: String, sight: Sightings, fromGuide: Boolean = true) =
    synchronized(outgoing) {
        if (world == room && (fromGuide || left?.fromGuide != true))
            left = Unfinished(world, sight, bootTime(), fromGuide)
    }

private fun Hub.releasePrevious() {
    requireOutgoing()
    val active = previous ?: return
    val closed = active.copy(closed = true)
    if (closed.writes > 0) {
        previous = closed
        return
    }
    previous = null
    // With no previous room the failed measurement remains available in memory only.
    val old = closed.restore(room, bootTime())
    if (old == null) {
        storage = SweepStorage.FAILED
        return
    }
    val interrupted = left
    val withdraw = found != null
    clearMeasurement(old.pictures)
    measurement = old.result
    kept = old.tracker
    survey = old.remembered
    storage = if (old.visit.complete) SweepStorage.PREVIOUS else old.storage
    recovered = old.recovered
    Link.invalidate(withdraw)
    if (listed) reconcile(layout, different = true) else if (old.provisional) withdrawProvisional()
    left = interrupted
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
    synchronized(outgoing) {
        val last = seen
        if (last?.offline != null && last.room == world && room == world && found == null) {
            val updated = measurement.updated(last.sight.spotted)
            if (updated != null) measurement = updated
            else seen = last.copy(sight = last.offline.sight)
        }
        releasePrevious()
        // Resume belongs to this attempt, even when cancellation restored a working fit.
        if (unfinished != null && unfinished.groups > 0) leave(world, unfinished)
    }

/** Take the pictures once, after the previous camera session has released them. */
internal fun Hub.resume(world: String, start: VisitStart?): Sightings? =
    synchronized(outgoing) {
        val now = bootTime()
        if (start == null && left?.fromGuide == true) return@synchronized null
        val numbers = Numbers.snapshot()
        val old = if (start == null) left?.resume(world, now) else start.take(left, world, now)
        if (start != null && !start.complete) {
            val withdraw = found != null
            previous =
                PreviousMeasurement(
                    start,
                    room,
                    measurement,
                    kept,
                    survey,
                    seen,
                    storage,
                    recovered,
                    windowPlaces,
                    Link.session.provisional,
                    numbers,
                )
            unanswered = null
            clearMeasurement()
            survey = null
            storage = SweepStorage.NONE
            Link.invalidate(withdraw)
        }
        left = null
        if (old == null) {
            if (start != null) Link.progress("idle", emptyList(), places = emptyList())
            return@synchronized null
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
        )
    synchronized(outgoing) {
        if (!cameraService || room != world || !currentRoom()) return false
        val limited = known?.exact == false
        if (limited && holdsExact) return false
        val current = layout.ifEmpty { Play.layout }
        val held = seen?.takeIf { it.sight === sight }
        val until = held?.until ?: Double.POSITIVE_INFINITY
        // A disconnect, levelling or a newly identified generation can race the solver.
        if (list !== current || !f.fits(current)) {
            if (found == null && seen == null) seen = Seen(world, sight, tried = list)
            return false
        }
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
            survey = previous
            val pending = held.copy(tried = list, placing = true, conflict = null, rejection = null)
            val now = bootTime()
            val tracker =
                if (previous.matches(list)) pending.onMap(f, previous, now, head, sinceFit)
                else null
            if (tracker != null) {
                val placed = pending.placed(Link.session, now)
                seen = placed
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
        val k = head?.let { p0 -> known?.let { Kept(f, it, bootTime(), p0, tracking = sinceFit) } }
        val crops =
            Seen(
                world,
                sight,
                deadline,
                list,
                offline = held?.offline?.takeIf { provisional || incomplete },
            )
        revisit = null
        recovered = false
        asked.saw(f.bodies.size)
        asked.ends(AskedLook.End.DONE)
        head?.let { y ->
            known
                ?.takeIf { !provisional && !incomplete && p.steady && it.seen.size >= 2 }
                // The next return to this room starts from the best survey of it.
                ?.takeUnless {
                    limited && survey?.let { s -> s.known.exact && s.fit.fits(current) } == true
                }
                ?.let {
                    Survey(
                        f,
                        it,
                        floor,
                        y[1],
                        surroundings.around(it.bodies, changes),
                        mapFrame?.stationary,
                        surroundings.unlisted(it.bodies, p.spotted, changes),
                    )
                }
                ?.let(::keepRoom)
        }
        if (previous != null && survey == null) {
            // A complete fit may have no saved surroundings yet.
            val record =
                PendingSweep(sight, f.bodies.size, floor, head?.get(1) ?: Double.NaN, surroundings)
            install(
                f,
                k,
                crops.copy(offline = record, until = Double.POSITIVE_INFINITY),
                f.bodies.size,
                Tell.MEASURED,
            )
            saveOffline(record)
        } else install(f, k, crops, f.bodies.size, Tell.MEASURED)
        if (!provisional && !incomplete && p.steady && f.bodies.size >= 2) AnchorLog.measured(f)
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
private fun Hub.staysWith(next: Found, p: Progress): Boolean {
    val k = kept ?: return false
    val old = measurement.fit ?: return false
    val eye = head ?: return false
    // The PC must have been content with it. A user whom it sends to measure again needs a new one.
    if (!replies.fits || old.uncertain || !sameLayout(old.list, next.list)) return false
    // A recovery adds its own error, and often it is the reason to measure again.
    if (recovered || k.provisional || k.checking || !k.keep.undisputed) return false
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
    asked.saw(old.bodies.size)
    asked.ends(AskedLook.End.DONE)
    install(old, k, seen?.takeIf { it.until > bootTime() }, locked, Tell.MEASURED)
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
        survey?.takeIf { it.fit === measurement.fit }?.let { p.corrects(it.known) } != false
    }

internal val Hub.rechecking
    get() = kept?.checking == true

/** The place of an exact survey holds in this world. A limited one must not replace it. */
internal val Hub.holdsExact
    get() = kept?.let { !it.provisional && !it.keep.lost && it.keep.exact } == true

internal val Hub.usableFit
    get() = measurement.fit?.takeUnless { kept?.keep?.lost == true }

internal class Estimate(
    val error: Keep.Estimate,
    val surveySD: Double,
    val age: Double,
    val accuracy: Accuracy?,
)

internal fun Hub.estimate(): Estimate? {
    requireOutgoing()
    val k = kept?.keep ?: return null
    val position = head ?: return null
    val t = bootTime()
    return Estimate(k.estimate(t, position), k.surveySD, t - k.seen, k.accuracy(t, position))
}

/** The names of the stations that a look would help most with, see [Keep.unseen]. */
internal fun Hub.unseen(): List<String> {
    requireOutgoing()
    return kept?.let { it.first.namesAt(it.unseen) }.orEmpty()
}

/** Losing a provisional list leaves the original, unbounded measurement intact. */
internal fun Hub.withdrawProvisional() {
    requireOutgoing()
    val saved = seen ?: return
    if (saved.until.isFinite() || found == null) return
    val old = measurement
    clearMeasurement(saved.copy(tried = null))
    measurement = old.copy(at = bootTime(), fit = null)
    Link.invalidate(withdraw = true)
}

/** Return true if the PC must withdraw a fit. Keep recent crops for a corrected list. */
internal fun Hub.reconcile(l: List<Station>, different: Boolean): Boolean {
    requireOutgoing()
    // The first list after a start of SteamVR can be wrong for some seconds. Keep the survey for
    // the next one: only another measurement replaces it.
    val stale = survey?.matches(l) == false
    if (stale) revisit = null
    val known = found
    if (known != null && (stale && recovered || !known.fits(l))) {
        note("the fit no longer matches the station list")
        val retry = seen?.takeIf { it.reusable(room, bootTime(), known, l) }
        val old = measurement
        clearMeasurement(retry)
        // Keep the count while withdrawing a fit. The PC can then wait for the refit.
        if (retry != null) measurement = old.copy(fit = null)
        return true
    }
    if (different) restartLooks()
    return false
}

private fun restartLooks() {
    looks = 0
    nextLook = 0.0
}

/**
 * The user asks for a look. Good places stay in force: only the next check of them comes sooner.
 */
fun Hub.lookNow() {
    synchronized(outgoing) {
        note("the user asks for a look")
        asked.begin(bootTime())
        lookout.renew(bootTime())
        seen?.request()
        restartLooks()
        kept?.keep?.takeUnless { it.lost }?.ask(bootTime())
        Link.changed()
    }
}

private fun mappedStation(pose: Pose) =
    synchronized(outgoing) { kept?.takeIf { it.byMap && !it.keep.lost }?.shows(pose) }

/**
 * While waiting for the other station the first one can still get normal Keep checks. The same
 * holds after a gap: Keep looks where the stations were, this looks wherever they are now.
 */
private fun Hub.recall(world: String, list: List<Station>): Boolean {
    val manual: Boolean
    val waiting: Boolean
    val gone: Boolean
    val failed: Boolean
    val task =
        synchronized(outgoing) {
            val full = survey ?: return false
            if (world != room || list !== recoveryList || measuringStations) return true
            gone = found == null || kept?.keep?.lost == true
            waiting =
                gone || kept?.checking == true || kept?.provisional == true ||
                    kept?.keep?.needsRecall == true
            // Keep was faster.
            if (!waiting && revisit?.search?.result == null) revisit = null
            manual = waiting && asked.due(bootTime())
            // Let Keep check a known station even while automatic room searches rest.
            if (!manual && Updates.pauseRecall) return false
            if (!waiting && revisit == null) return false
            if (revisit == null && !full.matches(list)) return false
            (revisit
                    ?: Revisit(
                        full,
                        kept?.keep?.disputed == true,
                        onMap = if (relyingOnMap) ::mappedStation else null,
                    ).also {
                        revisit = it
                    })
                .also { failed = it.misses >= MISSES && (it.met || !it.search.canPlace) }
        }
    task.trigger.missing = gone
    if (gone) {
        val now = bootTime()
        val log = synchronized(outgoing) { reportReturn(now) }
        if (
            lookout.holds(now, true) &&
                !Updates.pauseRecall &&
                cameraReady() &&
                !lost
        ) {
            help { counted(log) { watch(world, task, log) } }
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
            synchronized(outgoing) {
                if (owns(world, task))
                    conclude(world, task, null, search, false, task.firstAllowed, report)
            }
            return true
        }
    }
    val pose = track.now() ?: return true
    if (task.trigger.due(pose, manual, task.search, ::camerasMayOpen)) {
        // Repeated weak outlines may never identify a station. Give Keep its normal check
        // instead of spending another finder session on the same mount.
        if (task.byMap && !manual && failed && listed && !visible && !inRoom) {
            val k = synchronized(outgoing) { kept } ?: return true
            if (inView(k)) {
                task.trigger.attempted(pose)
                task.trigger.tryStation(pose, task.search)
                return false
            }
        }
        val log = synchronized(outgoing) { report }
        help { counted(log) { recover(world, task, pose, manual, log) } }
        return true
    }
    // The survey can be of no use, for example after a station got another mount. Between the
    // short looks a full search must get its turn, or nothing would ever come back.
    if (gone && failed && bootTime() > nextLook) return false
    return gone || task.byMap || !task.checkingRoom && task.search.expected(pose)
}

/**
 * Look for the known place with open cameras until it is back, see [Lookout]. This begins as soon as
 * the display is on. The networks load while the cameras must still stay closed.
 */
private fun Hub.watch(world: String, task: Revisit, log: ReturnLog) {
    val began = epoch
    val first = task.search.result
    val begun = bootTime()
    val owner =
        object : Held {
            @Volatile var shown = false

            // A list that has come late can place the saved pictures without any camera.
            private fun open() =
                lookout.holds(bootTime(), missing) &&
                    owns(world, task) &&
                    seen?.retry(Link.session, world, usableFit, replies.fits && !rechecking) != true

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
                return synchronized(outgoing) {
                    if (!open()) return null
                    conclude(world, task, first, search, false, begun, log)
                    task.search.resume().takeIf { open() }
                }
            }

            override fun missed(pictures: Int, met: Boolean, body: Boolean) =
                synchronized(outgoing) {
                    if (revisit === task) task.missed(bootTime(), pictures, met, body)
                }

            override fun wallsMissed() {
                task.walls++
            }
        }
    if (!owner.wanted()) return
    var problem: String? = null
    try {
        task.held = true
        watching = true
        val look =
            HeldLook(
                context,
                kit,
                brain,
                track,
                lookout,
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
        synchronized(outgoing) {
            if (revisit === task && missing) task.search = task.search.after(look.rest())
            else if (
                correction != null &&
                    epoch == began &&
                    owns(world, task) &&
                    task.search === previous &&
                    task.survey === survey
            )
                conclude(world, task, previous.result, correction, false, begun, log)
        }
    } catch (e: Throwable) {
        if (e !is InterruptedException) problem = "$e"
        throw e
    } finally {
        watching = false
        task.held = false
        // Whatever broke would break again. The short looks wait longer after each failure.
        if (problem != null) lookout.giveUp()
        recallSight = null
        if (owner.shown) {
            synchronized(outgoing) { asked.tried(bootTime()) }
            if (first == null) progress("idle")
        }
        if (!lookout.lasts(bootTime())) note("recall: short looks from now on")
    }
}

private fun Hub.recover(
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
            revisit === task &&
            mayUseCamera()
    if (!wanted() || !camerasMayOpen()) return
    if (task.search.result == null) brain.hold()
    var probes = true
    synchronized(outgoing) {
        if (revisit !== task) return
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
        synchronized(outgoing) {
            if (!owns(world, task)) return
            log?.looked(pictures)
            task.missed(bootTime(), pictures, search.met, search.sawBody)
            conclude(world, task, first, search, manual, begun, log)
        }
    } finally {
        recallSight = null
        synchronized(outgoing) { asked.tried(bootTime()) }
        if (first == null) progress("idle")
    }
}

/** False: another search, a change of world or of the list has overtaken this one. */
private fun Hub.owns(world: String, task: Revisit) =
    revisit === task &&
        !roomBusy &&
        recoveryList.size >= 2 &&
        currentRoom() &&
        world == room &&
        (pc == null || mayRecall) &&
        task.survey.matches(recoveryList) &&
        cameraService

/** Publish what a look has found, or tell why not. Only [owns] permits this. */
private fun Hub.conclude(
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
        asked.ends(AskedLook.End.OFF)
        keepRoom(task.survey.afterPush(search.pushedStation, Link.session.measurement))
        clearMeasurement()
        Link.invalidate(withdraw = true)
        return
    }
    if (first?.byRoom == true && result?.paired != true) {
        // One background check only. A lone outline must not replace the room.
        revisit = null
        kept?.keep?.ask(bootTime())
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
    if (result.confirmedBy != null && (result.confirmedBy !== mapFrame || task.survey !== survey))
        return
    val candidate = task.survey.place(world, result, recoveryList)
    val old = kept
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
        if (far || survey !== task.survey || seen?.offline != null) return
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
        // A lone body tells less than Keep, which knows where to look.
        if (!result.exact && !old.byMap) return
        val off = candidate.unmoved(checkNotNull(found), position)
        if (off != null) {
            rememberStation()
            revisit = null
            old.unmoved(bootTime(), result.best.stations.first())
            sinceFit.watched()
            if (result.ways.size == 1)
                AnchorLog.recalled(task.survey.fit, world, result.best.by)
            asked.saw(result.best.stations.size)
            asked.ends(AskedLook.End.DONE)
            Link.changed()
            note(
                "recall: the room did not move, off by %.0f mm, in %.2f s"
                    .format(1e3 * off, bootTime() - begun)
            )
            return
        }
    }
    if (preferMap) return
    revisit = if (result.paired) null else Revisit(task.survey, task.pairOnly, search)
    val pending = seen?.takeIf { found == null && it.needsPlacement(world) }
    if (pending != null && !pending.placingIn(Link.session, world)) return
    if ((task.pairOnly || pending != null) && !result.paired) return
    if (candidate == null) return
    if (pending != null) {
        val placed = pending.placed(Link.session, bootTime())
        if (placed.until.isFinite())
            keepRoom(task.survey.updated(result, mapFrame?.stationary) ?: task.survey)
        seen = placed
    } else rememberStation()
    val f =
        if (far) {
            renameWorld("recall")
            candidate.moved(room, Move.NONE)
        } else candidate
    val k =
        Kept(f, search.placed(result), bootTime(), position, result, tracking = sinceFit)
    if (result.byRoom) {
        // Keep the trigger's last pose. Only a later view of a station needs the finder.
        task.search = search
        revisit = task
        note("room found without networks in %.2f s".format(bootTime() - task.firstAllowed))
    }
    recovered = true
    before = null
    if (left?.fromGuide != true) left = null
    val count = if (result.exact) f.count.done else result.best.stations.size
    install(f, k, null, count, Tell.MEASURED)
    log?.back(bootTime(), result)
    note("recovery accepted")
    if (result.paired) floorAgain(task.survey.floor + result.best.by.p[1])
    if (result.paired && result.ways.size == 1)
        AnchorLog.recalled(task.survey.fit, f.room, result.best.by)
    asked.saw(result.best.stations.size)
    if (result.paired) asked.ends(AskedLook.End.DONE)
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
