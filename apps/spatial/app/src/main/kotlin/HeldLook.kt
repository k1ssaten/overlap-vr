package io.github.haor.overlap

import android.content.Context
import android.os.Process
import android.util.Log
import io.github.haor.overlap.core.Backdrops
import io.github.haor.overlap.core.FinderPace
import io.github.haor.overlap.core.HeldCamera
import io.github.haor.overlap.core.Judge
import io.github.haor.overlap.core.Live
import io.github.haor.overlap.core.Lookout
import io.github.haor.overlap.core.MapFrame
import io.github.haor.overlap.core.NoOutput
import io.github.haor.overlap.core.NoUnit
import io.github.haor.overlap.core.Places
import io.github.haor.overlap.core.Pose
import io.github.haor.overlap.core.PoseTrack
import io.github.haor.overlap.core.Progress
import io.github.haor.overlap.core.Recall
import io.github.haor.overlap.core.RecallTrigger
import io.github.haor.overlap.core.ReturnLog
import io.github.haor.overlap.core.Shots
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.Spot
import io.github.haor.overlap.core.View
import io.github.haor.overlap.core.norm
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** What a held look tells to the owner of the places. */
internal interface Held {
    /** False: the display is off, or the head poses belong to another world. Asked all the time. */
    fun awake(): Boolean

    /** False also when the place is back or somebody else needs the cameras. */
    fun wanted(): Boolean

    /** The first picture has come. */
    fun begins()

    /**
     * A look has an answer or contradicts the survey. Null: this look is over. Otherwise nothing
     * could be published yet, and the search goes on with this one.
     */
    fun settle(search: Recall): Recall?

    /** Some pictures brought no answer. */
    fun missed(pictures: Int, met: Boolean, body: Boolean)

    /** A look at the walls was in vain. */
    fun wallsMissed()
}

/**
 * A shared exposure gives the station search first refusal. Either worker can finish first. A
 * failed, cancelled or successful station search never publishes the fallback.
 */
internal class SharedExposure {
    private var miss: String? = null
    private var pending: ((String) -> Unit)? = null

    fun fallback(publish: (String) -> Unit) {
        val line =
            synchronized(this) {
                miss
                    ?: run {
                        pending = publish
                        return
                    }
            }
        publish(line)
    }

    fun finished(sawStation: Boolean, line: String) {
        if (sawStation) return
        val publish =
            synchronized(this) {
                miss = line
                pending.also { pending = null }
            }
        publish?.invoke(line)
    }
}

/**
 * The look for a room that is missing. One camera session serves the walls and the stations until
 * the place is back, see [Lookout]. The networks load while the cameras must still wait.
 *
 * The cameras, the networks and the walls have a thread each. To compare the walls can take a
 * second, and a station can come into view meanwhile. So each of both searches has its own [Recall]
 * and the first answer counts, except for a map checked only by a detail.
 */
internal class HeldLook(
    private val kit: Kit,
    private val vision: Vision,
    private val track: PoseTrack,
    private val lookout: Lookout,
    private val trigger: RecallTrigger,
    start: Recall,
    private val wallSurvey: Survey?,
    private val report: ReturnLog,
    private val owner: Held,
) : AutoCloseable {
    constructor(
        @Suppress("UNUSED_PARAMETER") context: Context,
        kit: Kit,
        brain: Brain,
        track: PoseTrack,
        lookout: Lookout,
        trigger: RecallTrigger,
        start: Recall,
        wallSurvey: Survey?,
        report: ReturnLog,
        owner: Held,
    ) : this(kit, brain, track, lookout, trigger, start, wallSurvey, report, owner)

    private class Look(
        val id: Int,
        val two: Vision.Frame,
        val pose: Pose,
        val taken: Double,
        val shared: SharedExposure?,
    )

    private class Wall(
        val view: View,
        val probe: Places.Probe,
        val asked: Double,
        val shared: SharedExposure?,
    )

    private inner class Eyes(private val camera: Vision.Camera) : Shots {
        private var last: IntArray? = null
        private val pixels by lazy { ByteArray(vision.image.bytes) }
        lateinit var picture: Vision.Picture
            private set

        override fun next(): Double? {
            picture = camera.take() ?: return null
            val stamp = picture.stamp
            if (stamp.contentEquals(last)) return Double.NaN
            last = stamp
            return camera.timeOf(stamp) ?: Double.NaN
        }

        fun wall(pose: Pose, reader: Backdrops, probe: Places.Probe) =
            picture.view(pose, reader, probe, pixels)

        override fun close() = camera.close()
    }

    @Volatile private var alive = true
    @Volatile private var loaded = false
    /** The cameras or the networks do not work. Another held look would end in the same way. */
    @Volatile
    var problem: String? = null
        private set

    val going
        get() = alive && owner.wanted()

    // Only the camera thread uses these.
    private val pace = FinderPace()
    private var forWalls = false
    private var forFinder = false
    private var pictures = 0

    /** Only the network thread changes the first one, and only the wall thread the second one. */
    @Volatile private var search = start.resume()
    @Volatile
    private var walls: Recall? = if (wallSurvey != null && start.canPlace) start.resume() else null
    /** A copy that nobody changes any more. */
    @Volatile private var compared: Recall? = null
    @Volatile private var idle = true
    @Volatile private var wallsMissed = false

    private val sight = Sightings(start.rig)
    private val reader = Backdrops(start.rig)
    private val wallReader = Backdrops(start.rig)
    @Volatile private var latest = emptyList<Spot>()

    private val free =
        ArrayBlockingQueue<Vision.Frame>(Recall.PICTURES).apply {
            repeat(Recall.PICTURES) { add(vision.frame()) }
        }
    private val looks = ArrayBlockingQueue<Look>(Recall.PICTURES)
    private val views = ArrayBlockingQueue<Wall>(1)
    private val cost = Cost.begin("held")
    private var heat: Int? = null
    private var heatAt = Double.NEGATIVE_INFINITY

    private val cameras = Thread({ guarded("cameras", ::see) }, "cameras").apply { start() }
    private val networks = Thread({ guarded("networks", ::think) }, "networks").apply { start() }
    private val comparison =
        walls?.let { Thread({ guarded("walls", ::compare) }, "walls").apply { start() } }

    private fun goesOn() = alive && owner.awake()

    /** Each part is needed. One that ends takes the others along. */
    private fun guarded(name: String, work: () -> Unit) {
        try {
            work()
        } catch (_: InterruptedException) {} catch (e: Throwable) {
            if (e !is Exception && e !is LinkageError) throw e
            Log.e(TAG, name, e)
            Hub.note("held look, $name ended: $e")
            problem = e.message ?: e.javaClass.simpleName
        } finally {
            alive = false
        }
    }

    fun progress() =
        Progress(
            Live.Phase.LOOKING,
            sight.preview(latest, bootTime()),
            emptyList(),
            false,
            rejected = sight.rejected,
        )

    /** What the next look can go on with. Only geometry, never pictures. */
    fun rest(): Recall = search.resume().also { r -> compared?.let(r::beside) }

    fun correction(previous: Recall) = previous.correction(search, walls)

    override fun close() {
        alive = false
        networks.interrupt()
        cameras.join()
        networks.join()
        comparison?.join()
        cost.close()
    }

    private fun hot(): Boolean {
        val now = bootTime()
        if (now - heatAt > 5) {
            heatAt = now
            heat = Cost.heat()
        }
        return (heat ?: 0) >= HOT
    }

    private fun see() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_LESS_FAVORABLE * 2)
        HeldCamera(
                lookout,
                ::bootTime,
                Thread::sleep,
                ::goesOn,
                Hub::camerasMayOpen,
                ::open,
                ::due,
                ::use,
            ) {
                Log.w(TAG, "cameras failed", it)
                Hub.note("cameras failed after picture $pictures: $it")
            }
            .run()
    }

    private fun open(): Eyes {
        report.allowed(bootTime())
        val camera = vision.openCamera(forFinder = true, active = ::goesOn)
        try {
            return Eyes(camera)
        } catch (e: Throwable) {
            camera.close()
            throw e
        }
    }

    private fun due(): Boolean {
        val pose = track.now() ?: return false
        trigger.began(pose.t)
        if (wallsMissed) {
            wallsMissed = false
            trigger.missed()
        }
        val w = walls
        forWalls = idle && w != null && trigger.due(pose, false, w) { true }
        forFinder = free.isNotEmpty() && pace.due(pose, loaded, hot())
        return forWalls || forFinder
    }

    private fun use(eyes: Eyes, time: Double) {
        cost.taken++
        if (pictures++ == 0) owner.begins()
        // The exposure can be from just before the session.
        val taken = bootTime()
        report.pictured(taken)
        val pose = track.poseAt(time, ::alive) ?: return
        // The head can have turned since the picture was due.
        if (norm(pose.w) > FinderPace.CALM) return
        val shared = if (forWalls && forFinder) SharedExposure() else null
        if (forWalls) wall(eyes, pose, shared)
        if (forFinder) finder(eyes, pose, taken, shared)
    }

    private fun wall(eyes: Eyes, pose: Pose, shared: SharedExposure?) {
        val w = walls ?: return
        val asked = bootTime()
        if (trigger.attempted(pose)) {
            val probe = Places.Probe()
            val view = Wall(eyes.wall(pose, wallReader, probe), probe, asked, shared)
            // A picture that cannot be read ends this session of the cameras, not the comparison.
            idle = false
            trigger.saw(pose)
            views.add(view)
        } else trigger.missed()
        // The finder runs anyway. This keeps the clocks for the short looks after this one.
        trigger.tryStation(pose, w)
    }

    private fun finder(eyes: Eyes, pose: Pose, taken: Double, shared: SharedExposure?) {
        val two = free.poll() ?: return
        try {
            cost.copy.time { eyes.picture.copyTo(two) }
            looks.add(Look(pictures, two, pose, taken, shared))
        } catch (e: Throwable) {
            free.add(two)
            throw e
        }
        pace.taken(pose, loaded)
    }

    private fun compare() {
        val reference = wallSurvey?.stationary
        var pending: Pair<SharedExposure, Recall>? = null
        var offered: MapFrame? = null
        while (alive) {
            val next = views.poll(50, TimeUnit.MILLISECONDS)
            val w = walls ?: return
            if (next != null) {
                next.probe.reason = "read"
                w.room(wallReader.read(next.view), Hub.floor, next.probe)
                pending = next.shared?.let { shot -> w.takeDetail()?.let { shot to it } }
                offered = null
            }
            // The map can arrive after either worker. A pending detail owns a snapshot,
            // so neither worker needs to wait or stop searching subsequent pictures.
            pending?.let { (shot, detail) ->
                val frame = mapFrame
                if (frame != null && frame !== offered && reference != null) {
                    offered = frame
                    val candidate = detail.resume()
                    shot.fallback { line ->
                        if (alive && candidate.confirmMap(reference, frame, bootTime()) != null)
                            settled(candidate, line)
                    }
                }
            }
            if (w.waitingForMap)
                w.confirmMap(reference, mapFrame, bootTime(), next?.probe ?: Places.Probe())
            if (next != null) {
                report.compared()
                Hub.note(next.probe.line(bootTime() - next.asked))
            }
            if (!alive) return
            if (w.result != null) walls = settled(w)?.takeIf { it.canPlace } ?: return
            else if (next != null) {
                compared = w.resume()
                owner.wallsMissed()
                wallsMissed = true
            }
            if (next != null) idle = true
        }
    }

    @Synchronized
    private fun settled(from: Recall, line: String? = null): Recall? {
        if (!alive) return null
        if (line != null) Hub.note(line)
        val next =
            try {
                owner.settle(from)
            } catch (e: Exception) {
                if (e is InterruptedException) throw e
                // The networks have done their work. Do not count this against their unit.
                Log.e(TAG, "place not published", e)
                problem = "$e"
                null
            }
        if (next == null) alive = false
        return next
    }

    private fun think() {
        val round = Round()
        var go = 1
        while (goesOn()) {
            if (!Hub.networksMayLoad()) {
                Thread.sleep(50)
                continue
            }
            try {
                vision.withFinder(true) { serve(it, round) }
                return
            } catch (e: InterruptedException) {
                // A short gap can end the session of the networks and leave the cameras open.
                if (!goesOn()) throw e
            } catch (e: Exception) {
                if (!goesOn()) return
                if (e is NoUnit || go == 4) throw e
                Hub.note("the networks are loaded again ($go)")
            }
            Thread.sleep(500L * go++)
        }
    }

    private fun serve(t: Vision.Tools, round: Round) {
        loaded = true
        report.loaded(bootTime(), t.processor.name.substringAfterLast('_'))
        val judge = kit.judge(search, cost.timed(t.net))
        var failures = 0
        try {
            while (alive) {
                val look = looks.poll(20, TimeUnit.MILLISECONDS) ?: continue
                try {
                    val found = cost.finder.time { t.find(look.two) }
                    if (!inspect(look, found, judge, round)) return
                    failures = 0
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: NoOutput) {
                    cost.findErrors++
                    throw e
                } catch (e: Exception) {
                    cost.findErrors++
                    if (cost.findErrors == 1)
                        Hub.note("recall picture failed on ${t.processor.name} ${pictureFailure(e)}")
                    if (t.resting || ++failures > 5) throw e
                } finally {
                    free.add(look.two)
                }
            }
        } finally {
            loaded = false
            vision.used()
        }
    }

    /** False: this look is over. */
    private fun inspect(look: Look, found: List<Detection>, judge: Judge, round: Round): Boolean {
        val two = look.two
        val spots =
            sight.spots(look.id, look.pose, found.map(two::inPicture)) { eye, x, y, w, h ->
                cost.crop.time { two.cut(eye, x, y, w, h) }
            }
        val now = search
        val answer =
            cost.solver.time {
                now.take(spots, judge, Hub.floor, Hub.mapStill) {
                    reader.read(it, two.left, two.right)
                }
            }
        if (spots.isNotEmpty()) latest = spots
        cost.used++
        val met = spots.any { it.score >= Recall.SURE }
        pace.judged(met)
        report.searched(look.taken, met)
        if (answer != null || now.conflict) {
            // The deciding picture ends the round before the usual report of a miss.
            round.finished(now)
            compared?.let(now::beside)
            search = settled(now) ?: return false
            return true
        }
        look.shared?.finished(met, round.line(now))
        if (!alive) return false
        round.add(now, met)
        return true
    }

    /** The user hears after a few pictures what the cameras see, as after a short look. */
    private inner class Round {
        private var since = bootTime()
        private var pictures = 0
        private var after = 0
        private var met = false

        fun finished(now: Recall) = Hub.note(line(now))

        fun line(now: Recall, count: Int = pictures + 1): String {
            val delta = now.bodyDelta?.let { d -> "%.1f".format(d) } ?: "-"
            return "recall view: station=${now.sawBody} support=${now.support} " +
                "rival=${now.second} body=${delta}deg turned=${now.oblique} pictures=$count"
        }

        fun add(now: Recall, station: Boolean) {
            pictures++
            if (station) met = true
            if (met) after++
            if (after < 8 && bootTime() - since < RecallTrigger.OFTEN) return
            if (met) Hub.note(line(now, pictures))
            owner.missed(pictures, met, now.sawBody)
            now.nextLook()
            since = bootTime()
            pictures = 0
            after = 0
            met = false
        }
    }

    private companion object {
        /** `PowerManager.THERMAL_STATUS_SEVERE`. Half of all logged minutes in a stream have it. */
        const val HOT = 3
    }
}
