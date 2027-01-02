package io.github.haor.overlap.core

import kotlin.math.hypot

/**
 * The capture thread owns a bounded set of grey copies. A worker can read an immutable prefix while
 * the guide still collects views for the other station.
 */
class LensSurvey
private constructor(
    @Volatile var sight: Sightings,
    private val say: (String) -> Unit,
    private val reference: Rig,
    private val previous: SelfCal.Estimate?,
    internal val visitId: Long = java.util.concurrent.ThreadLocalRandom.current().nextLong(),
    private val online: Boolean = false,
    private val matches: SelfCal.Matches? = if (previous == null) SelfCal.Matches() else null,
) {
    constructor(
        sight: Sightings,
        say: (String) -> Unit = {},
    ) : this(sight, say, sight.rig, sight.calibration?.takeIf { it.verified })

    private class Slot(val at: DoubleArray?) {
        @Volatile var spare = false
        var replacement: Pair<DoubleArray, Backdrop>? = null
    }

    private class Picture(val at: DoubleArray?, val pose: Pose, var grey: ByteArray) {
        var scene: Scene? = null
        val slot = Slot(at)
    }

    private val reader = Backdrops(reference)
    private val design = reference.reference()
    private val image = reference.image
    private val eyePixels = image.width * image.height / 4

    /** Capture owns the deque. The serial worker owns the reader and the extracted scenes. */
    fun extraction(): () -> Unit {
        val picture = pictures.last()
        return {
            picture.scene = reader.read(view(picture))
            val scene = checkNotNull(picture.scene)
            val kept = surround(surroundings, reader, picture.at, scene)
            // All snapshots share the extracted points. Only queued work still needs pixels.
            picture.grey = ByteArray(0)
            picture.slot.spare = !kept
            matches?.add(scene, project(scene, design))
        }
    }

    private val pictures = ArrayDeque<Picture>()
    private val points = ArrayList<Pair<Slot, Scene>>()
    @Volatile private var replacing = false
    private val baseline = norm(reference.offset)
    private var lastTurn = Double.NEGATIVE_INFINITY
    private var read = false

    /**
     * What the pictures so far show around the stations, through the cameras that this visit began
     * with. It is ready with the last picture: the room can be stored with its answer, before any
     * fit. [remember] makes it again through better cameras.
     */
    val surroundings = BackdropMemory()

    var incompatible = false
        private set

    /**
     * A first sweep alone cannot separate an installation error from range. Only pose changes are
     * available before the worker extracts feature tracks. Keep an independent deadline for
     * unrecognised, unrectified pictures.
     */
    fun ready(elapsed: Double): Boolean {
        if (count == LIMIT || elapsed >= 9) return true
        if (count < LIMIT / 2) return false
        return pictures.any { a ->
            pictures.any { b ->
                norm(sub(a.pose.p, b.pose.p)) >= Guide.SIDE && norm(sub(a.pose.r, b.pose.r)) >= .45
            }
        }
    }

    /**
     * The worker shares extracted features, but consumes only its own queue. A fit takes a few
     * pictures while the guide goes on, and the [whole] sweep at its end.
     */
    fun snapshot(whole: Boolean = false) =
        LensSurvey(sight, say, reference, previous, visitId, online = !whole, matches = matches).also {
            it.pictures.addAll(pictures)
        }

    /** Reuse descriptors only after the worker publishes its completed prefix. */
    fun reuse(prefix: LensSurvey) {
        check(!read && prefix.read && prefix.points.size <= count)
        for (point in prefix.points) {
            check(pictures.removeFirst().pose === point.second.pose)
            points += point
        }
    }

    val count
        get() = pictures.size

    /** Take a few views on the way between stations, including the natural nod. */
    fun select(pose: Pose, spots: List<Spot>, learn: Boolean, copy: (DoubleArray?) -> Unit) {
        if (read || pictures.size >= LIMIT) return
        val speed = norm(pose.w)
        val at =
            if (spots.isEmpty() || speed > .35) null
            else {
                val clear = sight.spotted.mapNotNull { it.body?.p }
                spots
                    .firstOrNull { it.score > .6 }
                    ?.let { s ->
                        s.nearest(clear)?.let { clear[it] }
                            ?: if (learn) add(s.o, s.r, s.z) else null
                    }
            }
        if (at == null) {
            val wall = spots.isEmpty() && speed <= .5 && sight.backdrops.wants(pose)
            if (!wall && (!learn || speed > 2)) return
            if (pose.t - lastTurn < .2) return
            lastTurn = pose.t
        } else if (!sight.backdrops.wants(at, pose.p)) return
        if (wants(at, pose)) copy(at)
    }

    /** Allow two short sweeps and leave a quarter of the slots for other directions. */
    internal fun wants(at: DoubleArray?, pose: Pose): Boolean {
        if (read || pictures.size >= LIMIT) return false
        var n = 0
        for (v in pictures) {
            if (at == null) {
                if (v.at != null) continue
            } else if (v.at == null || norm(sub(at, v.at)) >= .4) continue
            n++
            // A third of a baseline at one metre, or the same angular change.
            if (norm(sub(pose.p, v.pose.p)) < baseline / 3 && norm(sub(pose.r, v.pose.r)) < .03)
                return false
        }
        return n < (if (at == null) LIMIT / 4 else 3 * LIMIT / 8)
    }

    private fun copy(at: DoubleArray?, pose: Pose, left: ByteArray, right: ByteArray): Picture {
        val bytes = ByteArray(2 * eyePixels)
        Backdrops.small(left, bytes, 0, image.height, image.width)
        Backdrops.small(right, bytes, eyePixels, image.height, image.width)
        return Picture(at, pose, bytes)
    }

    /** Copy before returning the two RGB buffers to the camera thread. */
    fun capture(at: DoubleArray?, pose: Pose, left: ByteArray, right: ByteArray) {
        if (wants(at, pose)) pictures += copy(at, pose, left, right)
    }

    /**
     * A close pair can help calibrate the cameras but count as only one room view. Once the
     * worker releases its pixels, use the vacant reference slot for a measured outline. Keep
     * the original feature tracks in every lens fit, including snapshots already in flight.
     */
    fun fill(
        pose: Pose,
        spots: List<Spot>,
        left: ByteArray,
        right: ByteArray,
    ): (() -> Unit)? {
        if (read || replacing || spots.isEmpty() || norm(pose.w) > .35) return null
        val slot = pictures.firstOrNull { it.slot.spare }?.slot ?: return null
        val clear = sight.spotted.mapNotNull { it.body?.p }
        // The precise outline identifies the station even with a weak finder score or no list.
        val at =
            spots.sortedByDescending { it.quality }
                .mapNotNull { s -> s.nearest(clear)?.let { clear[it] } }
                .filter { sight.backdrops.wants(it, pose.p) && surroundings.wants(it, pose.p) }
                .minByOrNull { surroundings.count(it) } ?: return null
        if (surroundings.count(at) >= LIMIT / PendingSweep.MAX_STATIONS) return null
        val picture = copy(at, pose, left, right)
        slot.spare = false
        replacing = true
        return {
            try {
                val back = reader.remember(reader.read(view(picture)))
                if (back != null) {
                    slot.replacement = at to back
                    surroundings.add(at, back)
                }
            } finally {
                replacing = false
            }
        }
    }

    /** Same sampling for a recording. No reference to a Cutter outlives this call. */
    fun capture(at: DoubleArray?, pose: Pose, cut: Cutter) {
        if (!wants(at, pose)) return
        val bytes = ByteArray(2 * eyePixels)
        for (e in 0..1) for (y in 0 until image.height step 56) {
            val rows = minOf(56, image.height - y)
            val strip = cut.cut(e, 0, y, image.width, rows)
            Backdrops.small(
                strip.rgb,
                bytes,
                e * eyePixels + y * image.width / 4,
                rows,
                image.width,
            )
        }
        pictures += Picture(at, pose, bytes)
    }

    private fun view(frame: Picture) =
        View(
            frame.pose,
            List(2) { e ->
                Plane(
                    image.width / 2,
                    image.height / 2,
                    FloatArray(eyePixels) {
                        (frame.grey[e * eyePixels + it].toInt() and 255).toFloat()
                    },
                )
            },
        )

    // Change the projection of the same measured features. No new pixels or descriptors.
    private fun project(scene: Scene, camera: Rig): Scene {
        val p = scene.pose
        val eyes =
            scene.eyes.mapIndexed { e, eye ->
                val origins = Array(eye.places.size) { p.p }
                val rays =
                    Array(eye.places.size) { i ->
                        val x = eye.places[i]
                        val c = camera.camera(p, e, null, 0, camera.late(x[0], x[1], e))
                        origins[i] = c.o
                        mv(c.r, camera.ray(x[0], x[1], e))
                    }
                Scene.Points(origins, rays, eye.places, eye.marks)
            }
        return Scene(p, eyes)
    }

    /** Consume the copies once. An uncertain fit never delays or invalidates a finished visit. */
    fun read(learn: Boolean, active: () -> Boolean): SelfCal.Estimate? {
        check(!read)
        read = true
        val start = System.nanoTime()
        try {
            while (pictures.isNotEmpty() && active()) {
                val picture = pictures.removeFirst()
                val prepared = picture.scene
                points += picture.slot to (prepared ?: reader.read(view(picture)))
            }
        } finally {
            pictures.clear()
        }
        val mark = System.nanoTime()
        say("surroundings: ${points.size} views in ${(mark-start)/1_000_000} ms")
        if (!learn || !active()) return null
        // Keep the online latency of a 16-pose fit. Near-duplicate viewpoints can also
        // displace useful cross-pose matches. The final fit has the full sweep.
        val selected =
            if (online) SelfCal.choose(points.map { it.second.pose }, ONLINE)
            else points.indices.toList()
        val scenes =
            selected.map {
                val scene = points[it].second
                matches?.get(scene) ?: project(scene, design)
            }
        // With rectified eyes most background points cannot all lie within arm's reach.
        // Unrectified, outward-facing sensors add a large disparity even at infinity.
        var wide = 0
        val near = design.n[0] * baseline / ARM
        val tracks =
            SelfCal.tracks(scenes, matches, active) { shifts ->
                if (shifts.size >= 30 && shifts.count { it > near } > shifts.size * 3 / 4) wide++
            }
        val fit =
            SelfCal.fit(
                scenes.map { it.pose },
                tracks,
                design,
                reference,
                previous = previous,
                visitId = visitId,
                active = active,
            )
        incompatible = wide >= 2 && wide * 2 >= scenes.size && fit?.verified != true
        if (incompatible) {
            say("cameras: inconsistent rectification in $wide of ${scenes.size} stereo views")
            return null
        }
        val outcome =
            if (fit == null) "insufficient tracks"
            else
                "%s %d+%d tracks, %.2f to %.2f px, spread %.1f mm, yaw SD %.3f deg, horizontal SD %.1f mm at 2.2 m"
                    .format(
                        fit.decision,
                        fit.used,
                        fit.held,
                        fit.before,
                        fit.after,
                        fit.spread * 1000,
                        Math.toDegrees(fit.sd[19]),
                        1000 * fit.horizontalSD,
                    )
        val reason =
            when {
                fit?.decision != SelfCal.Decision.WAIT -> ""
                previous == null || fit.contradicted -> ", camera not verified"
                else -> ", no verdict on saved camera"
            }
        say("cameras: $outcome$reason, ${(System.nanoTime()-mark)/1_000_000} ms")
        return fit
    }

    /**
     * The final fit starts from the entry prior, never from its own prefix. A result delivered
     * after the online deadline is still eligible. Consume the scenes even on an exact match so the
     * views can locate the room later.
     */
    fun finish(
        prefix: SelfCal.Estimate?,
        learn: Boolean,
        active: () -> Boolean,
    ): SelfCal.Estimate? {
        val applied = sight.calibration?.takeIf { it.visitId == visitId && it.verified }
        val early =
            prefix?.takeIf { it.verified && (applied == null || it.spread < applied.spread) }
                ?: applied
        val full = read(learn && early?.frames != count, active)
        // The cameras belong to the headset. A sleep at this moment cannot make them worse.
        if (incompatible) return null
        return full?.takeIf { it.verified } ?: early
    }

    /** Reconstruct the room through the cameras of the chosen answer. */
    fun remember(target: Sightings, camera: Rig = target.rig, active: () -> Boolean) {
        val reader = Backdrops(camera)
        for ((slot, p) in points) {
            if (!active()) break
            // A Backdrop stores the two pixel positions. The final lens supplies the rays.
            val extra = slot.replacement
            if (extra != null) {
                target.backdrops.add(extra.first, extra.second)
                continue
            }
            val scene = if (camera === reference) p else project(p, camera)
            surround(target.backdrops, reader, slot.at, scene)
        }
        target.filterBackdrops(target.backdrops)
    }

    private fun surround(to: BackdropMemory, reader: Backdrops, at: DoubleArray?, scene: Scene): Boolean {
        // A fast turn can help estimate timing but is a poor reference for a later look.
        if (at == null) {
            if (norm(scene.pose.w) > .5 || !to.wants(scene.pose)) return false
        } else if (!to.wants(at, scene.pose.p)) return false
        val back = reader.remember(scene) ?: return false
        if (at == null) to.add(back) else to.add(at, back)
        return true
    }

    companion object {
        internal const val ONLINE = 16
        internal const val LIMIT = 3 * ONLINE
    }
}

/** The same progress for the live guide, a late PC list and the recording checks. */
fun surveyProgress(
    live: Live,
    steady: Boolean = live.steady,
    surveyed: Boolean = true,
    late: Boolean = false,
): Progress = surveyProgress(live, steady, surveyed, late, live.known())

internal fun surveyProgress(
    live: Live,
    steady: Boolean,
    surveyed: Boolean,
    late: Boolean,
    known: Known?,
): Progress {
    val layout = live.layout
    val r = live.result
    val seen = live.seen
    val stations =
        if (r == null) emptyList()
        else
            List(layout.size) { k ->
                Measured(
                    Move(mm(worldTurn(r.q), layout.stations[k].r), stationPlace(r.q, layout, k)),
                    seen[k],
                    live.side(k),
                    // It may lean a little against the listed direction.
                    Move(stationTurn(r.q, layout, k), stationPlace(r.q, layout, k)),
                    r.used.lastOrNull { it.first == k }?.second?.pose?.t,
                )
            }
    val others =
        live.others.map { q ->
            List(layout.size) { k ->
                Move(mm(worldTurn(q), layout.stations[k].r), stationPlace(q, layout, k))
            }
        }
    return Progress(
        live.phase,
        live.spotted,
        stations,
        steady,
        others,
        live.margin,
        live.shape,
        live.eyeShift,
        known,
        unverified = live.sight.unverified,
        surveyed = surveyed,
        lateFit = if (late && r != null) LateFit(r.cost / r.n, hypot(r.q[1], r.q[2])) else null,
        evidence = live.evidence,
        solvedThrough = live.solvedThrough,
        confirmations = live.stable,
    )
}

/** Place the closed first sweep again. Only an answer the guide accepted can serve as a prior. */
fun Live.firstPlacement(first: Progress?): Progress? {
    if (!settle() || !confirmHousing()) return null
    val p = surveyProgress(this, steady = true)
    if (first != null) {
        val known = first.known ?: return null
        return p.takeIf { it.corrects(known) }
    }
    // The guide must still qualify the new looks. Do not rescue a disputed station order.
    if (!p.trackable || p.known == null) return null
    if (sight.conflictingStation(layout) != null || sight.misplaced(p) != null) return null
    return p
}

// Radii are estimates from different subsets of the same sweep. Allow small sampling
// changes, but never cross either of the PC's two independent warning thresholds.
private fun withinEstimate(old: Double, revised: Double) = revised <= old * 1.05

fun DriftTracker.Estimate.canReplace(old: DriftTracker.Estimate) =
    (old.uncertain || !uncertain) && withinEstimate(old.sd, sd)

/** A camera correction cannot relabel stations or use a weaker placement than a new survey. */
fun Progress.corrects(known: Known): Boolean {
    val revised = this.known ?: return false
    if (known.handSD < LOST_SD && revised.handSD >= LOST_SD) return false
    if (!withinEstimate(known.handSD, revised.handSD)) return false
    known.accuracy?.let { old ->
        val now = revised.accuracy ?: return false
        if (
            !withinEstimate(old.handError, now.handError) ||
                !withinEstimate(old.stationError, now.stationError)
        )
            return false
    }
    if (!steady || !trackable || revised.seen.size < 2 || revised.bodies.size != known.bodies.size)
        return false
    return known.seen.all { k ->
        k in revised.seen && norm(sub(known.bodies[k].p, revised.bodies[k].p)) < .35
    }
}
