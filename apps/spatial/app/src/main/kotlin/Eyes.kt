package io.github.haor.overlap

import android.content.Context
import android.os.SystemClock
import android.system.ErrnoException
import android.util.Log
import io.github.haor.overlap.core.Backdrops
import io.github.haor.overlap.core.CameraClock
import io.github.haor.overlap.core.Find
import io.github.haor.overlap.core.Gate
import io.github.haor.overlap.core.Guide
import io.github.haor.overlap.core.LateAnswer
import io.github.haor.overlap.core.LensPlan
import io.github.haor.overlap.core.LensSurvey
import io.github.haor.overlap.core.Live
import io.github.haor.overlap.core.Net
import io.github.haor.overlap.core.NoOutput
import io.github.haor.overlap.core.NoUnit
import io.github.haor.overlap.core.Patch
import io.github.haor.overlap.core.Places
import io.github.haor.overlap.core.Pose
import io.github.haor.overlap.core.PoseTrack
import io.github.haor.overlap.core.Processor
import io.github.haor.overlap.core.Progress
import io.github.haor.overlap.core.Recall
import io.github.haor.overlap.core.SelfCal
import io.github.haor.overlap.core.Shot
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.Spot
import io.github.haor.overlap.core.Standstill
import io.github.haor.overlap.core.View
import io.github.haor.overlap.core.calmPicture
import io.github.haor.overlap.core.firstPlacement
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.surveyProgress
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// A visit can queue at most sixteen feature reads and two fits. A new visit
// shares the same lane with a closing one, even across a quick camera restart.
private val lensWorker =
    Executors.newSingleThreadExecutor { work ->
        Thread(work, "camera calibration").apply { priority = Thread.NORM_PRIORITY - 1 }
    }

// Exception messages can contain paths and input data. Only report an explicit numeric code.
private val serviceCode = Regex("""(?i)\b(?:error[ _-]?)?code\s*[:=]\s*(-?\d{1,9})\b""")

internal fun pictureFailure(error: Exception): String {
    val causes = generateSequence<Throwable>(error) { it.cause }.take(8)
    val code =
        causes.firstNotNullOfOrNull {
            if (it is ErrnoException) it.errno
            else serviceCode.find(it.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
        }
    return "type=${error.javaClass.simpleName} code=${code ?: "-"}"
}

/** The camera counts attempts. The finder sees only the copies with a usable timestamp. */
internal class FinderBurst {
    private var attempts = 0
    @Volatile private var complete = false

    fun exhausted(): Boolean {
        if (attempts < 5) {
            attempts++
            return false
        }
        // The last copy is already queued. Its outline may allow the camera to resume.
        complete = true
        return true
    }

    inline fun <T> poll(
        pictures: ArrayBlockingQueue<T>,
        found: Boolean,
        end: () -> Nothing,
    ): T? {
        // Read completion before polling so a concurrent final copy cannot be skipped.
        val last = complete
        val next = pictures.poll()
        if (last && next == null && !found) end()
        return next
    }
}

/**
 * The cameras, networks and solver have separate threads. A background job reads a bounded set of
 * grey copies once, without holding either camera buffer. The cameras open only when [mayOpen] says
 * so (see Wake), and their session ends when the display goes off.
 *
 * Without a list of the stations it collects what stands where; the list may come later.
 */
class CameraMeasure(
    private val context: Context,
    private val kit: Kit,
    private val brain: Brain,
    private val track: PoseTrack,
    list: List<Station>?,
    sight: Sightings,
    /** Somebody plays meanwhile: leave the headset its power. */
    private val quiet: Boolean,
    private val wanted: () -> Boolean,
    private val mayOpen: () -> Boolean,
    private val recall: Recall? = null,
) : Measure {
    private val epoch = Hub.epoch
    private val world = Hub.room

    private fun awake() = Hub.mayUseCamera() && Hub.epoch == epoch && Hub.room == world

    // The solver finishes its current batch on its own instance. Neither its preview nor
    // its completed answer can cross a change of measurement, even with the same PC list.
    @Volatile private var selected = sight
    private var working = sight
    private val gate = Gate()
    @Volatile private var requested = list
    private var applied = list
    @Volatile private var live = list?.let(::solverFor)

    private inner class Update(val list: List<Station>?, val progress: Progress) {
        val source = working
    }

    @Volatile private var update: Update? = null
    @Volatile private var latest = emptyList<Spot>()

    private fun solverFor(list: List<Station>, sight: Sightings = working): Live {
        sight.housingPrior = Hub.housingFor(list)
        val shapes = kit.shapes(kindOf(list))
        return Live(
            sight.rig,
            layoutOf(list),
            shapes,
            gate,
            judge = kit.judge(shapes, gate, sight.rig),
            say = ::say,
            sight = sight,
            overlap = sight !== working,
            reference = { eye -> Hub.referenceFor(world, list, eye) },
        )
    }

    init {
        if (list == null && recall == null) sight.judge = kit.judge(kit.shapes(), gate, sight.rig)
    }

    override fun excluded() = selected.excluded(latest)

    override fun replace(next: Sightings) {
        check(closing == null && recall == null)
        selected = next
        published = next
        views?.sight = next
        solver?.wake()
    }

    override fun learn(list: List<Station>?) {
        requested = list
    }

    @Volatile private var alive = true
    @Volatile private var loaded = false
    @Volatile
    override var problem: String? = null
        private set

    private class Two {
        val left = ByteArray(Device.image.bytes)
        val right = ByteArray(Device.image.bytes)
        val small = ByteArray(SIDE * SIDE * 3)

        fun cut(eye: Int, x: Int, y: Int, w: Int, h: Int) =
            cut(if (eye == 0) left else right, x, y, w, h)
    }

    private val backdrops = Backdrops(recall?.rig ?: sight.rig)
    private val visit = if (recall == null) SurveyVisit.begin(world, epoch) else null
    private val views = if (recall == null) LensSurvey(sight, Hub::note) else null

    private val plan = LensPlan()

    // An interrupted visit can go on with the lens of its own prefix. Only a stored lens counts.
    private val cold = SELF_CALIBRATION && Hub.memory.calibration?.verified != true
    @Volatile private var closing: FirstLens? = null
    private var published = sight

    override fun complete(p: Progress?): Final? {
        if (!cold) return Final(p, selected)
        val end = closing ?: firstLens(p, requested).also { closing = it }
        val done = end.answer(views?.surroundings) ?: return null
        published = done.sight ?: selected
        return done
    }

    private fun firstLens(first: Progress?, list: List<Station>?): FirstLens {
        fun place(trial: Sightings): Progress? {
            return solverFor(list ?: return null, trial).firstPlacement(first)
        }
        return FirstLens(
            first,
            selected,
            lensWorker,
            ::awake,
            SelfCal.Estimate::keep,
            ::place,
            ::bootTime,
            Hub::note,
        )
    }

    override fun surroundings() = views?.surroundingsWith(published)

    @Volatile private var incompatible = false
    private var firstView = Double.NaN
    private var selectedAt = Double.NaN
    // Only the serial worker reads or writes these values.
    private var fitForStorage: SelfCal.Estimate? = null
    private var featureMs = .0
    private val closed = AtomicBoolean()
    private val probing = recall?.canPlace == true
    private val burst = FinderBurst()
    private var pictureStep = ""
    private var fitting = false

    /** Both pictures of one moment, and the small one for the finder. */
    private class Look(val id: Int, val two: Two, val time: Double)

    // A glance may end before the cold finder is ready. Buffer just that first burst.
    private val buffers = if (recall == null) 2 else Recall.PICTURES
    private val free = ArrayBlockingQueue<Two>(buffers).apply { repeat(buffers) { add(Two()) } }
    private val looks = ArrayBlockingQueue<Look>(if (recall == null) 1 else buffers)
    /** How many pictures there were; an earlier measurement can have left some of its own. */
    @Volatile private var id = 0
    private val firstId = sight.nextId
    @Volatile private var copies = 0
    private var cameraFailures = 0
    private val begun = bootTime()
    private var light: Int? = null
    private var firstBody: Double? = null
    /** When the first picture came and when the networks were ready, s after the start. */
    @Volatile private var firstPicture = Double.NaN
    @Volatile private var firstNetworks = Double.NaN
    @Volatile private var runsOn: Processor<Backend>? = null
    override val ended
        get() = !alive || !awake() || quiet && incompatible

    override val ready
        get() = loaded && cost.used > 0

    private val cost = Cost.begin(if (quiet) "quiet" else "measure")
    internal val finderPictures
        get() = cost.used.takeUnless { it == 0 && (cost.findErrors > 0 || problem != null) }

    // The short looks during play would push out the measurements.
    private val trace = if (quiet) null else Trace(context)
    private val solver = if (recall == null) Solving() else null
    private val cameras = Thread({ guarded("cameras", ::see) }, "cameras").apply { start() }
    private val networks = Thread({ guarded("networks", ::think) }, "networks").apply { start() }

    private fun say(s: String) {
        Log.i(TAG, s)
    }

    private fun guarded(name: String, work: () -> Unit) {
        try {
            work()
        } catch (_: InterruptedException) {} catch (e: Exception) {
            Log.e(TAG, name, e)
            Hub.note("$name ended: $e")
            problem = e.message ?: e.javaClass.simpleName
        } catch (e: LinkageError) {
            Log.e(TAG, name, e)
            Hub.note("$name ended: $e")
            problem = "SpatialML"
        } finally {
            alive = false
            gate.close()
        }
    }

    override fun progress(): Progress {
        if (incompatible)
            return Progress(
                Live.Phase.LOOKING,
                emptyList(),
                emptyList(),
                false,
                incompatible = true,
            )
        val sight = selected
        val frame = sight.allowed(latest)
        val current = update?.takeIf { it.source === sight && it.list === requested }?.progress
        // The calculation can take seconds. The user still sees that the station is followed.
        if (current != null && (current.refitting || current.stations.isNotEmpty()))
            return current.refreshed(frame, bootTime(), sight)
        // Sightings publishes single-station outlines before the joint fit asks for more crops.
        return Progress(
            current?.phase ?: Live.Phase.LOOKING,
            sight.preview(frame, bootTime()),
            emptyList(),
            false,
            unverified = sight.unverified,
            surveyed = plan.surveyed(),
            rejected = sight.rejected,
            solvedThrough = current?.solvedThrough ?: Double.NEGATIVE_INFINITY,
        )
    }

    override fun report(): List<String> {
        val live = live?.takeIf { it.sight === selected }
        trace?.save(live)
        return listOf(
            "%.1f s, %d pictures, the first after %.1f s; networks after %.1f s on %s; %d readbacks"
                .format(bootTime() - begun, id, firstPicture, firstNetworks, runsOn, copies)
        ) +
            (live?.report()
                ?: listOf(
                    "no list; " +
                        selected.spotted.take(6).joinToString {
                            "%.1f points%s, side %.2f m"
                                .format(it.worth, if (it.body == null) "" else " clear", it.side)
                        }
                ))
    }

    override fun close() {
        if (!stop()) return
        val survey = views ?: return
        if (survey.count == 0 || incompatible) return
        // The helper waits off the camera and UI threads. All selected descriptors and
        // even a late fit belong to this visit before it is considered for storage.
        val last = lensWorker.submit<SelfCal.Estimate?> { fitForStorage }
        Hub.afterVisit(ClosedSurvey(checkNotNull(visit), survey, published) { last.get() })
    }

    private fun stop(): Boolean {
        if (!closed.compareAndSet(false, true)) return false
        alive = false
        gate.close()
        solver?.close()
        networks.interrupt()
        cameras.join()
        networks.join()
        recall?.let {
            val delta = it.bodyDelta?.let { d -> "%.1f".format(d) } ?: "-"
            val after = firstBody?.let { t -> "%.3f".format(t) } ?: "-"
            Hub.note(
                "recall view: station=${it.sawBody} support=${it.support} rival=${it.second} " +
                    "body=${delta}deg light=${light ?: "-"} turned=${it.oblique} after=${after}s"
            )
        }
        cost.close()
        trace?.save(live)
        if (!quiet) Hub.note(live?.cameraReport() ?: "camera fit unknown: no station list")
        return true
    }

    /** False: the display went off, or nobody wants pictures any more. */
    private fun waitToOpen(): Boolean {
        while (alive && awake() && wanted()) {
            if (mayOpen()) return true
            Thread.sleep(50)
        }
        return false
    }

    private class Stalled(reason: String) : IllegalStateException(reason)

    private fun see() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_LESS_FAVORABLE * 2)
        while (alive) {
            try {
                if (!waitToOpen()) return
                Ml(context, Hub.visionHost, Device.image.width, Device.image.height) {
                        alive && awake() && wanted()
                    }
                    .use { ml -> watch(Session(ml)) }
                // The last calculations still need the networks.
                while (closing != null && alive && awake()) Thread.sleep(50)
                return
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                if (e is Stalled) throw e
                // The service was seen to fail in the middle of a visit. A new session goes on.
                if (!alive) return
                Log.w(TAG, "cameras failed", e)
                Hub.note("cameras failed after picture $id: $e")
                if (++cameraFailures > 6) throw e
            }
            repeat(6 * cameraFailures) {
                if (!alive || !awake()) return
                Thread.sleep(50)
            }
        }
    }

    /** Takes pictures until the display goes off. */
    private fun watch(session: Session) {
        // A pose can expire during setup. Wait for a fresh one in this session.
        val exposure = session.ml.exposure
        var last: IntArray? = null
        val still = Standstill(3000)
        var copied = 0L
        while (alive && awake() && closing == null) {
            val start = SystemClock.elapsedRealtime()
            val interval =
                when {
                    recall != null -> 170L
                    quiet -> 251L
                    else -> ((runsOn ?: Hub.processors.last).interval * 1000).toLong()
                }
            val wait =
                exposure.waitForPicture(
                    id > 0,
                    copied + interval - start,
                    quiet,
                    { loaded || recall != null },
                    { if (recall == null) looks.isNotEmpty() else free.isEmpty() },
                )
            if (wait > 0) {
                Thread.sleep(wait)
                continue
            }
            // In an unknown room even a cold finder must finish on its first burst.
            if (probing && latest.isEmpty() && burst.exhausted()) {
                if (copies == 0) {
                    // Only the end of the whole look: a new session would open the cameras again.
                    Hub.note("recall: no usable picture in the finder burst")
                    alive = false
                    return
                }
                Thread.sleep(20)
                continue
            }
            val stamp = cost.camera.time(session::take)
            if (stamp == null) {
                still.over()
                Thread.sleep(10)
                continue
            }
            cost.taken++
            val repeated = stamp.contentEquals(last)
            val previous = session.clock.source
            val time = if (repeated) null else session.timeOf(stamp)
            if (time == null) {
                if (repeated) cost.repeat++ else cost.noPose++
                // A working service can keep returning a frozen picture, even an empty first stamp.
                if (still.goesOn(start, SystemClock.elapsedRealtime()) && alive && awake())
                    throw Stalled(
                        if (repeated) "camera timestamp stopped" else "unknown camera clock"
                    )
                Thread.sleep(10)
                continue
            }
            still.over()
            if (!quiet && (last == null || previous != session.clock.source))
                Hub.note("camera clock ${session.clock.source ?: "undecided"} at picture ${id + 1}")
            last = stamp
            if (id++ == 0) firstPicture = bootTime() - begun
            if (!loaded && recall == null) cost.cold++
            else if (recall == null && looks.isNotEmpty() || start - copied < interval) cost.busy++
            else
                free.poll()?.let { two ->
                    copied = start
                    try {
                        cost.copy.time {
                            session.copy.run()
                            session.ml.readRows(session.left, two.left, Device.image.height)
                            session.ml.readRows(session.right, two.right, Device.image.height)
                            session.ml.readRows(session.small, two.small, SIDE)
                        }
                        copies++
                        if (!looks.offer(Look(firstId + id, two, time))) {
                            cost.busy++
                            free.add(two)
                        }
                    } catch (e: Exception) {
                        if (e !is InterruptedException) cost.copyErrors++
                        free.add(two)
                        throw e
                    }
                } ?: run { cost.busy++ }
            if (id % 30 == 0) cameraFailures = 0
            val pace = if (quiet) 100 else 25
            val next = start + pace
            while (alive && awake()) {
                val left = next - SystemClock.elapsedRealtime()
                if (left <= 0) break
                Thread.sleep(minOf(left, 25L))
            }
        }
    }

    private fun think() {
        for (go in 1..4) {
            try {
                if (!alive || !awake()) return
                brain.run(recall != null, ::serve)
                return
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                if (!alive || !awake()) return
                if (e is NoUnit || go == 4) throw e
                Hub.note("the networks are loaded again ($go)")
                Thread.sleep(500L * go)
            }
        }
    }

    private fun serve(t: Brain.Tools) {
        if (firstNetworks.isNaN()) firstNetworks = bootTime() - begun
        runsOn = t.processor
        loaded = true
        val net = cost.timed(t.net)
        val judge = recall?.let { kit.judge(it, net) }
        var pictureFailures = 0
        try {
            while (alive && awake()) {
                val end = closing
                if (end != null) {
                    if (!fitting) {
                        fitting = true
                        fitAll(end)
                    }
                    gate.serve(20, net, 4)
                    continue
                }
                val look = burst.poll(looks, latest.isNotEmpty()) { return }
                if (look == null) {
                    gate.serve(20, net, 4)
                    continue
                }
                try {
                    val found =
                        cost.finder.time {
                            t.find(look.two.small) { pictureStep = it }
                        }
                    pictureStep = "pose"
                    val spots = take(look, found, net)
                    if (recall != null) {
                        pictureStep = "solve"
                        val answer =
                            cost.solver.time {
                                recall.take(spots, checkNotNull(judge), Hub.floor, Hub.mapStill) {
                                    backdrops.read(it, look.two.left, look.two.right)
                                }
                            }
                        cost.used++
                        if (light == null) {
                            val rgb = look.two.small
                            val sample = rgb.indices step 16
                            light = sample.sumOf { rgb[it].toInt() and 255 } / sample.count()
                        }
                        if (recall.sawBody && firstBody == null) firstBody = look.time - begun
                        // One empty probe on a warm finder. On a cold start also try the
                        // pictures already captured while it was loading.
                        if (
                            answer != null ||
                                recall.conflict ||
                                cost.used >= 8 ||
                                spots.isEmpty() && looks.isEmpty() && latest.isEmpty()
                        )
                            return
                    } else cost.used++
                    pictureFailures = 0
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: NoOutput) {
                    cost.findErrors++
                    throw e
                } catch (e: Exception) {
                    cost.findErrors++
                    // One picture may fail. Loading the networks again takes seconds.
                    if (recall == null) Log.w(TAG, "picture ${look.id}", e)
                    else if (cost.findErrors == 1)
                        Hub.note(
                            "recall picture failed on ${t.processor} at $pictureStep ${pictureFailure(e)}"
                        )
                    if (t.resting || ++pictureFailures > 5) throw e
                } finally {
                    free.add(look.two)
                }
                // Once both stations have enough views, following can use at most one new
                // picture per 200 ms. Give the precise network the rest of that interval.
                val confirming =
                    update?.progress?.stations?.count { it.seen >= Guide.PICTURES } ?: 0
                gate.serve(if (confirming >= 2) 150 else 45, net, 2)
            }
        } finally {
            loaded = false
        }
    }

    private fun take(look: Look, found: List<Detection>, net: Net): List<Spot> {
        if (found.isEmpty() && recall != null) return emptyList()
        // The head pose arrives a few ms after the picture.
        val end = SystemClock.elapsedRealtime() + 120
        while (
            alive && awake() && track.last < look.time + .013 && SystemClock.elapsedRealtime() < end
        ) gate.serve(6, net)
        val pose =
            track.at(look.time)
                ?: run {
                    cost.noPose++
                    return emptyList()
                }
        if (found.isEmpty()) {
            remember(look, pose, emptyList())
            return emptyList()
        }
        val finds = found.map(Detection::inPicture)
        trace?.add(look.id, pose, finds)
        val spots =
            selected.spots(look.id, pose, finds) { eye, x, y, w, h ->
                cost.crop.time { look.two.cut(eye, x, y, w, h) }
            }
        if (recall == null) remember(look, pose, spots)
        if (spots.isNotEmpty()) {
            latest = spots
            solver?.give(spots)
        }
        return spots
    }

    /** The worker owns a copy before the network returns the camera buffers. */
    private fun remember(look: Look, pose: Pose, spots: List<Spot>) {
        val survey = views ?: return
        val before = survey.count
        survey.select(pose, spots, SELF_CALIBRATION) { at ->
            survey.capture(at, pose, look.two.left, look.two.right)
        }
        if (!SELF_CALIBRATION) return
        val now = bootTime()
        if (firstView.isNaN()) firstView = pose.t
        val extract =
            if (survey.count != before) survey.extraction()
            else survey.fill(pose, spots, look.two.left, look.two.right)
        if (extract != null) {
            if (selectedAt.isNaN()) selectedAt = now
            lensWorker.execute {
                if (visit?.superseded == true || !awake()) return@execute
                val start = bootTime()
                try {
                    extract()
                } catch (e: Exception) {
                    Log.e(TAG, "camera features", e)
                } finally {
                    featureMs += (bootTime() - start) * 1000
                }
            }
        }
        if (!plan.submit(now, survey.count, survey.ready(pose.t - firstView))) return
        val prefix = survey.snapshot()
        val count = prefix.count
        val selected = selectedAt
        lensWorker.execute {
            val start = bootTime()
            val fit =
                try {
                    prefix.read(true) { visit?.superseded != true && awake() }
                } catch (e: Exception) {
                    Log.e(TAG, "camera calibration", e)
                    null
                }
            fitForStorage = fit
            val end = bootTime()
            val timely = plan.complete(end, fit, prefix.incompatible)
            Hub.note(
                "camera survey: %d views, features %.0f ms, fit %.0f ms, wall %.0f ms, timely %s"
                    .format(count, featureMs, (end - start) * 1000, (end - selected) * 1000, timely)
            )
        }
    }

    /** The network thread owns the survey. It takes no more pictures now. */
    private fun fitAll(end: FirstLens) {
        val all = checkNotNull(views).snapshot(whole = true)
        lensWorker.execute {
            if (!awake()) return@execute
            val fit =
                try {
                    all.read(true, ::awake)?.takeIf { it.verified }
                } catch (e: Exception) {
                    Log.e(TAG, "camera calibration", e)
                    null
                }
            end.fitted(all, fit, fitForStorage)
            solver?.wake()
            if (fit != null) fitForStorage = fit
        }
    }

    /** The calculation on a thread of its own: the pictures never wait for it. */
    private inner class Solving : AutoCloseable {
        private val todo = LinkedBlockingDeque<List<Spot>>(24)
        private val thread =
            Thread({ guarded("calculation", ::work) }, "calculation").apply {
                priority = Thread.NORM_PRIORITY - 1
                start()
            }

        fun give(s: List<Spot>) {
            while (!todo.offerLast(s)) if (todo.pollFirst() != null) cost.evicted++
        }

        // The cameras have stopped. Wake the solver without evicting a queued picture.
        fun wake() {
            todo.offerLast(emptyList())
        }

        override fun close() {
            thread.interrupt()
            thread.join()
        }

        private fun work() {
            var decided = !SELF_CALIBRATION
            while (alive) {
                val new = ArrayList<List<Spot>>()
                todo.pollFirst(200, TimeUnit.MILLISECONDS)?.let { if (it.isNotEmpty()) new += it }
                todo.drainTo(new)
                closing?.takeIf { it.ready }?.let { cost.solver.time(it::solve) }
                val list = requested
                val sight = selected
                val replacing = sight !== working || sight.needsReview
                val changed = list !== applied || replacing
                val check = if (decided) null else plan.poll(bootTime())
                if (new.isEmpty() && !changed && check == null) continue
                cost.solver.time {
                    if (replacing) {
                        working = sight
                        live = null
                        update = null
                        sight.judge = kit.judge(kit.shapes(kindOf(list.orEmpty())), gate, sight.rig)
                        if (sight.needsReview) sight.remeasure()
                    }
                    var reset = false
                    if (check != null) {
                        decided = plan.finished()
                        incompatible = check.incompatible
                        if (check.expired) Hub.note("camera survey: deadline expired")
                        if (incompatible) return@time
                        // Do not change a camera after the guide has seen a steady answer.
                        if (check.apply) {
                            reset =
                                sight.updateLens(check.fit, live.takeUnless { changed }) {
                                    kit.judge(kit.shapes(), gate, it)
                                }
                            if (reset && !changed && list != null)
                                update = update?.let { Update(list, it.progress.duringRefit()) }
                        }
                        if (reset) latest = emptyList()
                        if (sight.unverified)
                            Hub.note("camera not verified, include survey uncertainty")
                    }
                    if (changed || reset) {
                        if (changed) update = null
                        if (list == null) sight.judge = kit.judge(kit.shapes(), gate, sight.rig)
                        live = list?.let(::solverFor)?.also(Live::settle)
                        applied = list
                    }
                    val current = live
                    val shots = sight.allowed(sight.project(new.flatten()))
                    if (current == null) sight.take(shots)
                    else {
                        val surveyed = decided || plan.surveyed()
                        if (shots.isNotEmpty())
                            current.feed(shots) {
                                // Comparing other station orders can take another whole sweep.
                                if (!quiet)
                                    update = Update(applied, surveyProgress(current, false, surveyed))
                            }
                        if (!decided && current.steady) plan.steady(bootTime())
                        update =
                            Update(
                                applied,
                                surveyProgress(current, decided && current.steady, surveyed),
                            )
                    }
                }
            }
        }
    }
}

/**
 * The answer for a list that came after the stations were seen: no camera and no user is needed. It
 * returns null when what was seen is not enough.
 */
internal fun lateAnswer(
    kit: Kit,
    brain: Brain,
    list: List<Station>,
    sight: Sightings,
    rejected: (Rejection) -> Unit = {},
    wanted: () -> Boolean = { true },
): Progress? {
    val gate = Gate()
    val shapes = kit.shapes(kindOf(list))
    val live =
        Live(
            sight.rig,
            layoutOf(list),
            shapes,
            gate,
            judge = kit.judge(shapes, gate, sight.rig),
            say = { Log.i(TAG, it) },
            sight = sight,
        )
    val cost = Cost.begin("late")
    var answer: LateAnswer? = null
    val work =
        Thread(
                {
                    try {
                        answer = cost.solver.time { live.settleLate() }
                    } catch (_: InterruptedException) {} catch (e: Exception) {
                        Log.e(TAG, "late answer", e)
                    }
                },
                "late answer",
            )
            .apply { priority = Thread.NORM_PRIORITY - 1 }
    try {
        brain.outlines { ml, precise ->
            if (!wanted()) return@outlines
            val net = cost.timed(precise)
            if (work.state == Thread.State.NEW) work.start()
            // Return the shared networks between batches. Closing the gate wakes the solver.
            while (work.isAlive && wanted()) {
                ml.checkActive()
                gate.serve(45, net, 10)
            }
        }
    } finally {
        gate.close()
        work.join()
        cost.close()
    }
    if (!wanted()) return null
    Hub.note(live.cameraReport())
    val good = answer is LateAnswer.Ready
    live.report().forEach { Hub.note("late answer ${if (good) "" else "not "}good: $it") }
    Trace(Hub.context).saveLate(live)
    when (val result = answer) {
        is LateAnswer.Ready -> return result.progress
        LateAnswer.Accuracy -> rejected(Rejection.ACCURACY)
        LateAnswer.ListMismatch -> rejected(Rejection.LIST)
        null -> Unit
    }
    return null
}

/** What one session with the cameras holds. */
internal open class Pictures(val ml: Ml) {
    val left = ml.image(Device.image.height, Device.image.width)
    val right = ml.image(Device.image.height, Device.image.width)
    val clock = CameraClock()
    private val stamp = ml.stamp()
    private val lens = ml.floats(3, 3)
    private val camera = ml.camera(right, left, stamp, lens)

    /** Takes a picture and gives its time stamp. The first run opens the cameras. */
    fun take(): IntArray? {
        if (!camera.run()) return null
        return ml.read(stamp) { b -> IntArray(4) { b.getInt(4 * it) } }
    }
}

/** A single dated stereo pair. Close the camera before reading points. No network is needed. */
internal fun roomView(
    context: Context,
    track: PoseTrack,
    reader: Backdrops,
    wanted: () -> Boolean,
    probe: Places.Probe,
): View? {
    if (!wanted() || !Hub.camerasMayOpen()) return probe.stop("blocked")
    Ml(context, Hub.visionHost, Device.image.width, Device.image.height, active = wanted).use { ml ->
        val camera = Pictures(ml)
        var pose: Pose? = null
        fun shot(): Shot {
            // CameraClock needs two distinct stamps, sometimes three after a wake.
            val time = camera.take()?.let(camera::timeOf) ?: return Shot.NONE
            val at = track.poseAt(time, wanted) ?: return Shot.NO_POSE
            pose = at
            return if (turning(at)) Shot.TURNING else Shot.CALM
        }
        calmPicture(
                ::bootTime,
                Thread::sleep,
                { wanted() && Hub.camerasMayOpen() },
                { track.now()?.let(::turning) != false },
                ::shot,
            )
            ?.let {
                return probe.stop(it)
            }
        return camera.view(checkNotNull(pose), reader, probe, ByteArray(Device.image.bytes))
    }
}

/** The pose at the time of a picture. It arrives a few ms later. */
internal fun PoseTrack.poseAt(time: Double, wanted: () -> Boolean): Pose? {
    val end = bootTime() + .12
    while (wanted() && last < time + .013 && bootTime() < end) Thread.sleep(4)
    return at(time)
}

/** Small grey copies of the newest pair, read through one buffer. */
internal fun Pictures.view(
    pose: Pose,
    reader: Backdrops,
    probe: Places.Probe,
    pixels: ByteArray,
): View {
    var current = -1
    return reader.view(pose) { eye, x, y, w, h ->
        if (eye != current) {
            ml.readRows(if (eye == 0) left else right, pixels, Device.image.height)
            if (eye == 0) {
                val sample = pixels.indices step 256
                probe.light = sample.sumOf { pixels[it].toInt() and 255 } / sample.count()
            }
            current = eye
        }
        cut(pixels, x, y, w, h)
    }
}

/** From the small picture of the finder to the full one. */
internal fun Detection.inPicture() =
    Find(score, FloatArray(2 * POINTS) { points[it] * (if (it % 2 == 0) Device.image.width else Device.image.height) / SIDE })

/** Too fast for the points of the surroundings. Outlines allow more, see [calm]. */
private fun turning(p: Pose) = norm(p.w) > .5

/** The same with a small copy for the finder. */
internal open class Session(ml: Ml) : Pictures(ml) {
    val small = ml.image(SIDE, SIDE)
    val copy = ml.Graph { with(ml) { shrink(left, small, Device.image.height, Device.image.width, SIDE, SIDE) } }
}

internal fun Pictures.timeOf(s: IntArray): Double? =
    clock.time(
        s[1] + s[3] * 1e-9,
        System.nanoTime() * 1e-9,
        bootTime(),
        System.currentTimeMillis() * 1e-3,
    )

// Keep the camera's packed RGB order all the way to the precise network.
internal fun cut(b: ByteArray, x: Int, y: Int, w: Int, h: Int): Patch {
    val row = 3 * w
    val rgb = ByteArray(row * h)
    for (i in 0 until h) {
        val start = 3 * ((y + i) * Device.image.width + x)
        b.copyInto(rgb, i * row, start, start + row)
    }
    return Patch(x, y, w, h, rgb)
}
