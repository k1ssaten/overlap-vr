package io.github.haor.overlap

import android.content.Context
import io.github.haor.overlap.core.Backing
import io.github.haor.overlap.core.Glance
import io.github.haor.overlap.core.Glimpse
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Net
import io.github.haor.overlap.core.NoOutput
import io.github.haor.overlap.core.Pose
import io.github.haor.overlap.core.PoseTrack
import io.github.haor.overlap.core.View
import java.util.Locale

/** A short look and what it took, s. */
class Peeked(
    val seen: List<Glimpse>,
    val text: String,
    val background: Pair<Int, Backing>?,
    private val miss: String?,
    val dark: Boolean,
) {
    fun report(status: String): String {
        val b = background?.second ?: return checkNotNull(miss)
        return "%s n=%d turn=%.2fdeg sd=%.2fdeg"
            .format(Locale.ROOT, status, b.support, degrees(b.yaw), degrees(b.turnSD))
    }
}

/** The newest head pose with speeds that are known. */
fun PoseTrack.now(): Pose? = at(last - .013)

/** A supplemental look has no reference images and cannot enter DriftTracker's observation history. */
internal fun Hub.inspect(look: StationLooks.Look, current: () -> Boolean) {
    fun active() = current() && synchronized(outgoing) { look.valid() } && mayUseCamera()
    if (!active() || !camerasMayOpen()) return
    val heat = Cost.heat()
    if (!synchronized(outgoing) { look.begin(bootTime(), heat, track.now()) }) return
    val result =
        peek(
            brain, look.tracker.glance, mapOf(look.index to look.body), Math.PI / 180,
            track, ::active, newView = look::newView,
        )
    if (!active()) return
    synchronized(outgoing) {
        if (!current() || !look.valid()) return
        look.finish(result.seen)
    }
}

fun peek(
    @Suppress("UNUSED_PARAMETER") context: Context,
    glance: Glance,
    bodies: Map<Int, Move>,
    reach: Double,
    track: PoseTrack,
    go: () -> Boolean,
    room: Glance.Room? = null,
    newView: (Pose) -> Boolean = { true },
): Peeked = peek(Hub.brain, glance, bodies, reach, track, go, room, newView)

/**
 * Some pictures of known stations while the user plays: one session with the precise network and
 * the cameras, nothing else. The cameras open last, when a station is in view, and close with the
 * session. [go] tells if the work may go on.
 */
internal fun peek(
    vision: Vision,
    glance: Glance,
    bodies: Map<Int, Move>,
    reach: Double,
    track: PoseTrack,
    go: () -> Boolean,
    room: Glance.Room? = null,
    newView: (Pose) -> Boolean = { true },
): Peeked {
    val seen = ArrayList<Glimpse>()
    val views = ArrayList<Pair<Int, View>>()
    // Where the last picture has shown them: no search is needed twice.
    val places = HashMap(bodies)
    val begun = awakeTime()
    var ready = Double.NaN
    var opened = Double.NaN
    var first = Double.NaN
    var pictures = 0
    var timedOut = false
    fun timeLeft(): Boolean {
        val start = if (opened.isNaN()) ready else opened
        if (start.isNaN() || awakeTime() - start < PATIENCE) return true
        timedOut = true
        return false
    }
    var black = 0
    var on = ""
    Cost.begin("keep").use { cost ->
        val inspection = vision.inspection()
        val epoch = Hub.epoch
        fun active() = go() && Hub.epoch == epoch
        var tries = 0
        fun look(camera: Vision.Camera, plain: Net, processor: String) {
            on = processor
            val net = cost.timed(plain)
            val left = ByteArray(vision.image.bytes)
            val right = ByteArray(vision.image.bytes)
            ready = awakeTime()
            var last = IntArray(4)
            var next = 0.0
            while (go() && pictures < ENOUGH && tries < MOST && timeLeft()) {
                val now = awakeTime()
                val pose = track.now()
                if (
                    now < next ||
                        pose == null ||
                        !calm(pose) ||
                        !newView(pose) ||
                        places.values.none { glance.shows(pose, it) }
                ) {
                    Thread.sleep(20)
                    continue
                }
                if (opened.isNaN() && !Hub.camerasMayOpen()) break
                val picture = cost.camera.time(camera::take)
                if (picture == null) {
                    Thread.sleep(10)
                    continue
                }
                if (opened.isNaN()) opened = now
                tries++
                cost.taken++
                val stamp = picture.stamp
                if (stamp.contentEquals(last)) {
                    cost.repeat++
                    Thread.sleep(10)
                    continue
                }
                last = stamp
                if (first.isNaN()) first = awakeTime()
                val time = camera.timeOf(stamp)
                if (time == null) {
                    cost.noPose++
                    continue
                }
                cost.copy.time {
                    picture.read(0, left)
                    picture.read(1, right)
                }
                // The head pose arrives a few ms after the picture.
                val end = bootTime() + .12
                while (go() && track.last < time + .013 && bootTime() < end) Thread.sleep(4)
                val at = track.at(time)
                if (at == null) {
                    cost.noPose++
                    continue
                }
                fun crop(eye: Int, x: Int, y: Int, w: Int, h: Int) =
                    cost.crop.time { picture.image.cut(if (eye == 0) left else right, x, y, w, h) }
                val new =
                    places.toList().mapNotNull { (k, body) ->
                        glance.look(net, at, k, body, reach, ::crop, ::timeLeft)
                    }
                if (timedOut) break
                if (new.isEmpty()) {
                    // Glance returns no outline at a visible place only for a black crop.
                    if (places.values.any { glance.shows(at, it) }) black++
                    continue
                }
                // The first mount may disappear before a second outline confirms it.
                // Share one grey copy across all the mounts in this picture.
                if (room != null && calm(at)) {
                    val targets = new.filter { it.clear && room.has(it.k) }
                    if (targets.isNotEmpty()) {
                        val view = room.view(at, left, right)
                        for (g in targets) views += g.k to view
                    }
                }
                for (g in new) if (g.clear) places[g.k] = Move(places.getValue(g.k).r, g.at)
                seen += new
                pictures++
                cost.used++
                next = now + PACE
            }
        }

        // Here the cameras share the model session. Each replacement must pass the full
        // opening checks and pause. Keep only completed observations from the old session.
        while (true) try {
            inspection.run(::active, ::look)
            break
        } catch (e: NoOutput) {
            if (!active()) throw InterruptedException("session ended")
            if (tries >= MOST || !timeLeft() || !inspection.available()) break
        }
        if (inspection.recovering && seen.isEmpty()) throw NoOutput()
    }
    val end = awakeTime()
    val text =
        "network after %.1f s on %s, first picture after %.1f s, cameras for %.1f s, %d pictures; %s"
            .format(
                ready - begun,
                on,
                first - opened,
                if (opened.isNaN()) 0.0 else end - opened,
                pictures,
                seen.joinToString { "%d: %.2f px %d runs".format(it.k + 1, it.blur, it.runs) },
            ) + if (timedOut) " (timeout)" else ""
    val match = views.isNotEmpty() && go()
    val background = if (match) room?.match(views, seen) else null
    val miss =
        when {
            room == null -> "noRef"
            views.isNotEmpty() && !match -> "cancelled"
            timedOut && room.miss == "outline" -> "timeout"
            match -> room.miss
            seen.none { it.clear } -> if (timedOut) "timeout" else "outline"
            seen.none { it.clear && room.has(it.k) } -> "noRef"
            else -> "motion"
        }
    // The first exposure alone can be black even in a bright room.
    return Peeked(seen, text, background, miss, pictures == 0 && black > 1)
}

private const val ENOUGH = 3
/** Runs of the cameras, also those without a new picture. */
private const val MOST = 60
/** Time between two pictures, and the longest time with open cameras or without a station, s. */
private const val PACE = .2
private const val PATIENCE = 4.0
