package io.github.haor.overlap

import io.github.haor.overlap.core.Glimpse
import io.github.haor.overlap.core.TrackedFit
import io.github.haor.overlap.core.Live
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Pose
import io.github.haor.overlap.core.add
import io.github.haor.overlap.core.dot
import io.github.haor.overlap.core.mul
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.unit

/** A verdict belongs to the survey, even when the room has a new origin. */
internal data class StationMarks(
    val confirmed: Set<String> = emptySet(),
    val mismatched: Set<String> = emptySet(),
    // The answer behind each verdict. SteamVR can have listed fewer mounts for the first one.
    private val sources: Map<String, Found> = emptyMap(),
) {
    fun forFit(current: Found) =
        keep { it.surveyId === current.surveyId && agrees(it.list, current.list) }

    fun forList(list: List<Station>) = if (list.size < 2) this else keep { agrees(it.list, list) }

    private fun keep(valid: (Found) -> Boolean): StationMarks {
        val left = sources.filterValues(valid)
        if (left.size == sources.size) return this
        return StationMarks(confirmed.intersect(left.keys), mismatched.intersect(left.keys), left)
    }

    // SteamVR can add or omit mounts. Check the shared ones against the original placement.
    private fun agrees(old: List<Station>, list: List<Station>): Boolean {
        if (old === list) return true
        val shared = list.mapNotNull { s -> old.find { it.id == s.id }?.let { it to s } }
        return shared.size >= 2 &&
            sameSurvey(shared.map { it.first }, shared.map { it.second }, CORRECTION_LIMIT)
    }

    fun visibleIn(list: List<Station>): StationMarks {
        val ids = list.map { it.id }
        return copy(confirmed = confirmed.intersect(ids), mismatched = mismatched.intersect(ids))
    }

    fun confirm(id: String, source: Found) =
        copy(confirmed = confirmed + id, sources = sources + (id to source))

    fun dispute(id: String, source: Found) =
        copy(mismatched = mismatched + id, sources = sources + (id to source))
}

// Squared sine of the angle between two bearings, about 0.1 rad of parallax.
private const val PARALLAX = .01

private fun bearing(body: Move, eye: DoubleArray) = unit(body.back().at(eye))

private fun newBearing(previous: DoubleArray?, body: Move, pose: Pose): Boolean {
    if (previous == null) return true
    val c = dot(previous, bearing(body, pose.p))
    return 1 - c * c >= PARALLAX
}

/** Compare independent bearings as well as the ranges from the outlines. */
internal class StationLooks(private val publish: (StationMarks) -> Unit = {}) {
    private class Ray(val eye: DoubleArray, val at: DoubleArray) {
        val direction = unit(sub(at, eye))

        /** Closest points on the two sight lines. A short baseline cannot verify depth. */
        fun crossing(other: Ray): DoubleArray? {
            val c = dot(direction, other.direction)
            val d = 1 - c * c
            if (d < PARALLAX) return null
            val baseline = sub(other.eye, eye)
            val a = dot(baseline, direction)
            val b = dot(baseline, other.direction)
            val u = (a - c * b) / d
            val v = (c * a - b) / d
            if (u <= 0 || v <= 0) return null
            val x = add(eye, direction, u)
            val y = add(other.eye, other.direction, v)
            if (norm(sub(x, y)) > .020) return null
            return mul(add(x, y), .5)
        }
    }

    // Even a cancelled look or a change of list must leave the cameras idle for a minute.
    private var next = .0

    // Unfinished bearings belong to one placement in one tracking frame.
    private class Evidence(val tracker: TrackedFit<Found>, val fit: Found) {
        val epoch = tracker.keep.epoch
        val rays = mutableMapOf<String, ArrayDeque<Ray>>()
        val last = mutableMapOf<String, DoubleArray>()

        fun current(k: TrackedFit<Found>, answer: Found) =
            tracker === k && fit === answer && epoch == k.keep.epoch
    }

    private var evidence: Evidence? = null
    private var retained = StationMarks()
    var marks = StationMarks()
        private set(value) {
            if (field == value) return
            field = value
            publish(value)
        }

    fun listChanged(list: List<Station>) {
        val previous = evidence
        if (previous != null && !sameSurvey(previous.fit.list, list, distance = CORRECTION_LIMIT))
            evidence = null
        retained = retained.forList(list)
        marks = retained.visibleIn(list)
    }

    inner class Look(val tracker: TrackedFit<Found>, val fit: Found, val index: Int) {
        val id = fit.stations[index].id
        val body = tracker.keep.body(index)
        private val source = checkNotNull(evidence)
        private val previous = source.last[id]
        private var active = false

        fun newView(pose: Pose) = newBearing(previous, body, pose)

        fun valid() = source === evidence && source.current(tracker, fit) && safe(tracker)

        // Check the budget again at the point of use, even for a previously issued plan.
        fun begin(now: Double, heat: Int?, pose: Pose?) = synchronized(this@StationLooks) {
            if (active || !valid() || heat == null || heat !in 0..2 || now < next || !available(id))
                return@synchronized false
            if (source.last[id] !== previous || pose == null || !newView(pose))
                return@synchronized false
            next = now + 60
            source.last[id] = bearing(body, pose.p)
            active = true
            true
        }

        fun finish(views: List<Glimpse>): StationMarks {
            if (active && valid()) observe(source, id, body, views)
            active = false
            return marks
        }
    }

    private fun available(id: String) = id !in retained.confirmed && id !in retained.mismatched

    private fun safe(k: TrackedFit<Found>) =
        !k.provisional && !k.checking && !k.byMap && k.keep.exact && k.keep.undisputed

    fun plan(k: TrackedFit<Found>, fit: Found, session: StationSession, pose: Pose?, now: Double): Look? {
        val list = session.guide
        retained = retained.forFit(fit)
        listChanged(list)
        if (evidence?.current(k, fit) == false) evidence = null
        if (list.size < 3 || now < next || now < k.keep.next || pose == null || !calm(pose) || !safe(k))
            return null
        val original = k.first
        if (
            fit.list !== original.list || original.margin < Live.PLAIN ||
                original.stations.size != list.size || original.misplaced != null
        )
            return null
        val index =
            original.stations.indices.firstOrNull { i ->
                val s = original.stations[i]
                if (s.seen != 0 || !k.unmeasuredAt(i, s.at.p) || s.id in fit.confirmed || !available(s.id))
                    return@firstOrNull false
                val body = k.keep.body(i)
                k.glance.shows(pose, body) && newBearing(evidence?.last?.get(s.id), body, pose)
            } ?: return null
        if (!sameSurvey(fit.list, list, distance = CORRECTION_LIMIT) ||
            k.keep.estimate(now, pose.p).uncertain)
            return null
        if (evidence == null) evidence = Evidence(k, fit)
        return Look(k, fit, index)
    }

    private fun observe(source: Evidence, id: String, expected: Move, views: List<Glimpse>) {
        views.lastOrNull()?.let { source.last[id] = bearing(expected, it.eye) }
        val rays = source.rays.getOrPut(id) { ArrayDeque() }
        val local = expected.back()
        for (g in views) {
            if (!g.clear) continue
            // Compare in the listed station's frame so ordinary tracking updates cancel out.
            rays.addLast(Ray(local.at(g.eye), local.at(g.at)))
            if (rays.size > 3) rays.removeFirst()
            if (rays.size < 3) continue
            val cross =
                rays.indices.flatMap { i ->
                    (0 until i).mapNotNull { j -> rays[i].crossing(rays[j]) }
                }
            if (cross.isEmpty()) continue
            // A common depth bias can hide a 100 mm move in three clear outlines.
            retained =
                when {
                    rays.all { norm(it.at) < .050 } && cross.all { norm(it) < .050 } ->
                        retained.confirm(id, source.fit)
                    cross.all { p -> norm(p) > .080 && rays.all { norm(sub(it.at, p)) < .050 } } ->
                        retained.dispute(id, source.fit)
                    else -> continue
                }
            marks = retained.visibleIn(source.fit.list)
            return
        }
    }
}

/** A supplemental look has no reference images and cannot enter DriftTracker's observation history. */
internal fun Hub.inspect(look: StationLooks.Look, current: () -> Boolean) {
    fun active() = current() && synchronized(outgoing) { look.valid() } && mayUseCamera()
    if (!active() || !camerasMayOpen()) return
    val heat = Cost.heat()
    if (!synchronized(outgoing) { look.begin(bootTime(), heat, track.now()) }) return
    val result =
        peek(
            context, look.tracker.glance, mapOf(look.index to look.body), Math.PI / 180,
            track, ::active, newView = look::newView,
        )
    if (!active()) return
    synchronized(outgoing) {
        if (!current() || !look.valid()) return
        look.finish(result.seen)
    }
}

/** Show the additional observations without changing the answer sent for alignment. */
internal fun Found.forWindow(marks: StationMarks): Found {
    val extra = marks.forFit(this).confirmed
    if (extra.isEmpty()) return this
    return Found(
        room, stations, others, margin, list, sd, at, bodies, hand, seasoned, misplaced,
        confirmed + extra.associateWith { 3 },
        surveyId,
    )
}
