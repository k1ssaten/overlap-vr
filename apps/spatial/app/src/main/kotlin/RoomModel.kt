package io.github.haor.overlap

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import com.pico.spatial.core.container.SpatialViewContent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.tracking.DataProvider
import com.pico.spatial.tracking.hmd.HMDTrackingData
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import io.github.haor.overlap.core.Advice
import io.github.haor.overlap.core.Aim
import io.github.haor.overlap.core.Cue
import io.github.haor.overlap.core.Gaze
import io.github.haor.overlap.core.Glimpses
import io.github.haor.overlap.core.Guide
import io.github.haor.overlap.core.Hint
import io.github.haor.overlap.core.Join
import io.github.haor.overlap.core.Live
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Progress
import io.github.haor.overlap.core.ReadingTime
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.Step
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.Way
import io.github.haor.overlap.core.angle
import io.github.haor.overlap.core.conflictingStation
import io.github.haor.overlap.core.inView
import io.github.haor.overlap.core.mv
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.quatMatrix
import io.github.haor.overlap.core.rings
import io.github.haor.overlap.core.samePlace
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.turnOf
import io.github.haor.overlap.core.tv
import io.github.haor.overlap.core.vec
import io.github.haor.overlap.core.way
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// A failed parallax check needs a new sweep. Reusing the full set of crops can
// fill both rings before the user has had a chance to move.
internal fun keepPictures(cue: Cue) =
    !apart(cue) && cue.step != Step.DONE && cue.hint != Hint.CAMERA && cue.hint != Hint.PARALLAX

/** A disagreement can be checked against a corrected list. A bad lens cannot. */
internal fun awaitingCorrection(cue: Cue) =
    if (cue.step == Step.RETRY && apart(cue)) cue.targets.count { it.outlined && it.part >= 1 }
    else 0

/** A tap can follow a small refinement of the target. Match just one of the displayed outlines. */
internal fun StationChoice.selected(shown: List<Target>) =
    shown
        .filter { it.outlined && near(place, it.at) && samePlace(eye, it.at.p, place.p) }
        .minByOrNull { norm(sub(it.at.p, place.p)) }

/** The target order follows the head. Only new progress at a station extends the visit. */
internal class MoreProgress {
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
internal fun onward(cue: Cue, head: Move): Cue? {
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
internal fun Cue.optional(head: Move): Cue {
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
internal fun Cue.afterRelease(released: Double) =
    if (hint == Hint.FAR && (step == Step.FIND || step == Step.OTHER) && released < QUIET)
        Cue(step, targets, way, walk, Hint.NONE, canFinish)
    else this

/** The user is looking for a new station, with no direction to it yet. */
internal val Cue.betweenStations
    get() = step == Step.OTHER && targets.firstOrNull()?.let { it.outlined && it.part >= 1 } == true

/** Until the Stage is aligned, show the completed look relative to the current head. */
internal fun Cue.resumedFrame(head: Move, inWorld: Move): Move? =
    if (betweenStations) head * inWorld.back() else null

/** A place that is known already needs no search, only a way back to it. */
internal fun searching(cue: Cue) =
    when {
        cue.step != Step.FIND && cue.step != Step.OTHER -> Search.NONE
        cue.targets.firstOrNull()?.let { it.part < 1 } == true -> Search.NONE
        cue.hint == Hint.FAR -> Search.AGAIN
        else -> Search.LOOK
    }

/** A late guide tick can only draw in the world that supplied its positions. */
internal class RoomDrawing(val world: String) {
    @Volatile var stage: Move? = null
    @Volatile var picture: Picture? = null

    fun current(room: String, awake: Boolean) = awake && world == room
}

/** One visit to the room: the guide, then the check with the hands. */
class RoomModel
internal constructor(
    internal val context: Context,
    parent: CoroutineScope,
    private val reason: Visit.Reason,
    private val start: VisitStart,
) : AutoCloseable {
    private val scope =
        CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    /** The Stage that shows the guide now. A visit can go through several. */
    @Volatile private var stand: Stand? = null
    @Volatile private var head: Move? = null
    @Volatile private var drawing = RoomDrawing(Hub.room)

    internal fun hide() = stand?.hide()

    private var caption by mutableStateOf<Say?>(null)
    var say: Say?
        get() =
            if (start.complete) finishedWords(caption, Hub.sweepStorage, Hub.locked) else caption
        private set(value) {
            caption = value
        }

    /** The measured part of the station that the user looks at. */
    var part by mutableStateOf(0.0)
        private set

    var progress by mutableStateOf(Count(0, 0))
        private set

    private val focus = StationFocus()
    private var ring = Glimpses(Hub::note)
    private var ringWorld = Hub.room
    var removal by mutableStateOf<Removal?>(null)
        private set

    @Volatile private var undo: Removal? = null

    fun removeStation(target: StationChoice) = focus.remove(target)

    fun undoRemoval(item: Removal) {
        if (item === removal && item.canUndo(bootTime())) undo = item
    }

    private var announced = reason != Visit.Reason.MEASURE

    /** A retry card ends this visit. Keep only the pictures that can be resumed on exit. */
    private class Retry(val world: String, val sight: Sightings?)

    /** The looks that the user wants after the answer. Null: a few more seconds at any station. */
    private class Wish(val goal: Int?)

    private var retry: Retry? = null
    /** What the user has asked for when the cameras were closed already. */
    private var wanted: Wish? = null
    @Volatile private var stay = false
    @Volatile internal var finishedByUser = false

    fun keepMeasuring() {
        Hub.note("press hs.keep_measuring")
        stay = true
    }

    var lost by mutableStateOf(false)
        private set

    /**
     * Without the picture of the room, for a headset that does not open it. The texts are enough.
     * goOn: the visit began in a room, and what was measured there counts.
     */
    fun alone(goOn: Boolean) {
        scope.launch(Dispatchers.Default) {
            guarded {
                var known = goOn && start.answered
                while (scope.isActive && retry == null) {
                    if (!(known && measured()) && !measureStations()) {
                        delay(90)
                        continue
                    }
                    known = false
                    while (scope.isActive && measured()) {
                        doneText()
                        delay(200)
                    }
                }
            }
        }
    }

    /** The guide with all that it measures. It goes on while the user moves between two Stages. */
    fun begin() {
        if (reason == Visit.Reason.RECALL) {
            say = Say.look
            scope.launch(Dispatchers.Default) {
                try {
                    guarded { recall() }
                } finally {
                    withContext(Dispatchers.Main.immediate) {
                        if (scope.isActive) {
                            val current = stand
                            if (current != null && current.current() && Hub.awake())
                                current.finish()
                            else Visit.stopRecall()
                        }
                    }
                }
            }
        } else scope.launch(Dispatchers.Default) { guarded(::lead) }
    }

    /** What belongs to one Stage: the drawing, and the head in the coordinates of this Stage. */
    inner class Stand(private val here: CoroutineScope, private val leave: () -> Unit) :
        AutoCloseable {
        val join = Join()
        val caption = Scene.Caption()
        private val waitUntil = bootTime() + 6
        var awaitingPose by mutableStateOf(true)
            private set

        @Volatile
        var marksReady = false
            private set

        private var scene: Scene? = null
        private var eyes: EyeReader? = null

        @Synchronized
        internal fun gaze(now: Double, inWorld: Move): Gaze? {
            if (reason != Visit.Reason.MEASURE || !current() || start.paused || !Hub.awake())
                return null
            val h = head ?: return null
            val reader = eyes ?: EyeReader(context).also { eyes = it }
            val ray = reader.read(now, h) ?: return null
            val size = caption.size
            val placement = caption.placement
            val card = placement.at?.let {
                val scale = DEPTH * placement.scale / size.scale
                Gaze.Panel(inWorld * h.back() * it, size.halfWidth * scale, size.halfHeight * scale)
            }
            return Gaze(mv(inWorld.r, tv(h.r, ray)), card)
        }

        @Synchronized
        internal fun stopEyes() {
            eyes?.close()
            eyes = null
        }

        private var hmd: HMDTrackingProvider? = null
        @Volatile private var closed = false

        fun current() = !closed && scope.isActive && stand === this

        init {
            // From now on nothing of the last Stage counts, also if that one is ready only later.
            stand = this
            head = null
            drawing = RoomDrawing(Hub.room)
        }

        private val listener =
            object : DataProvider.DataListener<HMDTrackingData> {
                override fun onProvideData(data: HMDTrackingData) {
                    val p = data.hmdPose.position
                    val q = data.hmdPose.rotation
                    if (!p.isFinite() || !current()) return
                    val place = vec(p.x.toDouble(), p.y.toDouble(), p.z.toDouble())
                    val turn =
                        doubleArrayOf(
                            q.x.toDouble(),
                            q.y.toDouble(),
                            q.z.toDouble(),
                            q.w.toDouble(),
                        )
                    if (turn.sumOf { it * it } !in .99..1.01) return
                    val h = Play.head(Move(quatMatrix(turn), place))
                    head = h
                    join.add(
                        bootTime(),
                        h.p,
                        wxyz(h.r).let { doubleArrayOf(it[1], it[2], it[3], it[0]) },
                    )
                }
            }

        suspend fun build(content: SpatialViewContent, text: Entity?, tags: List<Entity>) {
            val shapes = withContext(Dispatchers.IO) { Hub.kit.shapes() }
            if (!current()) return
            val recalling = reason == Visit.Reason.RECALL
            val scene = Scene(shapes, caption, recalling).also { scene = it }
            val hmd = HMDTrackingProvider().also { hmd = it }
            hmd.addListener(listener)
            here.launch {
                // A headset that falls asleep now can refuse for as long as it sleeps.
                var tries = 0
                while (current() && hmd.start() != DataProvider.StartResult.SUCCESS) delay(
                    if (++tries < 20) 500 else 2000
                )
            }
            here.launch(Dispatchers.Default) {
                guarded { joinRooms(join) { isActive && current() } }
            }
            here.launch {
                var previous = 0L
                var drewPicture = false
                var windowInFront = false
                var frames = 0
                var slow = 0
                var longest = 0L
                while (isActive && !closed) {
                    withFrameNanos { t ->
                        if (!current()) {
                            close()
                            return@withFrameNanos
                        }
                        if (previous != 0L && t - previous > 20_000_000) slow++
                        previous = t
                        val drawStart = System.nanoTime()
                        lost = Hub.lost
                        val h = head
                        if (awaitingPose && (h != null || bootTime() >= waitUntil))
                            awaitingPose = false
                        val frame = drawing
                        if (start.paused) {
                            scene.hide()
                            return@withFrameNanos
                        }
                        val valid = !lost && frame.current(Hub.room, currentRoom())
                        val shown = if (valid) frame.picture else null
                        try {
                            scene.draw(
                                shown,
                                h,
                                frame.stage.takeIf { valid },
                                t * 1e-9,
                            )
                            if (shown != null && !drewPicture) {
                                drewPicture = true
                                Hub.note(
                                    "room first picture drawn pose=${h != null} marks=$marksReady"
                                )
                            }
                            if (windowInFront != Foreground.window) {
                                windowInFront = Foreground.window
                                Hub.note("room window present=$windowInFront seen=${Visit.seen}")
                            }
                        } catch (e: Exception) {
                            if (reason != Visit.Reason.RECALL || e is CancellationException) throw e
                            Hub.note("fault hs.recall_draw")
                            Hub.note("recall drawing failed: $e")
                            finish()
                            return@withFrameNanos
                        }
                        longest = maxOf(longest, System.nanoTime() - drawStart)
                    }
                    if (++frames == 450) {
                        Log.i(TAG, "room: $slow/450 gaps >20 ms, longest draw ${longest / 1000} us")
                        frames = 0
                        slow = 0
                        longest = 0L
                    }
                }
            }
            scene.build(content, text, tags)
            marksReady = current()
            if (marksReady) Hub.note("room scene built")
        }

        internal fun hide() = scene?.hide()

        fun finish() {
            if (current() && here.isActive) {
                finishedByUser = say.let { it?.end == true || it?.enough == true }
                leave()
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            stopEyes()
            releaseStageResource("pose listener") { hmd?.removeListener(listener) }
            releaseStageResource("pose provider") { hmd?.stop() }
            scene?.close()
        }
    }

    private suspend fun guarded(work: suspend () -> Unit) {
        try {
            work()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "room", e)
            Hub.note("fault hs.guide")
            Hub.note("the guide ended: $e")
            say = Say.broken
        }
    }

    private var floorOf = ""

    /** Match the tracking world to the Stage. */
    private suspend fun joinRooms(join: Join, on: () -> Boolean) {
        var next = 0.0
        var frame = drawing
        var told: Join.Result? = null
        var stood: Move? = null
        fun position() = Hub.track.at(Hub.track.last - .013)?.p
        while (true) {
            delay(30)
            if (!on()) return
            val world = Hub.room
            if (frame.world != world) {
                frame = RoomDrawing(world)
                drawing = frame
                join.clear()
                next = 0.0
                stood = null
            }
            val due = bootTime() > next
            if (due) {
                next = bootTime() + 2
                join.solve(Hub.track)
            }
            val now = join.held(Hub.track, bootTime()).takeIf { world == Hub.room }
            if (!on()) return
            frame.stage = now
            AnchorLog.stage(world, now, join.latest)
            if (!due || now == null) continue
            position()?.let { h ->
                val height = now.at(h)[1]
                if (floorOf != world) Hub.note("the head is %.2f m above the Stage".format(height))
                floorOf = world
                Hub.stageFloor(world, h[1], height)
            }
            val h = position() ?: continue
            val step = stood?.let { sub(now.at(h), it.at(h)) }
            // The outline moves by as much. A real headset must show that this happens only when
            // the system moves the Stage.
            if (step == null || norm(step) > .005) {
                if (step != null)
                    Hub.note(
                        "the Stage moved %.0f mm, %.0f up".format(1e3 * norm(step), 1e3 * step[1])
                    )
                stood = now
            }
            val r = join.result ?: continue
            if (told.let { it == null || r.mm > 2 * it.mm + 1 || it.moved < 60 && r.moved >= 60 }) {
                told = r
                Hub.note(
                    ("join: left %.1f mm %.2f deg of %d poses, turned %.0f deg; head frame " +
                            "%.0f %.0f %.0f mm %.1f %.1f %.1f deg, delay %.0f ms, tilt %.2f deg")
                        .format(
                            r.mm,
                            r.deg,
                            r.n,
                            r.moved,
                            *Array(3) { 1e3 * r.head.p[it] },
                            *Array(3) { Math.toDegrees(turnOf(r.head.r)[it]) },
                            1e3 * r.delay,
                            Math.toDegrees(norm(vec(r.room.r[1], .0, r.room.r[7]))),
                        )
                )
            }
        }
    }

    private suspend fun lead() {
        if (reason == Visit.Reason.CHECK) check()
        while (scope.isActive && retry == null) {
            if (measureStations()) check() else delay(90)
        }
    }

    /**
     * The look for the known place goes on as in the window, see Answer. The room shows what it
     * sees, and closes when the place is back or when this takes too long. It opens no cameras.
     */
    private suspend fun recall() {
        val world = Hub.room
        val until = bootTime() + RECALL
        val ring = Glimpses(Hub::note)
        var aim = Aim.FREE
        while (Hub.found == null) {
            if (Hub.room != world) return
            if (bootTime() > until || !Hub.remembersRoom) {
                Hub.note("the known place did not come back in the room")
                return
            }
            val frame = drawing
            if (frame.world != world) return
            val stage = frame.stage
            val h = head
            if (h != null && stage != null) {
                aim = ring.next(bootTime(), stage.back() * h, Hub.recallSight?.spotted.orEmpty())
                val checking = aim.state == Aim.State.CHECKING
                frame.picture =
                    Picture(
                        h,
                        emptyList(),
                        stage = stage,
                        aim = aim.inStage(stage),
                        search = if (checking) Search.NONE else Search.LOOK,
                    )
                say = if (checking) Say(R.string.hold) else Say.look
            }
            delay(60)
        }
        // Cold starts can finish the search before the two tracking frames agree.
        val wait = bootTime() + 5
        var announced = false
        while (
            drawing.stage == null && Hub.found != null && Hub.room == world && bootTime() < wait
        ) {
            say = Say.back(Hub.approximate)
            if (!announced) {
                announced = true
                Chime.FOUND.play()
            }
            delay(40)
        }
        Hub.note("aim accepted")
        val begun = bootTime()
        var order: List<Int>? = null
        while (Hub.found != null && Hub.room == world) {
            val t = bootTime() - begun
            if (t > Back.END) break
            val frame = drawing
            if (frame.world != world) return
            val bodies = Hub.knownBodies()
            val h = head
            val stage = frame.stage
            if (h != null && stage != null && bodies.isNotEmpty()) {
                val from = aim.at?.let(stage::at)
                val sorted =
                    order?.takeIf { it.size == bodies.size }
                        ?: bodies.indices
                            .sortedBy { k ->
                                val at = stage.at(bodies[k].at.p)
                                if (from != null) norm(sub(at, from))
                                else angle(sub(at, h.p), mv(h.r, vec(.0, .0, -1.0)))
                            }
                            .also { order = it }
                val marks =
                    sorted.mapIndexed { i, k ->
                        val drawn =
                            if (i == 0) smooth(.15, 1.0, t)
                            else smooth(Back.OTHER, Back.OTHER + .6, t)
                        Target(
                            stage * bodies[k].at,
                            if (drawn < 1) .5 else 1.0,
                            true,
                            bodies[k].shape,
                            null,
                            drawn,
                        )
                    }
                frame.picture = Picture(h, marks, back = t, aim = Aim.accepted(marks.first().at.p))
            } else frame.picture = h?.let { Picture(it, emptyList(), back = t) }
            // The surroundings can bring it back before the user has found a station.
            if (!announced && t < if (bodies.size > 1) Back.TOLD else Back.FIRST)
                say = if (aim.at == null) Say.look else Say(R.string.hold)
            else {
                say = Say.back(Hub.approximate)
                if (!announced) {
                    announced = true
                    Chime.FOUND.play()
                }
            }
            delay(30)
        }
    }

    private fun Target.inStage(m: Move) =
        Target(m * at, part, known, shape, reach?.inStage(m), outline)

    private val currentList
        get() = Link.session.guide.ifEmpty { Play.layout }

    /** Restart after a change of room, list or camera availability. */
    private suspend fun measureStations(): Boolean {
        if (start.paused) return false
        // A short interruption can bring the answer back before cameras are allowed again.
        fun known() = (start.answered || reason == Visit.Reason.CHECK) && Hub.relyingOnMap
        if (known()) return true
        if (start.complete && Hub.waitingForList && !Hub.resumeGuide) return awaitList(Hub.room)
        val session = Link.session
        val list = session.measurement ?: Play.layout.takeIf { it.size >= 2 }
        // The networks can load before that. Only the display and the tracking free the cameras.
        if (!Hub.camerasMayOpen()) {
            drawing.picture = head?.let { Picture(it, emptyList()) }
            say = cameraWords(Hub.serviceUnavailable, Hub.noCamera, Hub.lost)
            return false
        }
        fun waits() = scope.isActive && !start.paused && !known() && Hub.camerasMayOpen()
        if (!cameraTurns.measure(::waits)) return false
        val world = Hub.room
        var survey: Survey? = null
        var restart = false
        try {
            if (ringWorld != world) {
                ringWorld = world
                ring = Glimpses(Hub::note)
            }
            if (Hub.holdsExact && Hub.found?.room == world)
                ring.remembered = Hub.knownBodies().map { it.at.p }
            val previous = Hub.resume(world, start)
            val sight = previous ?: Hub.sightings()
            survey = Survey(world, list, sight, previous != null, session)
            survey.log("begins")
            wanted = null
            if (!scope.isActive || Hub.room != world || !Hub.camerasMayOpen()) return false
            val measurement =
                newMeasure(
                    context,
                    Hub.kit,
                    Hub.brain,
                    list,
                    sight,
                    quiet = false,
                    wanted = { scope.isActive },
                )

            measurement.use {
                try {
                    if (!survey.measure(it)) {
                        restart = scope.isActive && retry == null
                        return false
                    }
                } finally {
                    stand?.stopEyes()
                    ring.pause()
                    focus.clear()
                    if (finishedByUser && !start.answered && retry == null && removal == null)
                        survey.finishByHand(it)
                    removal = null
                    survey.open?.invoke()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            survey?.end = "given up (${e.javaClass.simpleName})"
            throw e
        } finally {
            try {
                // A growing list may restart the cameras after an initial pair was saved.
                Hub.finishCapture(world, survey?.unfinished?.takeIf { !start.complete || restart })
            } finally {
                cameraTurns.end()
            }
            survey?.ended()
        }
        if (survey.list == null) {
            if (!awaitList(world)) return false
            if (Hub.sweepStorage != SweepStorage.PREVIOUS) Hub.note("measurement accepted")
            start.answered = true
        }
        // Give the picture a moment, with the text of the end. The lines turn white when the PC
        // agrees.
        val until = bootTime() + 2.5
        while (bootTime() < until) {
            delay(60)
            if (Hub.room != world || !measured()) return false
            doneText()
            if (survey.sight.unverified && confirmed())
                say = say?.copy(more = R.string.camera_refine)
            showAnswer(confirmed(), survey.unlisted)
        }
        return true
    }

    /** Only this camera session owns the reading interval, chimes and layout changes. */
    private inner class Survey(
        private val world: String,
        var list: List<Station>?,
        sight: Sightings,
        private val resumed: Boolean,
        private var session: StationSession,
    ) {
        var end = "exit"

        fun log(event: String) {
            Hub.note(
                "measurement $event button=${start.action.name.lowercase()} ${session.summary(bootTime())}"
            )
        }

        fun ended() {
            val reason =
                when {
                    !Hub.awake() -> "display off"
                    Hub.lost -> "lost"
                    finishedByUser -> "finished by user"
                    Hub.room != world -> "world changed"
                    else -> end
                }
            log("ends ($reason)")
        }

        /** The pictures and the lens. A first visit can end with a better lens. */
        var sight = sight
            private set

        var unfinished = sight.takeIf { it.groups > 0 }
            private set

        private var guide = Guide(list?.let(::layoutOf), ring, firstLens = !sight.seasoned)
        private var shown = emptyList<Target>()
        var unlisted = emptyList<Target>()
            private set
        private var editable = false
        private val sounded = HashSet<Int>()
        private val filled = HashSet<Int>()
        private val reading = ReadingTime<Say>()
        private var aiming = Double.NaN
        private var released = Double.NaN
        private var standing = Double.NaN
        private var advice: Advice.Action? = null
        private var found = 0
        private var lastLean: Lean? = null
        private var more = MoreProgress()
        private var started = false
        /** The guide is complete, and the last calculation goes on without pictures. */
        private var ending: Cue? = null
        private var readyAt = .0
        /** The cameras go on until then, because the user wants another look after the answer. */
        private var extraUntil = Double.NaN
        private var wish = wanted.takeIf { Hub.found != null }
        /** So many complete looks end the extra time. Null: a look at any station is welcome. */
        private var goal = wish?.goal
        /** Logs what the answer still lacks. Null when there is nothing to tell. */
        var open: (() -> Unit)? = null
            private set

        suspend fun measure(m: Measure): Boolean {
            editable = reason == Visit.Reason.MEASURE && m is CameraMeasure
            val begun = bootTime()
            var told = begun
            val steady = SteadyCount()
            announced = false
            if (unfinished == null) {
                part = .0
                progress = Count(0, list?.size ?: 0, list != null)
                drawing.picture = null
            }
            readyAt = begun
            while (scope.isActive) {
                delay(90)
                val remove = focus.request
                if (remove != null) {
                    if (stopped(m) || edit(remove, m)) return false
                    continue
                }
                // The answer from before the extra look stays, whatever ends that look.
                val answered = (wish != null || goal != null) && Hub.found != null
                m.problem?.let { if (answered) return true else throw IllegalStateException(it) }
                session = Link.session
                if (stopped(m)) return answered
                val current = session.forVisit(list)?.ifEmpty { Play.layout } ?: continue
                // A first station can arrive while a sweep is in progress. Keep the cameras
                // open for the others instead of ending the visit on a partial list.
                val before = list
                updateList(current, m)
                if (ending != null && list !== before) {
                    // The pictures are kept. Another list needs the guide again.
                    end = "list changed"
                    unfinished = sight
                    return false
                }
                val inWorld = readyPose(m, begun) ?: continue
                val now = m.progress()
                guide.held = Hub.holdsExact
                val previous = guide.finish
                val time = bootTime()
                val gaze = if (ending == null) stand?.gaze(time, inWorld) else null
                val next = ending ?: guide.next(time, inWorld, now, m.excluded(), gaze)
                unlisted = guide.unlisted(inWorld, now)
                if (ending == null) guide.glimpses.retried?.let(sight::readmit)
                // A replacement can have the same number of stations as the refuted pair.
                if (ending == null && previous?.progress?.refuted == true) more = MoreProgress()
                // The wish came from the last session. Its time begins when this one is ready.
                if (wish != null && extraUntil.isNaN()) lookFor(goal)
                // Before complete(): that one can close the cameras, and this look needs them.
                if (ending == null && extraUntil.isFinite() && Hub.found != null) {
                    // Keep the saved answer until another complete, steady one can replace it.
                    if (bootTime() < extraUntil && looksOn(next, inWorld, gaze)) continue
                    if (next.step != Step.DONE) {
                        unfinished = null
                        break
                    }
                }
                val selected = guide.finish?.progress ?: now
                if (ending == null && next.step == Step.DONE && selected.refuted) continue
                val unsure = next.step == Step.RETRY && next.hint == Hint.UNSURE
                val closing = list != null && (next.step == Step.DONE || unsure)
                val final = if (closing) m.complete(if (unsure) null else selected) else null
                val waits = closing && final == null
                if (waits && !unsure && !start.complete) {
                    // Closing the room during the last lens fit must keep the finished pair.
                    Hub.keep(world, sight, next, m.surroundings() ?: sight.backdrops)
                }
                if (waits) ending = next
                // All stations stay complete, and the text says that this is being confirmed.
                val p = final?.progress ?: if (waits) selected else now
                final?.sight?.let {
                    if (it !== sight) unlisted = guide.unlisted(inWorld, p)
                    sight = it
                }
                val cue =
                    when {
                        waits -> Cue(Step.HOLD, next.targets, Way.AHEAD, null, Hint.NONE)
                        unsure ->
                            final?.progress?.let { guide.reconsider(time, inWorld, it) } ?: next
                        final != null && guide.finish != null &&
                            (selected.refuted || conflicts(p)) ->
                            Cue(Step.RETRY, next.targets, Way.AHEAD, null, Hint.UNSURE)
                        else -> next
                    }
                unfinished = sight.takeIf { keepPictures(cue) }
                if (cue.step == Step.RETRY) {
                    val n = awaitingCorrection(cue)
                    val rejected = list
                    if (n >= 2 && rejected != null)
                        Hub.keep(world, sight, cue, m.surroundings() ?: sight.backdrops, rejected)
                    publishStep {
                        Hub.progress("idle")
                        retry = Retry(world, unfinished)
                        unfinished = null
                    }
                    Hub.note("fault hs.guide.${cue.hint.name.lowercase()}")
                    end = "given up (${cue.hint})"
                    drawing.picture = head?.let { Picture(it, emptyList()) }
                    say = stoppedWords(cue, Link.listed)
                    return false
                }

                if (cue.canFinish) savePair(cue, m)
                // Alternating finder boxes can keep HOLD on screen without adding a single view.
                if (list == null && more.idle(bootTime(), cue.targets)) {
                    end = "finished after pause"
                    break
                }
                Play.follow(cue)
                val listed = list
                val parts = publishStep(world) { Hub.progress(cue, listed, p) } ?: return false
                if (listed != null && p.stations.isNotEmpty()) noteBars(parts, begun)
                open = { report(m, cue, p, parts) }.takeIf { cue.step != Step.DONE }
                // An open look in the first place gets a ring, and a ring asks for the look.
                // With an answer in hand the state of the solver must not change the page. Which open
                // station is meant, the ring says, see Guide.display.
                present(if (waits) cue.settled() else cue.optional(inWorld), inWorld, gaze)
                // The cameras are closed. Do not ask to keep looking.
                if (waits) say = Say(R.string.checking)
                part = cue.targets.firstOrNull()?.part ?: .0
                progress = steady.at(bootTime(), countOf(cue.targets, list?.size))
                val whole = cue.targets.count { it.outlined && it.part >= 1 }
                if (whole > 0 && cue.step != Step.DONE && sounded.add(whole)) Chime.MEASURED.play()
                if (cue.step == Step.DONE || bootTime() - told > 20) {
                    told = bootTime()
                    report(m, cue, p, parts)
                }
                if (cue.step == Step.DONE && listed != null) {
                    if (answered && goal == null && !Hub.improvedBy(p)) {
                        Hub.note("the longer look does not improve the answer")
                        unfinished = null
                        break
                    }
                    val around = m.surroundings() ?: sight.backdrops
                    if (!Hub.answer(world, listed, p, sight, around, bodiesOf(p, cue.targets))) {
                        // Let the running solver apply the new list to these pictures.
                        if (listed !== currentList) continue
                        if (answered) {
                            unfinished = null
                            break
                        }
                        Hub.note("fault hs.fit_rejected")
                        end = "given up (fit not accepted)"
                        unfinished = sight
                        return false
                    }
                    end =
                        if (whole < listed.size) "finished after pause"
                        else "finished automatically"
                    if (!answered) Hub.note("measurement accepted")
                    start.answered = true
                    publishStep(world) { Hub.progress("done", listed) }
                    // Once after the first answer, and again after each further station.
                    val news =
                        extraUntil.isNaN() ||
                            whole < listed.size && goal?.let { whole >= it } == true
                    val offeredAt = bootTime()
                    if (
                        news &&
                            (listed.size == 2 || whole == listed.size) &&
                            reason == Visit.Reason.MEASURE &&
                            whole >= 2 &&
                            offerFinish(world, listed.size, m, unlisted)
                    ) {
                        goal = (whole + 1).takeIf { onward(cue, inWorld) != null }
                        // The cameras are closed after the last calculation. Start them again.
                        if (ending != null) {
                            unfinished = sight
                            wanted = Wish(goal)
                            return false
                        }
                        lookFor(goal)
                        continue
                    }
                    if (focus.request != null) continue
                    if (bootTime() - offeredAt >= OFFER) end = "finished after pause"
                    // The list can grow while the completion card is up or the cameras close.
                    if (currentList.size > listed.size) {
                        end = "list grew"
                        unfinished = sight
                        return false
                    }
                    break
                }
            }
            return true
        }

        /**
         * Keep the old solver private during Undo. It can finish a batch, but the guide cannot
         * publish it. At commit, take the surviving views including those five seconds.
         */
        private suspend fun edit(choice: StationChoice, m: Measure): Boolean {
            focus.clear()
            val selected = choice.selected(shown + unlisted) ?: return false
            val at = selected.at.p
            val before = sight
            val old = guide
            val left = shown - selected
            val beside = unlisted - selected
            val step = if (left.any { it.part >= 1 }) Step.OTHER else Step.FIND
            val cue = Cue(step, left, Way.AHEAD, null, Hint.NONE)
            val marks = left.filter { it.outlined && it.part >= 1 }
            val saved = progress
            // Without a picture the card would leap to where it waits for the first pose.
            fun show(): Boolean {
                val frame = drawing
                val stage = frame.stage ?: return false
                val h = head ?: return false
                if (frame.world != world) return false
                frame.picture =
                    Picture(
                        h,
                        marks.map { it.inStage(stage) },
                        stage = stage,
                        aim = Aim.FREE,
                        removed = stage * choice.place,
                        unlisted = beside.map { it.inStage(stage) },
                    )
                return true
            }
            if (!show()) drawing.picture = null
            // Taking down an independent outline does not withdraw a listed answer.
            val restore =
                if (selected in unlisted) null
                else {
                    publishStep(world) {
                        val restore = Hub.withdrawStation(start, at)
                        Hub.progress(
                            cue,
                            null,
                            Progress(Live.Phase.LOOKING, emptyList(), emptyList(), false),
                        )
                        restore
                    } ?: return true
                }
            val item = Removal(choice.number, bootTime())
            removal = item
            Hub.note("aim removed by hand")
            guide = old.without(at, (left + beside).map { it.at.p })
            ring = guide.glimpses
            unfinished = before.without(at, choice.eye)
            open = null
            reading.clear()
            progress = countOf(left, list?.size)
            part = .0
            say =
                Say(if (step == Step.FIND) R.string.find else R.string.other_more, R.string.aim_ring)
            while (scope.isActive && !stopped(m)) {
                if (undo === item) {
                    undo = null
                    if (restore != null) publishStep(world, restore) ?: return true
                    guide = old
                    ring = old.glimpses
                    unfinished = before
                    progress = saved
                    removal = null
                    Hub.note("aim undone")
                    return false
                }
                if (!item.canUndo(bootTime())) break
                show()
                delay(50)
            }
            removal = null
            if (stopped(m)) return true
            sight = before.without(at, choice.eye)
            unfinished = sight
            shown = left
            unlisted = beside
            more = MoreProgress()
            found = left.count { it.outlined }
            sounded.clear()
            filled.clear()
            advice = null
            aiming = Double.NaN
            standing = Double.NaN
            lastLean = null
            wish = null
            goal = null
            extraUntil = Double.NaN
            // FirstLens closed the cameras. The ordinary restart path checks Wake and
            // the tracking world again before a new session can open.
            if (ending != null) return true
            m.replace(sight)
            return false
        }

        private fun lookFor(goal: Int?) {
            if (goal == null) say = Say.again else reading.clear()
            extraUntil = bootTime() + if (goal == null) 4.0 else OFFER
        }

        // Apply the same veto as the late solver. A missing station alone is no disagreement.
        private fun conflicts(p: Progress): Boolean {
            val bad = sight.conflictingStation(guide.layout ?: return false) ?: return false
            return sight.misplaced(p) != bad
        }

        /** Finish cancels the guide. The closed survey can still improve this fit afterwards. */
        fun finishByHand(m: Measure) {
            val saved = guide.finish ?: return
            val listed = list ?: return
            if (
                listed !== currentList || stopped(m) ||
                    !saved.progress.trackable || conflicts(saved.progress)
            )
                return
            val around = m.surroundings() ?: sight.backdrops
            val bodies = bodiesOf(saved.progress, saved.cue.targets)
            if (Hub.answer(world, listed, saved.progress, sight, around, bodies)) {
                start.answered = true
                unfinished = null
                Hub.note("measurement accepted")
            }
        }

        /** The extra look goes on. False: it has ended, or the answer can be made anew. */
        private fun looksOn(cue: Cue, inWorld: Move, gaze: Gaze?): Boolean {
            val enough = goal
            if (enough == null) {
                showAnswer(confirmed(), unlisted, editable)
                return true
            }
            if (cue.step == Step.RETRY) return false
            val whole = cue.targets.count { it.outlined && it.part >= 1 }
            if (whole >= enough && sounded.add(whole)) Chime.MEASURED.play()
            val next = onward(cue, inWorld)
            if (next == null || cue.step == Step.DONE && whole >= enough) return false
            Play.follow(next)
            present(next, inWorld, gaze)
            part = next.targets.firstOrNull()?.part ?: .0
            progress = countOf(next.targets, list?.size)
            return true
        }

        private fun Cue.settled() =
            Cue(step, targets.sortedByDescending { it.part }, way, walk, hint)

        private fun updateList(current: List<Station>, m: Measure) {
            val next = current.takeIf { it.size >= 2 }
            if (list === next) return
            Hub.note("the PC has told ${current.size} stations")
            list = next
            more = MoreProgress()
            reading.clear()
            guide.layout = next?.let(::layoutOf)
            m.learn(next)
        }

        private fun stopped(m: Measure): Boolean {
            // Another world: everything that was measured belongs to the old one.
            if (Hub.room != world || !Hub.awake() || Hub.lost || m.ended) {
                end =
                    when {
                        !Hub.awake() -> "display off"
                        Hub.lost -> "lost"
                        Hub.room != world -> "world changed"
                        else -> "given up (worker stopped)"
                    }
                return true
            }

            return false
        }

        private fun readyPose(m: Measure, begun: Double): Move? {
            val ready = m.ready
            val track = Hub.track
            val pose = track.at(track.last - .013)
            // Tracking can stay live while the samples are too far apart to interpolate.
            if (ready && pose != null) readyAt = bootTime()
            else if (bootTime() - readyAt > 60) {
                if (ready) error("no usable head pose for 60 s")
                error("measurement not ready after 60 s")
            }
            if (pose == null) return null
            if (!ready) {
                // Leave the last cue in place during a quick reload. No picture was judged.
                if (started && bootTime() - readyAt < 2.0) return null
                reading.clear()
                // To ask for stations now would let the user think that shaking the head
                // helps.
                drawing.picture = head?.let { Picture(it, emptyList()) }
                say = Say.preparing
                return null
            }
            if (!started) Hub.note("ready after %.1f s".format(bootTime() - begun))
            started = true

            return Move(pose.r, pose.p)
        }

        private fun noteBars(parts: List<Pair<String, Double>>, begun: Double) {
            // Before matching the list the bars change order with progress.
            parts.forEachIndexed { i, bar ->
                if (bar.second >= 1 && filled.add(i))
                    Hub.note("guide: station ${i + 1} full after %.1f s".format(bootTime() - begun))
            }
        }

        private fun present(requested: Cue, inWorld: Move, gaze: Gaze?) {
            val view = drawing
            val stage = view.stage
            val h = head
            shown = requested.targets
            val safe = requested.forDisplay(inWorld)
            if (guide.aim.state == Aim.State.LET_GO) released = bootTime()
            val cue = guide.display(safe, inWorld).afterRelease(bootTime() - released)
            val ring =
                guide.aim.takeIf {
                    safe === requested &&
                        cue.step != Step.WALK &&
                        cue.step != Step.DONE &&
                        ending == null
                }
            val lean =
                cue.walk?.let { goal ->
                    lastLean?.takeIf { it.goal === goal }
                        ?: Lean(inWorld.p, goal).also { lastLean = it }
                }
            val prompt =
                guide.advice?.takeUnless {
                    safe !== requested ||
                        it.atWall && cue.step == Step.OTHER ||
                        ring?.state != Aim.State.ACCEPTED &&
                            (it.action == Advice.Action.CENTER || it.action == Advice.Action.LEAN)
                }
            if (
                ring?.state == Aim.State.READ ||
                    cue !== safe && (ring?.state == Aim.State.FREE || ring?.state == Aim.State.LET_GO)
            )
                reading.clear()
            val first = cue.targets.firstOrNull()
            val acquiring =
                first != null &&
                    first.part < 1 &&
                    cue.way == Way.AHEAD &&
                    (cue.step == Step.FIND || cue.step == Step.HOLD)
            if (h != null && view.world == world) {
                val frame = stage ?: if (resumed) cue.resumedFrame(h, inWorld) else null
                val marks =
                    when {
                        frame != null -> cue.targets.map { it.inStage(frame) }
                        acquiring ->
                            listOf(Target(h * inWorld.back() * first.at, .0, false))
                        else -> emptyList()
                    }
                view.picture =
                    Picture(
                        h,
                        marks,
                        displayWay(cue.way, prompt),
                        stage?.let { lean?.inStage(it) },
                        stage = frame,
                        search = searching(cue),
                        aim = ring?.inStage(frame ?: h * inWorld.back()),
                        removable =
                            if (stage != null && editable)
                                removable(
                                    bootTime(),
                                    inWorld,
                                    stage,
                                    if (ring?.state == Aim.State.READ) emptyList()
                                    else cue.targets + unlisted,
                                    gaze,
                                )
                            else null,
                        joined = cue.step == Step.DONE || cue.canFinish,
                        unlisted =
                            if (frame == null) emptyList() else unlisted.map { it.inStage(frame) },
                        come =
                            prompt?.action == Advice.Action.NEAR ||
                                prompt?.action == Advice.Action.MIDDLE,
                    )
            }
            val known = cue.targets.count { it.outlined }
            if (
                known > found &&
                    first?.outlined == true &&
                    cue.way == Way.AHEAD &&
                    (stage != null || stand == null)
            ) {
                found = known
                if (first.part < 1) Chime.FOUND.play()
            }
            val waiting = acquiring && (first?.outlined != true || stage == null && stand != null)
            if (!waiting) aiming = Double.NaN else if (aiming.isNaN()) aiming = bootTime()
            if (guide.advice?.action != advice) {
                advice = guide.advice?.action
                Hub.note("advice: ${advice ?: "none"}")
            }

            if (cue.step == Step.MORE) {
                reading.clear()
                say = lockedWords(Hub.locked, all = list?.size ?: 0).copy(waits = true)
            } else {
                val words =
                    cueWords(
                        cue,
                        lean?.left(inWorld),
                        list?.size,
                        prompt,
                        if (waiting && cue.hint != Hint.UNSURE) bootTime() - aiming else null,
                        showCount = resumed || cue !== requested,
                    )
                // Somebody who only turns the head has not understood what shall move.
                val stays = words.sweep && first?.reach?.let { it.width < .03 } == true
                if (!stays) standing = Double.NaN else if (standing.isNaN()) standing = bootTime()
                val next =
                    // Keep the reason for discarding the pictures visible with the advice.
                    if (apart(cue) && prompt != null)
                        words.copy(title = R.string.apart, more = words.title)
                    else if (stand != null && bootTime() - standing > 1.6)
                        words.copy(more = R.string.move_body)
                    else words
                say =
                    reading.caption(
                        bootTime(),
                        next,
                        cue.step,
                        stand != null,
                        guide.checkingDistance,
                        led = searching(cue) == Search.NONE,
                        ring = ring != null && stand != null,
                    )
                        .copy(enough = cue.canFinish)
                        .heard(ring?.state, say)
                if (Hub.ask != null) reading.clear()
            }
        }

        private fun savePair(cue: Cue, m: Measure) {
            val saved = guide.finish?.cue ?: cue
            val n = saved.targets.count { it.known && it.part >= 1 }
            if (!more.started || n > Hub.locked) {
                say = keptWords(caption)
                // This station is done: its words do not stay for the next one.
                reading.clear()
                Hub.keep(world, sight, saved, m.surroundings() ?: sight.backdrops)
                more.saved(bootTime())
                m.report().forEach { Hub.note("can finish: $it") }
            }
        }

        private fun report(m: Measure, cue: Cue, p: Progress, parts: List<Pair<String, Double>>) {
            m.report().forEachIndexed { i, s ->
                Hub.note(if (i == 0) "${cue.step}, hint ${cue.hint}: $s" else s)
            }
            // The guide wants more pictures than the solver, and an answer at rest.
            Hub.note(
                "guide: pictures %s of %d, bars %s, at rest %s"
                    .format(
                        p.stations.joinToString("/") { "${it.seen}" },
                        Guide.PICTURES,
                        parts.joinToString("/") { "%.2f".format(it.second) },
                        p.steady,
                    )
            )
        }
    }

    private suspend fun awaitList(world: String): Boolean {
        // The helper can use the saved sightings when the list arrives.
        publishStep { Hub.progress("idle") }
        while (scope.isActive && Hub.found == null && Hub.room == world) {
            delay(100)
            if (Hub.placingSweep) {
                say = Say.look
                continue
            }
            if (Hub.pc != null) {
                if (Hub.waking && Hub.say == "no_stations") {
                    say = wakingWords
                    continue
                }
                if (currentList.size == 1) {
                    say = lockedWords(Hub.locked, R.string.wait_second)
                    continue
                }
                val compared = compareWords(Hub.say, Hub.check, Hub.slow, Hub.locked)
                if (compared != null) {
                    say = compared
                    continue
                }
            }
            val why = waitingFor(if (Hub.pc != null) Hub.say else null, Hub.paired)
            say =
                if (Hub.sweepStorage == SweepStorage.NONE)
                    Say(R.string.locked, why, Hub.locked, end = true)
                else lockedWords(Hub.locked, why, saved = Hub.saved)
        }

        return Hub.found != null
    }

    private fun showAnswer(aligned: Boolean, unlisted: List<Target>, editable: Boolean = false) {
        val found = Hub.found
        found?.let(::tally)
        val h = head ?: return
        val frame = drawing
        val stage = frame.stage
        frame.picture =
            Picture(
                h,
                if (stage == null || found?.room != frame.world) emptyList()
                else found.marks(stage),
                one = aligned,
                stage = stage,
                removable =
                    if (editable && stage != null && found?.room == frame.world) {
                        val time = bootTime()
                        val inWorld = stage.back() * h
                        val gaze = stand?.gaze(time, inWorld)
                        removable(time, inWorld, stage, found.bodies + unlisted, gaze)
                    } else null,
                unlisted =
                    if (stage == null || found?.room != frame.world) emptyList()
                    else unlisted.map { it.inStage(stage) },
                joined = true,
            )
    }

    /** The station that the user looks at closely. Its name tells the way back for a wrong one. */
    private fun removable(now: Double, inWorld: Move, stage: Move, targets: List<Target>, gaze: Gaze?): StationChoice? {
        val caption = stand?.caption
        return focus.next(now, inWorld, targets, gaze, caption?.open?.inFrame(stage.back()), caption?.pointed == true)
    }

    /** The points on the card, the ticks at the stations and the title all come from the answer. */
    private fun tally(found: Found) {
        if (reason == Visit.Reason.MEASURE) {
            val done = found.count.done
            progress = Count(done, maxOf(done, currentList.size), currentList.isNotEmpty())
        }
    }

    /** A complete one goes first: the ring of the guide is for a first station that is not. */
    private fun Found.marks(stage: Move) =
        bodies.sortedByDescending { it.part }.map { it.inStage(stage) }

    /**
     * The result stays until the user chooses. Only the button adds one more sweep: at this moment
     * the user still looks at the station, so a look is no wish to go on. The cameras do not wait
     * longer than [OFFER]. After that only Finish is left.
     */
    private suspend fun offerFinish(
        world: String,
        stations: Int,
        m: Measure,
        unlisted: List<Target>,
    ): Boolean {
        if (stand == null) return false
        fun current() =
            Hub.room == world &&
                Hub.found != null &&
                currentList.size == stations &&
                !needsWalk(Hub.say) &&
                !Hub.lost &&
                !m.ended &&
                m.problem == null

        stay = false
        val until = bootTime() + OFFER
        while (
            scope.isActive && current() && !stay && focus.request == null && bootTime() < until
        ) {
            // Without a Stage pose the card cannot pin. Stop the cameras.
            if (head == null && stand?.awaitingPose == false) return false
            val aligned = confirmed()
            soundWhenAligned(aligned)
            showAnswer(aligned, unlisted, editable = m is CameraMeasure)
            say = finishWords(aligned, progress)
            delay(60)
        }
        return stay && focus.request == null
    }

    private suspend fun measured(): Boolean {
        if (Hub.found != null) return true
        if (Hub.correcting()) {
            drawing.picture = head?.let { Picture(it, emptyList()) }
            say = Say(R.string.look_again)
            while (scope.isActive && Hub.correcting()) delay(90)
        }
        return Hub.found != null
    }

    private fun confirmed() =
        Hub.pc != null && Hub.found != null && Hub.say == "aligned" && !Hub.lost

    private fun soundWhenAligned(aligned: Boolean) {
        if (!announced && aligned) {
            announced = true
            Chime.ALIGNED.play()
        }
    }

    private fun result(aligned: Boolean) =
        GuideResult(
            aligned,
            Hub.say,
            Hub.pc != null,
            Hub.paired,
            progress,
            Hub.check,
            Hub.slow,
            Hub.saved,
            Hub.waking,
        )

    private fun doneText() {
        if (Hub.sweepStorage == SweepStorage.PREVIOUS) Hub.found?.let(::tally)
        val aligned = confirmed()
        soundWhenAligned(aligned)
        say = result(aligned).done()
    }

    // The edge arrow asks for a head turn. Do not show it during a different action.
    private fun displayWay(way: Way, advice: Advice?) =
        when (advice?.action) {
            null,
            Advice.Action.FIND,
            Advice.Action.CENTER -> way
            else -> Way.AHEAD
        }

    /** The user holds the controllers and sees if SteamVR has them in the same place. */
    private suspend fun check() {
        var lastStations: List<Station>? = null
        while (scope.isActive) {
            delay(15)
            val h = head ?: continue
            if (!measured()) return
            val found = Hub.found ?: return
            val frame = drawing
            if (frame.world != found.room) continue
            val stage = frame.stage
            tally(found)
            val stations = found.stations
            if (stations !== lastStations) {
                publishStep(found.room) { Hub.progress("check", found.shown) }
                lastStations = stations
            }
            val aligned = confirmed()
            soundWhenAligned(aligned)
            val devices = Hub.devices
            val hands =
                if (aligned && stage != null) rings(devices, stage, bootTime()) else emptyList()
            frame.picture =
                Picture(
                    h,
                    // The PC can correct its list, and the headset its world: always the newest.
                    if (stage == null) emptyList() else found.marks(stage),
                    one = aligned,
                    devices = hands,
                    stage = stage,
                )
            say =
                result(aligned)
                    .hands(stand?.marksReady != false, stage != null, hands.size, devices.size)
        }
    }

    // A late tick must not replace idle or put old places into the next world.
    private inline fun <T> publishStep(world: String? = null, update: () -> T): T? =
        synchronized(outgoing) {
            scope.ensureActive()
            if (world == null || world == Hub.room && currentRoom()) update() else null
        }

    override fun close() {
        scope.cancel()
        stand?.stopEyes()
        drawing.picture = null
        if (reason == Visit.Reason.RECALL) return
        // Reading the last card must not use up the three minutes to resume.
        val last =
            synchronized(outgoing) {
                Hub.progress("idle")
                retry.also { retry = null }
            }
        last?.sight?.let { Hub.leave(last.world, it) }
    }

    companion object {
        /** The cameras stay open for another sweep this long after the result, s. */
        private const val OFFER = 60.0
        /** So long the room waits for the known place, s. */
        private const val RECALL = 20.0
    }
}
