package io.github.haor.overlap.core

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val DEG = PI / 180
/** Mean distance of the eight corner points from the origin of a station, m. */
private const val HALF = .0508

/** One detection as a direction in the room, with the pictures around it. */
class Spot(
    val score: Double,
    val o: DoubleArray,
    val r: DoubleArray,
    val z: Double,
    val sight: Sight,
    /** Directions of all points of the finder, left eye. */
    val rays: List<DoubleArray>,
    /** Original finder pixels for a camera-free refit, without the old projection or cache. */
    internal val detection: Find? = null,
    internal val projection: Rig? = null,
) {
    internal val calm = norm(sight.pose.w) < .5

    // Use the finder score for identification. When choosing between nearby views,
    // prefer less motion blur and a larger outline.
    internal val quality =
        score -
            .30 * (norm(sight.pose.w) - .25).coerceIn(.0, 1.5) -
            .10 * min(1.0, norm(sight.pose.v)) -
            .08 * (z - 2.5).coerceIn(.0, 2.0)

    internal fun matchError(at: DoubleArray, grouping: Boolean = false): Double {
        val v = sub(at, o)
        val turn = angle(v, r)
        val depth = abs(ln(norm(v) / z))
        // Grouping admits a noisy finder range. Depth still breaks ties between nearby rays.
        val fits = if (grouping) turn < 3.5 else turn < 3 && depth < .5
        if (!fits) return Double.POSITIVE_INFINITY
        return turn / .6 + depth / .25
    }

    /** Two stations can lie on the same ray. A detection can only refresh one of them. */
    fun nearest(places: List<DoubleArray>): Int? {
        var best: Int? = null
        var least = Double.POSITIVE_INFINITY
        for (i in places.indices) {
            val d = matchError(places[i])
            if (d < least) {
                best = i
                least = d
            }
        }
        return best
    }
}

/**
 * Something like a station. worth: points for being one. side: how far the eye has moved across the
 * line of sight while it was seen (m); that gives the distance. last: when it was seen (s). body:
 * its pose, as soon as the precise network has seen it clearly.
 */
class Spotted(
    val at: DoubleArray,
    val worth: Double,
    val side: Double,
    val last: Double,
    val body: Move? = null,
    val shape: Shape? = null,
    /** All slots for pictures of this place are in use. */
    val full: Boolean = false,
    /** A finder preview can be read several times before the next picture. */
    val picture: Int? = null,
    /** The guide still needs pictures taken without a quick turn. */
    val needsStill: Boolean = false,
    /** Head positions of the retained pictures and time seen, excluding gaps. */
    val heads: List<DoubleArray> = emptyList(),
    val watched: Double = .0,
    /** Confidence of the current finder picture, independent of the number of saved views. */
    val score: Double = (worth + .3).coerceAtMost(1.0),
    /**
     * The size of the thing has been checked against its distance, see [Place.confirmed]. A body
     * that comes from a list needs no check.
     */
    val confirmed: Boolean = body != null,
) {
    /** Without a list nothing else can tell later that this was no station. */
    val enoughAlone
        get() = body != null && confirmed && !needsStill && (full || worth >= Guide.ALONE)
}

/**
 * A place that is known without the list and without the other station. slack: how far the distance
 * can be off, as a logarithm.
 */
internal class Witness(
    val at: DoubleArray,
    val eye: DoubleArray,
    val slack: Double,
    val by: String,
    /** Range SD in metres, only for a centre triangulated without the list. */
    val rangeSD: Double? = null,
    val pictures: Int = 0,
) {
    fun confirms(p: DoubleArray): Boolean {
        val sd = rangeSD ?: return false
        return sd < Live.MAX_SD && norm(sub(at, p)) < Live.MAX_SD + 3 * sd
    }

    fun supports(p: DoubleArray): Boolean {
        val a = sub(at, eye)
        val b = sub(p, eye)
        return angle(a, b) < 3.5 && abs(ln(norm(a) / norm(b))) < slack
    }
}

/** The largest movement of the eye across the line of sight to a place. */
fun side(at: DoubleArray, eyes: List<DoubleArray>): Double {
    if (eyes.size < 2) return 0.0
    val middle = mul(eyes.reduce { a, b -> add(a, b) }, 1.0 / eyes.size)
    val line = unit(sub(at, middle))
    val across =
        eyes.map {
            val v = sub(it, middle)
            sub(v, mul(line, dot(v, line)))
        }
    var widest = 0.0
    for (i in across.indices) for (j in 0 until i) {
        var squared = 0.0
        for (axis in 0..2) {
            val d = across[i][axis] - across[j][axis]
            squared += d * d
        }
        widest = max(widest, squared)
    }
    return sqrt(widest)
}

/** Gives a piece of the current picture: eye, x, y, width, height. */
fun interface Cutter {
    fun cut(eye: Int, x: Int, y: Int, w: Int, h: Int): Patch
}

/**
 * What was seen so far: the places in the room at which something like a station stands, with some
 * pictures of each. It knows nothing of the PC's list, so it can be filled before there is a PC.
 * One thread fills it; [spotted] and [groups] may be read by others.
 */
class Sightings(
    rig: Rig,
    var judge: Judge? = null,
    saved: EyeShift? = null,
    calibration: SelfCal.Estimate? = null,
    /** The visit began with the lens of an earlier one. The first lens of a headset is less sure. */
    val seasoned: Boolean = calibration?.verified == true,
    private val say: (String) -> Unit = {},
) {
    var housingPrior: Housing? = null
    internal var verifiedNow = false
        private set

    private val original = rig
    @Volatile
    var calibration = calibration
        private set

    val rig
        get() = calibration?.rig ?: original

    private var saved = if (calibration == null) saved else null
    @Volatile
    var unverified = false
        private set

    /** A disputed camera or a deferred refinement still contributes to the uncertainty. */
    internal var alternative: SelfCal.Estimate? = null
        private set

    /** Only the calculation thread changes the lens. Rebuild every ray and discard old readings. */
    fun updateLens(
        estimate: SelfCal.Estimate?,
        live: Live? = null,
        judgeFor: (Rig) -> Judge,
    ): Boolean {
        if (estimate == null || estimate.decision == SelfCal.Decision.WAIT) {
            verifiedNow = false
            // Missing evidence cannot revoke a verified lens or clear a prior warning.
            if (calibration?.verified != true || estimate?.contradicted == true) {
                unverified = true
                alternative = estimate
            }
            return false
        }
        if (estimate.verified && calibration?.verified == true) {
            verifiedNow = true
            unverified = false
            alternative = null
            // A KEEP with the very same projection changes no ray or reading.
            if (estimate.rig === rig) {
                calibration = estimate
                return false
            }
            if (seasoned && live?.sight === this && live.canDefer(estimate)) {
                alternative = estimate
                return false
            }
        }
        // Closing the guide can interrupt a network read. Build the replacement separately.
        val next = Sightings(original, judgeFor(estimate.rig), calibration = estimate, say = say)
        next.collect(next.from(this), most = 0, lens = true)
        // Live.settle checks the listed shapes. Without a list, recheck previously measured
        // places here. A station behind the user may never get another picture.
        if (live == null) {
            val outlined =
                places.filter { it.sharp }.flatMap { it.spots }.mapNotNull { it.detection }.toSet()
            next.lookBack(outlined)
        }
        verifiedNow = estimate.verified
        unverified = !estimate.verified
        alternative = null
        calibration = estimate
        saved = null
        judge = next.judge
        stereo = next.stereo
        followed = next.followed
        places.clear()
        places.addAll(next.places)
        backdrops.clear()
        publish()
        return true
    }

    // A tap can arrive in the middle of a solve. Only published groups belong to the
    // picture the user saw. Keep partial groups too, including the first view of a station.
    private class Group(
        val at: DoubleArray,
        val best: DoubleArray,
        val shots: List<Spot>,
        val reading: Place.Reading,
    )

    @Volatile private var captured = emptyList<Group>()
    @Volatile private var omitted = emptyList<DoubleArray>()
    @Volatile
    var needsReview = false
        private set

    /** Start a separate measurement. The original, including cached readings, remains undoable. */
    fun without(at: DoubleArray, eye: DoubleArray): Sightings {
        val groups = captured
        val next =
            Sightings(
                original,
                saved = saved,
                calibration = calibration,
                seasoned = seasoned,
                say = say,
            )
        next.verifiedNow = verifiedNow
        next.unverified = unverified
        next.alternative = alternative
        next.omitted = omitted + listOf(at)
        // The other places were read through the same lens. Only a correction of the right eye can
        // come from the removed thing: then they are read again. That takes seconds.
        next.needsReview = needsReview || eyeShift?.disagrees(null) == true
        // The finder can split a single object across views. Keep the broad removal for those
        // fragments, but two detections in one picture are evidence of separate objects.
        val matches =
            groups.filter { g ->
                samePlace(eye, at, g.best) || samePlace(eye, at, g.at) || norm(sub(at, g.best)) < .1
            }
        val selected = matches.minByOrNull { norm(sub(at, it.best)) }
        val pictures = selected?.shots?.map { it.sight.id }?.toSet().orEmpty()
        val shots =
            groups
                .filterNot { g ->
                    g === selected || g in matches && g.shots.none { it.sight.id in pictures }
                }
                .flatMap { it.shots }
                .sortedBy { it.sight.id }
                .map { s ->
                    val t = s.sight
                    Spot(
                        s.score,
                        s.o,
                        s.r,
                        s.z,
                        Sight(t.id, t.pose, t.eyes, t.score),
                        s.rays,
                        s.detection,
                        s.projection,
                    )
                }
        // No calls to the networks on the guide thread. If the pictures need a new reading, the
        // calculation thread does that, and meanwhile the present outlines stay.
        next.collect(shots, most = 0, lens = false)
        for (p in next.places) {
            val first = p.spots.first()
            groups
                .firstOrNull { g -> g !== selected && g.shots.any { it.o === first.o && it.r === first.r } }
                ?.let { p.restore(it.reading) }
        }
        next.publish()
        next.backdrops.keep(backdrops)
        next.filterBackdrops(next.backdrops)
        return next
    }

    fun filterBackdrops(memory: BackdropMemory) {
        for (at in omitted) memory.remove(at)
    }

    /**
     * Only the calculation thread may use the judge. Reread from empty stereo and outline caches.
     */
    fun remeasure() {
        val shots = captured.flatMap { it.shots }.sortedBy { it.sight.id }
        places.clear()
        stereo = Stereo(rig, saved)
        followed = saved
        for (frame in shots.groupBy { it.sight.id }.values) collect(frame, 8, lens = true)
        publish()
        needsReview = false
    }

    fun readmit(at: DoubleArray) {
        omitted = omitted.filterNot { it === at }
    }

    /** Compare each new detection to both sides of a removal, using a single publication. */
    private fun exclusions(denied: List<DoubleArray>): (Spot) -> DoubleArray? {
        val positions = denied + captured.map { it.best }
        return { s -> s.nearest(positions)?.let(denied::getOrNull) }
    }

    /** Excluded pictures can advance the second look, but cannot refresh or feed a fit. */
    fun excluded(frame: List<Spot>): List<Spotted> {
        val denied = omitted
        if (denied.isEmpty()) return emptyList()
        val excluded = exclusions(denied)
        return frame.mapNotNull { s ->
            val at = excluded(s) ?: return@mapNotNull null
            Spotted(at, s.score - .3, .0, s.sight.pose.t, picture = s.sight.id)
        }
    }

    fun allowed(frame: List<Spot>): List<Spot> {
        val denied = omitted
        if (denied.isEmpty()) return frame
        val excluded = exclusions(denied)
        return frame.filter { excluded(it) == null }
    }

    /** The network may have cropped a picture before the worker changed the lens. */
    fun project(shots: List<Spot>): List<Spot> {
        if (shots.all { it.projection === rig }) return shots
        return shots.mapNotNull { s ->
            if (s.projection === rig) return@mapNotNull s
            val shot = s.sight
            val found = s.detection ?: return@mapNotNull null
            spot(shot.id, shot.pose, found) { eye, _, _, _, _ -> shot.eyes[eye] }
        }
    }

    /** What stands around the places, for a later world. */
    val backdrops = BackdropMemory()
    internal val places = ArrayList<Place>()
    private var stereo = Stereo(this.rig, this.saved)
    internal val eyeShift
        get() = stereo.shift

    /** The correction that the looks at the places have been compared with. */
    private var followed = this.saved

    /** How many places are firm. */
    @Volatile
    var groups = 0
        private set

    /** Immutable membership for the file worker while the guide still accepts further stations. */
    @Volatile
    internal var retained = PendingSweep.Capture(this, emptyList())
        private set

    internal fun restored(uncertain: Boolean) {
        unverified = uncertain
        take(emptyList(), most = 0, lens = false)
    }

    /** The places, the best first. */
    @Volatile
    var spotted: List<Spotted> = emptyList()
        private set

    @Volatile
    var rejected = emptyList<DoubleArray>()
        private set

    @Volatile private var small = emptyList<Crossing>()

    @Volatile
    internal var witnesses = emptyList<Witness>()
        private set

    /** The guide can finish while the solver is still updating the groups. */
    @Volatile
    internal var measuredCentres = emptyList<DoubleArray>()
        private set

    /**
     * While the joint fit runs, the finder can still point at a new place or confirm that the user
     * is looking at a known one. Only take() may add evidence or give it an outline.
     */
    fun preview(frame: List<Spot>, now: Double): List<Spotted> {
        // Until the precise network confirms an outline, show only the latest finder picture.
        // A long look at an ordinary box can otherwise earn a full bar from finder scores alone.
        val known = spotted.filter { it.body != null }
        val time = frame.firstOrNull()?.sight?.pose?.t ?: return known
        if (now - time > .8) return known
        val positions = known.map { it.at } + rejected
        val showing = known.toMutableList()
        for (s in frame) {
            // Each outline or rejection can claim only its closest detection in this picture.
            val k =
                s.nearest(positions)?.takeIf { index ->
                    frame.minByOrNull { it.matchError(positions[index]) } === s
                }
            if (k != null) {
                if (k >= known.size) continue
                val p = known[k]
                if (time >= p.last)
                    showing[k] =
                        Spotted(
                            p.at,
                            p.worth,
                            p.side,
                            time,
                            p.body,
                            p.shape,
                            p.full,
                            needsStill = p.needsStill,
                            heads = p.heads,
                            watched = p.watched,
                            score = s.score,
                            confirmed = p.confirmed,
                        )
            } else if (small.none { it.matches(s) }) {
                showing += Spotted(add(s.o, s.r, s.z), s.score - .3, .0, time, picture = s.sight.id)
            }
        }
        return showing
    }

    /** A number that no picture here has yet. */
    val nextId
        get() = 1 + (places.maxOfOrNull { p -> p.spots.maxOf { it.sight.id } } ?: 0)

    fun clear() {
        places.clear()
        backdrops.clear()
        stereo = Stereo(rig, saved)
        followed = saved
        publish()
    }

    /** The published fit and its cached readings must survive a failed final solve. */
    fun recalibrated(fit: SelfCal.Estimate): Sightings {
        require(fit.verified)
        return Sightings(original, calibration = fit, seasoned = seasoned, say = say).also {
            it.housingPrior = housingPrior
            it.verifiedNow = true
            it.adopt(this)
        }
    }

    /** Go on with an unfinished visit after the cameras of this headset were learned from it. */
    fun adopt(previous: Sightings) {
        omitted = previous.omitted
        needsReview = previous.needsReview
        take(from(previous), most = 0)
    }

    /** Call after the camera session. Leave the original solution and all readings intact. */
    internal fun from(previous: Sightings): List<Spot> =
        previous.places
            .flatMap { it.spots }
            .sortedBy { it.sight.id }
            .mapNotNull { s ->
                val shot = s.sight
                val found = s.detection ?: return@mapNotNull null
                spot(shot.id, shot.pose, found) { eye, _, _, _, _ -> shot.eyes[eye] }
            }

    /** What is worth keeping of one picture. */
    fun spots(id: Int, pose: Pose, finds: List<Find>, cutter: Cutter) =
        finds
            .filter { it.score >= .4f }
            .sortedByDescending { it.score }
            .take(4)
            .mapNotNull { spot(id, pose, it, cutter) }

    /**
     * most: how often the precise network looks at a place before its word is final. lens: these
     * pictures may still change the correction of the right eye.
     */
    fun take(new: List<Spot>, most: Int = 8, lens: Boolean = true) {
        collect(new, most, lens)
        publish()
    }

    // Two fragments may still be one object. Trust direction until a picture has shown both.
    private fun closest(spot: Spot): Place? {
        fun turn(p: Place) = angle(sub(p.at, spot.o), spot.r)
        val candidates = places.filter { it.last != spot.sight.pose.t && turn(it) < 3.5 }
        val first = candidates.minByOrNull(::turn) ?: return null
        if (candidates.size == 1) return first
        return candidates
            .filter { it === first || it.sharesPicture(first) }
            .minBy { spot.matchError(it.at, grouping = true) }
    }

    // Take the closest pair first. Otherwise a second detection can steal the only existing
    // group just because it has a higher score. A finder picture contains at most four spots.
    private fun group(frame: List<Spot>) {
        val pending = frame.toMutableList()
        while (pending.isNotEmpty()) {
            var nearest: Place? = null
            var next = pending.first()
            var least = Double.POSITIVE_INFINITY
            for (spot in pending) {
                val p = closest(spot) ?: continue
                val d = spot.matchError(p.at, grouping = true)
                if (d < least) {
                    nearest = p
                    next = spot
                    least = d
                }
            }
            if (nearest == null) {
                for (spot in pending) places += Place(spot)
                return
            }
            nearest.take(next)
            pending.remove(next)
        }
    }

    private fun collect(new: List<Spot>, most: Int, lens: Boolean) {
        val previous = followed
        // Here the distance comes from the size. A thing of another size would move the right eye by
        // many pixels, and then no real station is clear any more.
        val others = places.filter { it.strange }
        if (lens)
            judge?.let { by ->
                for (s in new) if (others.none { angle(sub(it.at, s.o), s.r) < 3.5 })
                    stereo.add(s.sight) { by.guess(s)?.p }
            }
        val current = eyeShift
        val changed =
            current != null &&
                places.isNotEmpty() &&
                (current.disagrees(previous) || previous === saved && current !== saved)
        val before = if (changed) places.count { it.sharp } else 0
        if (changed) {
            for (p in places) {
                p.recheck = p.recheck || p.sharp
                p.forgetLens()
            }
        }
        followed = current
        for (frame in new.groupBy { it.sight.id }.values) group(frame)
        join(new)
        if (places.size > 40)
            places
                .sortedBy {
                    it.worth +
                        if (it.last > (new.firstOrNull()?.sight?.pose?.t ?: 0.0) - 3) 1 else 0
                }
                .take(places.size - 40)
                .let { places.removeAll(it.toSet()) }
        judge?.let { by ->
            // Let fresh views refine the correction first. Old crops must not vote again.
            look(by, most, lens, new)
            if (!by.sized) for (p in places) {
                if (p.misjudged()) {
                    p.again { lookBack(by, p, 5, lens = false) }
                    continue
                }
                val s = p.spots.last()
                if (most > 0 && s in new && s.calm && s.sight.eyes.size == 2 && p.judged != p.last)
                    p.redraw { inspect(by, p, s, lens = false) }
            }
            for (p in places) if (p.recheck) {
                if (!p.sharp) lookBack(by, p, p.spots.size, lens = false)
                p.recheck = false
            }
        }
        if (changed) {
            fun EyeShift?.describe() =
                "%.2f,%.2f px scale=%.5f"
                    .format(Locale.ROOT, this?.x ?: .0, this?.y ?: .0, this?.scale ?: .0)
            say(
                "eye shift: ${previous.describe()} -> ${current.describe()} " +
                    "clear=$before->${places.count { it.sharp }}"
            )
        }
    }

    private fun publishCentres() {
        measuredCentres =
            if (places.size < 4) emptyList()
            else
                places
                    .filter {
                        it.sharp && !it.wrong && it.worth > 5.0 && it.spots.size >= Live.MIN_VIEWS
                    }
                    .mapNotNull { it.crossing?.at }
    }

    private fun publish() {
        groups = places.count { it.worth > 1.2 && !it.wrong }
        // After a step the size-based guess can start a second place on the same object.
        // Only a reliable intersection can identify it from that new direction.
        small = places.mapNotNull { if (it.tooSmall) it.crossing else null }
        rejected = places.filter { it.wrong || it.tooSmall }.map { it.at }
        publishCentres()
        witnesses =
            places
                .filter { !it.strange && it.worth > Live.FIRM }
                .flatMap { p ->
                    val eye = p.spots.last().o
                    listOfNotNull(
                        if (p.sharp && !p.wrong) Witness(p.best, eye, .15, "outline") else null,
                        p.crossing?.let {
                            Witness(it.at, eye, .05 + 3 * it.sd, "movement", p.rangeSD, p.spots.size)
                        },
                        // Without the precise network the size is all there is.
                        if (judge == null) Witness(p.at, eye, .35, "size") else null,
                    )
                }
        val snapshot = places.map { Group(it.at, it.best, it.spots.toList(), it.reading) }
        captured = snapshot
        val shots =
            if (groups < 2) emptyList()
            else
                places.indices
                    .filter { i ->
                        places[i].let {
                            it.worth > 1.2 && !it.wrong && it.spots.size >= Live.MIN_VIEWS
                        }
                    }
                    .sortedByDescending { places[it].worth }
                    .take(PendingSweep.MAX_STATIONS)
                    .map { snapshot[it].shots }
        retained = PendingSweep.Capture(this, shots)
        spotted =
            places
                // Give the guide a chance to ask for a still picture during a turn.
                .filter {
                    it.worth > .5 &&
                        !it.strange &&
                        !it.tooSmall &&
                        (it.sharp || small.none { c -> c.matches(it.spots.last()) }) &&
                        (judge == null ||
                            it.judged == Double.NEGATIVE_INFINITY ||
                            it.outlineBalance > 0)
                }
                .sortedByDescending { it.worth }
                .map { it.spotted() }
    }

    /**
     * Report a bad listing only when all the other centres have independent matches. A station that
     * was just not seen has no extra centre to account for.
     */
    internal fun outlier(positions: List<DoubleArray>, seen: List<Int>, margin: Double): Int? {
        if (positions.size < 3 || margin < Live.PLAIN) return null
        val rays = witnesses.filter { it.rangeSD != null && it.rangeSD < Live.MAX_SD }
        if (rays.size != positions.size) return null
        val matches = positions.map { p -> rays.singleOrNull { it.confirms(p) } }
        val k = matches.indices.singleOrNull { matches[it] == null } ?: return null
        if (seen.indices.any { it != k && seen[it] < Live.MIN_VIEWS }) return null
        val other = rays.singleOrNull { it !in matches } ?: return null
        return k.takeIf { positions.all { p -> norm(sub(other.at, p)) > .35 } }
    }

    /** The guide can have measured a station whose outline the joint fit could not use. */
    fun confirmedViews(p: Progress): Map<Int, Int> {
        if (!p.steady || p.lateFit == null || p.margin < Live.PLAIN) return emptyMap()
        val rays = witnesses
        return buildMap {
            for ((k, station) in p.stations.withIndex()) {
                if (station.seen != 0) continue
                val ray = rays.singleOrNull { it.confirms(station.at.p) } ?: continue
                // Even a loose range estimate must not confirm a moved station.
                if (norm(sub(ray.at, station.at.p)) >= 2 * Live.MAX_SD) continue
                if (p.stations.count { ray.confirms(it.at.p) } == 1) put(k, ray.pictures)
            }
        }
    }

    fun misplaced(p: Progress): Int? {
        if (!p.steady) return null
        val k = outlier(p.stations.map { it.at.p }, p.stations.map { it.seen }, p.margin)
        return k?.takeIf { p.stations[it].seen == 0 }
    }

    /** One station must not have two places. */
    private fun join(new: List<Spot>) {
        for (n in new) {
            val p = places.firstOrNull { n in it.spots } ?: continue
            val q = places.firstOrNull { it !== p && it.same(p) } ?: continue
            q.take(p)
            places -= p
        }
    }

    /** One reading per place, at most two per batch. */
    private fun look(by: Judge, most: Int, lens: Boolean, batch: List<Spot>) {
        val now = places.maxOfOrNull { it.last } ?: return
        fun pick(p: Place): Spot? {
            // Sized readings update the stereo correction together from the latest picture.
            if (by.sized)
                return p.spots.last().takeIf { p.last > now - .1 && it.calm && it.sight.eyes.size == 2 }
            // The user may have turned to another station before the solver got this batch.
            return p.spots
                .filter { it.calm && it.sight.eyes.size == 2 && it.sight.pose.t - p.judged > .3 && it in batch }
                .maxByOrNull { it.quality }
        }
        places
            .filter {
                it.worth > .2 &&
                    it.clear + it.vague < most &&
                    !(it.clear >= 2 && it.vague == 0) &&
                    it.last - it.judged > .3
            }
            .sortedBy { it.clear + it.vague }
            .asSequence()
            .mapNotNull { p -> pick(p)?.let { p to it } }
            .take(2)
            .forEach { (p, shot) ->
                p.judged = p.last
                if (read(by, p, shot, lens) == false) p.vague++
            }
    }

    /** True: a clear outline. Null: this picture does not tell. */
    private fun read(by: Judge, p: Place, s: Spot, lens: Boolean): Boolean? {
        val seen = inspect(by, p, s, lens) ?: return null
        if (seen.blur >= Judge.CLEAR) return false
        p.clear++
        p.measured(seen, if (by.sized) null else s)
        return true
    }

    private fun inspect(by: Judge, p: Place, s: Spot, lens: Boolean): Judge.Seen? {
        val shift = eyeShift
        val patch = s.sight.eyes[1]
        val scale = shift?.scale ?: 0.0
        val dx = scale * (patch.x + patch.w * .5 - rig.n[11])
        val dy = scale * ((patch.y + patch.h * .5) * rig.image.stretch - rig.n[12])
        val moved = ((shift?.x ?: 0.0) + dx).roundToInt()
        val down = (((shift?.y ?: 0.0) + dy) / rig.image.stretch).roundToInt()
        val away = if (by.sized) null else p.away(s.o)
        val seen = by.look(centred(s, moved, down), stereo.unsure, away = away) ?: return null
        // With the wrong size the outlines give a wrong offset.
        if (lens && by.sized && seen.blur < Judge.CLEAR)
            stereo.read(s.sight.id, moved + seen.squint - dx)
        return seen
    }

    /**
     * The PC has told what kind the stations are. A place that was read as another kind has a wrong
     * distance: read its stored pictures again.
     */
    fun narrow(by: Judge, shapes: List<Shape>) {
        judge = by
        val names = shapes.map { it.name }.toSet()
        places.forEach { it.narrow(names) }
        publishCentres()
    }

    /** Reads stored pictures of places without a clear look; needs the network. */
    fun lookBack() {
        lookBack(null)
        publishCentres()
    }

    private fun lookBack(outlined: Set<Find>?) {
        val by = judge ?: return
        for (p in places) {
            if (p.worth <= .6 || p.sharp) continue
            if (outlined != null && p.spots.none { it.detection in outlined }) continue
            // The best finder scores need not have the clearest outlines.
            lookBack(by, p, if (outlined == null) 3 else p.spots.size, lens = true)
        }
    }

    private fun lookBack(by: Judge, p: Place, limit: Int, lens: Boolean) {
        p.spots
            .filter { it.sight.eyes.size == 2 && it.calm }
            .sortedByDescending { it.score }
            .take(limit)
            .forEach { if (p.clear < 2) read(by, p, it, lens) }
    }

    // Give the single-picture judge the same correction without resampling the patch.
    private fun centred(s: Spot, moved: Int, down: Int): Spot {
        if (moved == 0 && down == 0) return s
        val t = s.sight
        val r = t.eyes[1]
        val right = Patch(r.x - moved, r.y - down, r.w, r.h, r.rgb)
        return Spot(
            s.score,
            s.o,
            s.r,
            s.z,
            Sight(t.id, t.pose, listOf(t.eyes[0], right), t.score),
            s.rays,
        )
    }

    private fun spot(id: Int, pose: Pose, f: Find, cutter: Cutter): Spot? {
        val rig = this.rig
        val cam =
            List(2) {
                val delay = rig.late(f.points[0].toDouble(), f.points[1] * rig.image.stretch, it)
                rig.camera(pose, it, null, 0, delay)
            }
        val d =
            List(Live.POINTS) {
                mv(
                    cam[0].r,
                    rig.ray(
                        f.points[2 * it].toDouble(),
                        f.points[2 * it + 1] * rig.image.stretch,
                        0,
                    ),
                )
            }
        val mean = DoubleArray(3)
        for (v in d) for (j in 0..2) mean[j] += v[j]
        val c = unit(mean)
        var a = 0.0
        for (i in 3 until Live.POINTS) a += angle(d[i], c) * DEG / (Live.POINTS - 3)
        val z = HALF / a * rig.sizeBias
        if (z < .4 || z > 9) return null
        val x = add(cam[0].o, d[0], z)
        val m = .115 * rig.n[0] / z + 34
        val u = DoubleArray(2)
        val eyes =
            List(2) { e ->
                val q = tv(cam[e].r, sub(x, cam[e].o))
                rig.project(q[0], q[1], q[2], e, u, 0)
                val w = m + if (e == 1) 14 else 0
                val x0 = max(0, (u[0] - w).toInt())
                val x1 = min(rig.image.width, (u[0] + w).toInt())
                val y0 = max(0, ((u[1] - w) / rig.image.stretch).toInt())
                val y1 = min(rig.image.height, ((u[1] + w) / rig.image.stretch).toInt())
                if (x1 - x0 < 24 || y1 - y0 < 24) return null
                cutter.cut(e, x0, y0, x1 - x0, y1 - y0)
            }
        return Spot(
            f.score.toDouble(),
            cam[0].o,
            d[0],
            z,
            Sight(id, pose, eyes, f.score.toDouble()),
            d,
            f,
            rig,
        )
    }
}
