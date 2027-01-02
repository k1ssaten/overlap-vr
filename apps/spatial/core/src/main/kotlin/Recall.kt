package io.github.haor.overlap.core

import java.util.Locale
import kotlin.math.IEEErem
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

private const val DEG = PI / 180
private const val NEW_DIRECTION = RecallTrigger.NEW_DIRECTION

/** From this world to the stationary frame, valid since the last break in tracking. */
class MapFrame(val since: Double, val stationary: Move, val error: MapError? = null) {
    /** The headset has said the same again. */
    fun tells(next: Move) =
        norm(sub(next.p, stationary.p)) < .001 &&
            norm(turnOf(mm(next.r, transpose(stationary.r)))) < .0002
}

/**
 * Match short, independent stereo looks to a previous survey. The old world supplies a rigid
 * constellation and the lens correction. Fresh stereo views put it in this world.
 */
class Recall(
    val known: Known,
    private val oldFloor: Double = Double.NaN,
    /** What stood around each station during the survey. */
    private val backdrops: List<List<Backdrop>> = emptyList(),
    private val allowPlaces: Boolean = true,
    private val rivals: List<BackdropMemory.Rival> = emptyList(),
) {
    // A fresh two-station baseline shares the survey's line and lens correction.
    // For a room match or a single outline the placement adds independent variance.
    internal class Spread(val survey: Double, val placement: Double, baseline: Boolean = false) {
        val sd = if (baseline) max(survey, placement) else hypot(survey, placement)
    }

    private fun roomSpread(fit: Double) = Spread(known.handSD, hypot(.010, fit))

    class Way
    internal constructor(
        val by: Move,
        val stations: List<Int>,
        internal val spread: Spread,
        internal val cost: Double,
        internal val accuracy: Accuracy? = null,
    ) {
        val sd = spread.sd
    }

    class Result
    internal constructor(
        val ways: List<Way>,
        /** The surroundings fix the whole room. No second station is needed. */
        val exact: Boolean = false,
        val accuracy: Accuracy? = null,
        /** The current stationary frame, only when it settled a doubt about a single look. */
        val confirmedBy: MapFrame? = null,
        /** A small detail identified the map. Only the map supplied the placement. */
        val mapPlacement: Boolean = false,
    ) {
        val best = ways.first()
        val byRoom = exact && best.stations.isEmpty()
        val paired = exact || best.stations.size == 2
        val margin = if (ways.size == 1) 99.0 else 0.0
        // The PC can select any of these. Do not quote the precision of just the winner.
        internal val spread = ways.maxBy { it.spread.placement }.spread
        val sd = spread.sd
    }

    // Use the measured disparity as the centre of the prior, including for the first crop.
    val rig =
        Rig(
            known.rig.n.copyOf().apply {
                this[2] -= known.squint * .5
                this[11] += known.squint * .5
            },
            known.rig.sizeBias,
            known.rig.skew,
            known.rig.image,
        )

    private class Clear(val pose: Pose, val seen: Judge.Seen)

    private class Burst(val views: List<Clear>) {
        val p = DoubleArray(3) { i -> median(DoubleArray(views.size) { views[it].seen.at.p[i] }) }
        val r =
            views
                .minBy { a ->
                    views.sumOf { b -> norm(turnOf(mm(a.seen.at.r, transpose(b.seen.at.r)))) }
                }
                .seen
                .at
                .r
        /** "Up" in the axes of the body. One real picture tells it only to about four degrees. */
        val up = unit(views.map { it.seen.at.r.copyOfRange(3, 6) }.reduce { a, b -> add(a, b) })
        val far = norm(sub(p, views.last().pose.p))
    }

    private val finder = Backdrops(rig)
    private val places = Places(rig)
    /**
     * Looks of the last seconds that agree with each other, the oldest first. Each of them left a
     * doubt, for example a mirror, that a look from another place or in another direction removes.
     */
    private val witnesses = ArrayList<Places.Look>()
    private var awaitingMap: Places.Look? = null
    /** It did not confirm the look that waits. The headset can still find another map. */
    private var refused: MapFrame? = null
    private val recent = WallViews()
    private var learning = WallViews.Learning()
    private var lastView = Double.NaN
    val hasView
        get() = lastView.isFinite() && result == null

    /**
     * Only a station can put the collected views into survey coordinates. The pose reader tells
     * when the uninterrupted stream began, even if no map is available.
     */
    fun extended(since: Double, report: ((String) -> Unit)? = null): List<List<Backdrop>>? {
        val r = result ?: return null
        if (!r.exact || r.byRoom || r.sd >= .03) return null
        val t = around.lastOrNull()?.second?.pose?.t ?: return null
        val by = r.best.by.back()
        var groups = backdrops
        val log = learning.copy()
        for (view in recent.views.asReversed()) {
            when {
                view.pose.t < since -> log.moved++
                t - view.pose.t < .15 -> log.late++
                else -> groups = WallViews.extend(groups, known.bodies, view.moved(by), log) ?: continue
            }
        }
        if (report != null && log.offered > 0) {
            val old = backdrops.flatten().toHashSet()
            report(log.line(groups.sumOf { group -> group.count { it !in old } }))
        }
        return groups.takeUnless { it === backdrops }
    }

    val canPlace
        get() = allowPlaces && result == null && !conflict && backdrops.any { it.isNotEmpty() }

    val waiting
        get() = witnesses.isNotEmpty() && canPlace

    val waitingForMap
        get() = awaitingMap != null && canPlace && !met

    /** The finder is examining this exposure too. Only its own miss can release this candidate. */
    fun takeDetail(): Recall? {
        if (awaitingMap?.needsMap != true) return null
        return resume().also { awaitingMap = null }
    }

    val needsTurn
        get() = waiting && witnesses.all { it.needsTurn }

    /** No station was seen. Never count repeated copies of one exposure as witnesses. */
    @JvmOverloads
    fun room(scene: Scene, floor: Double, probe: Places.Probe = Places.Probe()): Result? {
        awaitingMap = null
        if (!canPlace || met) return probe.stop("unavailable")
        if (norm(scene.pose.w) > .5) return probe.stop("motion")
        probe.left = scene.eyes[0].ray.size
        probe.right = scene.eyes[1].ray.size
        witnesses.removeAll { scene.pose.t - it.pose.t > 12 }
        learning.offered++
        val back = finder.remember(scene)
        if (back == null) {
            learning.few++
            return probe.stop("stereo")
        }
        probe.points = back.size
        // Even a near duplicate counts as a previous attempt.
        val afterMiss = scene.pose.t - lastView in .0..12.0
        lastView = scene.pose.t
        recent.add(back, learning)
        val looks = places.see(backdrops, back, probe, known, rivals)
        return confirm(looks, probe, afterMiss)
    }

    internal fun confirm(
        looks: List<Places.Look>,
        probe: Places.Probe,
        afterMiss: Boolean = false,
    ): Result? {
        awaitingMap = null
        val now = looks.firstOrNull() ?: return null
        val old = now.by.back().at(now.pose.p)
        fun agrees(w: Places.Look) =
            agree(norm(sub(w.by.at(old), now.pose.p)), turnAbout(now.by.r, w.by.r))
        if (now.needsMap) {
            // Preserve the ordinary miss and its schedule. No number of small details
            // can corroborate one another or displace a previous wall witness.
            if (witnesses.all(::agrees)) {
                awaitingMap = now
                refused = null
            }
            return null
        }
        if (!witnesses.all(::agrees)) {
            // A single misplaced exposure must not decide the next one as well.
            witnesses.clear()
            witnesses += now
            return probe.stop("disagree")
        }
        val other =
            looks.getOrNull(1)?.takeUnless { now.needsTurn }
                ?: witnesses.firstOrNull {
                    // A turn in place can expose two walls that no single mirror could show.
                    now.pose.t - it.pose.t in .15..12.0 &&
                        !(now.needsTurn && it.needsTurn && now.mightShareGlass(it)) &&
                        (norm(sub(now.pose.p, it.pose.p)) >= .10 ||
                            now.needsTurn && it.needsTurn && !now.mightShareGlass(it) ||
                            now.independent &&
                                it.independent &&
                                angle(mv(now.pose.r, FRONT), mv(it.pose.r, FRONT)) >= NEW_DIRECTION)
                }
        witnesses += now
        // If no earlier picture placed the room, corroborate a lone reference before
        // publishing it. Independent references can still answer on this picture.
        if (other == null && (afterMiss || !now.independent)) {
            awaitingMap = now
            refused = null
            return probe.stop(if (now.needsTurn) "turn" else "second-view")
        }
        return place(now, old, other, probe)
    }

    /**
     * The full search has already picked one place and ruled out rivals. A full wall supplies the
     * placement. A detail can only confirm a map, even if it arrives later.
     */
    fun confirmMap(
        reference: Move?,
        frame: MapFrame?,
        at: Double,
        probe: Places.Probe = Places.Probe(),
    ): Result? {
        if (!waitingForMap) return null
        probe.map = if (reference == null) "unknown" else if (frame == null) "later" else "old"
        if (reference == null || frame == null || frame === refused) return null
        val now = checkNotNull(awaitingMap)
        if (
            at - now.pose.t !in .0..12.0 ||
                now.pose.t < frame.since ||
                witnesses.any { it.pose.t < frame.since }
        )
            return null
        refused = frame
        val by = frame.stationary.back() * reference
        // The map can tilt as well as turn. Compare it at the head, not the tracking origin.
        fun agrees(look: Places.Look): Boolean {
            val old = look.by.back().at(look.pose.p)
            val turn = norm(turnOf(mm(by.r, transpose(look.by.r))))
            val shift = norm(sub(by.at(old), look.pose.p))
            probe.map = "%.0fmm/%.2fdeg".format(Locale.ROOT, 1e3 * shift, turn / DEG)
            return agree(shift, turn)
        }
        if (!witnesses.all(::agrees)) return null
        if (now.needsMap) {
            val error = frame.error ?: return null
            if (!agrees(now)) return null
            val spread = Spread(known.handSD, error.at(ARM))
            probe.sd = spread.sd
            if (!(spread.placement < LOST_SD)) return null
            val old = by.back().at(now.pose.p)
            val accuracy =
                known.accuracy?.plus(
                    P80 * error.at(known.radius(old)),
                    P80 * error.at(HAND_DISTANCE),
                )
            // A later station can still register earlier misses, never this detail.
            if (recent.remove(now.pose)) learning.offered--
            witnesses.clear()
            awaitingMap = null
            probe.reason = "placed"
            return Result(
                    listOf(Way(by, emptyList(), spread, .0)),
                    exact = true,
                    accuracy,
                    frame,
                    mapPlacement = true,
                )
                .also { result = it }
        }
        return place(now, now.by.back().at(now.pose.p), null, probe, frame)
    }

    private fun place(
        now: Places.Look,
        old: DoubleArray,
        other: Places.Look?,
        probe: Places.Probe,
        confirmedBy: MapFrame? = null,
    ): Result? {
        val lever = max(now.reach, known.bodies.minOfOrNull { norm(sub(it.p, old)) } ?: .0) + ARM
        var by = now.by
        var fit = hypot(now.shift, lever * now.turn)
        var difference = .0
        var angle = .0
        if (other != null) {
            val shift = norm(sub(other.by.at(old), now.pose.p))
            val turn = turnAbout(now.by.r, other.by.r)
            if (!agree(shift, turn)) return probe.stop("disagree")
            val r = mm(rot(.0, turn * .5, .0), now.by.r)
            val centre = mul(add(now.pose.p, other.by.at(old)), .5)
            by = Move(r, sub(centre, mv(r, old)))
            difference = shift
            angle = turn
            fit =
                hypot(
                    max(fit, hypot(other.shift, lever * other.turn)),
                    (shift + lever * abs(turn)) / 2,
                )
        }
        val spread = roomSpread(fit)
        probe.sd = spread.sd
        if (!(spread.placement < LOST_SD)) return probe.stop("uncertain")
        probe.reason = "placed"
        // A common depth bias moves two views along their sight lines. It can
        // cancel when the user turns to face the opposite wall.
        val shared =
            if (other == null) .010
            else .005 * norm(add(mv(now.pose.r, FRONT), mv(other.pose.r, FRONT)))
        fun radius(arm: Double): Double {
            // Places allows 1 mrad per feature. Use half of this for a typical match.
            fun noise(v: Places.Look) = .5 * hypot(v.shift, arm * v.turn)
            val fitError = if (other == null) noise(now) else hypot(noise(now), noise(other)) / 2
            val split = hypot(difference, arm * angle) / 2
            return hypot(shared, hypot(fitError, split))
        }
        val accuracy = known.accuracy?.plus(radius(known.radius(old)), radius(HAND_DISTANCE))
        return Result(listOf(Way(by, emptyList(), spread, .0)), exact = true, accuracy, confirmedBy)
            .also { result = it }
    }

    // Learned directions must never become the anchor for another update.
    private val memory by lazy {
        backdrops.map { views -> views.take(views.directCount).map(finder::solid) }
    }
    private val unlisted by lazy { rivals.map { it.at to it.views.map(finder::solid) } }
    private val hasViews = rivals.isNotEmpty() || backdrops.any { it.isNotEmpty() }
    private var sawUnlisted = false
    /** The last looks at one station together with what is around it. */
    private val around = ArrayList<Pair<Judge.Seen, Scene>>()
    private val pending = ArrayList<Clear>()
    private var first: Burst? = null
    var result: Result? = null
        private set

    /** Three clear views contradict the survey. Withdraw even a provisional placement. */
    var conflict = false
        private set(value) {
            field = value
            // The next search must not build on the looks of a wrong survey.
            if (value) {
                witnesses.clear()
                awaitingMap = null
            }
        }

    /** A background match identifies one mount. A wrong span alone cannot say which one moved. */
    var pushedStation: Int? = null
        private set

    /** A station was in the pictures, whether it was recognized or not. */
    var met = false
        private set

    var sawBody = false
        private set

    var oblique = false
        private set

    var support = 0
        private set

    var second = 0
        private set

    var bodyDelta: Double? = null
        private set

    /** A cancelled camera session must not mutate a pending placement. */
    fun resume(awaitPair: Boolean = false): Recall {
        // A room answer is already live. Verify it with a fresh station observation,
        // never with a second copy of the same wall.
        if (result?.byRoom == true)
            return Recall(known, oldFloor, backdrops, allowPlaces = false, rivals = rivals).also {
                it.recent.copyFrom(recent)
                it.learning = learning.copy()
            }
        return Recall(known, oldFloor, backdrops, allowPlaces, rivals).also {
            it.beside(this)
            it.first = first
            if (!awaitPair) it.result = result
        }
    }

    /**
     * What the next look goes on with after [rest] of a look that has ended. An answer that nobody
     * has published must not stay: it would stand in the way of each other one.
     */
    fun after(rest: Recall) = if (rest.result === result) rest else this

    /** The held workers have stopped. A fix already in progress can supersede a detail. */
    fun correction(finder: Recall, walls: Recall?): Recall? {
        if (result?.mapPlacement != true) return null
        val finished =
            listOfNotNull(finder, walls).firstOrNull {
                val answer = it.result
                it.conflict || answer != null && answer.paired && !answer.mapPlacement
            } ?: return null
        // Keep the missed views without reintroducing the detail into learning.
        finished.beside(this)
        return finished
    }

    /** A held session goes on through many looks. Each of them has a verdict of its own. */
    fun nextLook() {
        met = false
        sawBody = false
        oblique = false
        support = 0
        second = 0
        bodyDelta = null
    }

    /** The walls were compared beside this search. [extended] and the next search need them. */
    fun beside(walls: Recall) {
        witnesses.clear()
        witnesses += walls.witnesses
        awaitingMap = walls.awaitingMap
        refused = walls.refused
        lastView = walls.lastView
        recent.copyFrom(walls.recent)
        learning = walls.learning.copy()
    }

    fun expected(pose: Pose): Boolean {
        val answer = result ?: return false
        val head = Move(pose.r, pose.p)
        return answer.ways.any { way ->
            known.bodies.indices.any { i ->
                (!answer.byRoom || i in known.seen) &&
                    i !in way.stations &&
                    inView(head, way.by.at(known.bodies[i].p))
            }
        }
    }

    /** The old survey contributes its uncertainty once. DriftTracker adds only subsequent drift. */
    fun placed(answer: Result) =
        Known(
            known.rig,
            known.shape,
            known.bodies.map { answer.best.by * it },
            known.fat,
            known.squint,
            (known.seen + answer.best.stations).distinct(),
            known.initialVariance,
            answer.sd,
            answer.accuracy,
        )

    /** Only geometry is retained between bursts, never pixels or a network. */
    fun take(
        spots: List<Spot>,
        judge: Judge,
        floor: Double,
        still: Boolean,
        surroundings: ((Pose) -> Scene?)? = null,
    ): Result? {
        for (s in spots.take(2)) {
            if (s.score < SURE || norm(s.sight.pose.w) > .5) continue
            met = true
            val old = first
            val again = old != null && s.nearest(listOf(old.p)) != null
            if (again && !hasViews) continue
            val seen = judge.look(s, .25, 4) ?: continue
            if (surroundings != null && plausible(s.sight.pose, seen)) {
                val scene = if (hasViews) surroundings(s.sight.pose) else null
                if (scene != null) {
                    recognize(seen, scene)?.let { return it }
                    if (sawUnlisted) continue
                }
            }
            if (conflict) return null
            if (again) continue
            val answer = add(s.sight.pose, seen, floor, still)
            if (answer != null) return answer
        }
        return null
    }

    private fun plausible(pose: Pose, seen: Judge.Seen): Boolean {
        if (
            conflict ||
                result?.paired == true ||
                seen.obs.size != 2 ||
                seen.shape.name != known.shape.name ||
                !(seen.blur < Judge.CLEAR)
        )
            return false
        val far = norm(sub(seen.at.p, pose.p))
        if (far !in .7..CAMERA_RANGE) return false
        val face = angle(mv(seen.at.r, FRONT), sub(pose.p, seen.at.p))
        if (face > 70) oblique = true
        if (face <= 70) sawBody = true
        return face <= 70
    }

    /**
     * The walls and the furniture tell which station this is and how the room is turned. The body
     * is a second witness: its own turn is rough, but it cannot be wrong by a quarter circle.
     */
    internal fun recognize(seen: Judge.Seen, scene: Scene): Result? {
        sawUnlisted = false
        around.removeAll {
            scene.pose.t - it.second.pose.t > 6 || norm(sub(it.first.at.p, seen.at.p)) > .3
        }
        around += seen to scene
        if (around.size > PICTURES) around.removeAt(0)
        val at =
            DoubleArray(3) { i -> median(DoubleArray(around.size) { around[it].first.at.p[i] }) }
        val scenes = around.map { it.second }
        val found =
            known.bodies.indices
                .mapNotNull { k ->
                    val views = memory.getOrNull(k)?.ifEmpty { null } ?: return@mapNotNull null
                    // The face of the body tells roughly from which side it is seen now.
                    val body = known.bodies[k]
                    val side = tv(seen.at.r, sub(scene.pose.p, at))
                    val near =
                        views
                            .sortedBy { norm(sub(tv(body.r, sub(it.eye, body.p)), side)) }
                            .take(VIEWS)
                    finder.find(near, scenes, body.p, at)?.let { k to it }
                }
                .sortedByDescending { it.second.support }
        // The missing mount has no reliable listed turn for selecting a side. Use its
        // own sweep views only. It can veto an identity but can never supply a placement.
        val other =
            unlisted.maxOfOrNull { (p, views) -> finder.find(views, scenes, p, at)?.support ?: 0 }
                ?: 0
        val best = found.firstOrNull()
        val votes = best?.second?.support ?: 0
        if (other >= WALL_POINTS && votes < 2 * other) {
            // Do not turn this same mount into a listed one through the outline fallback.
            sawUnlisted = true
            pending.removeAll { norm(sub(it.seen.at.p, at)) < .5 }
            if (result == null && first?.let { norm(sub(it.p, at)) < .5 } == true) first = null
        }
        val (k, back) = best ?: return null
        val rival = max(other, found.getOrNull(1)?.second?.support ?: 0)
        val body = turnAbout(known.bodies[k].r, seen.at.r)
        val delta = abs((body - back.yaw).IEEErem(2 * PI))
        fun reportMatch() {
            support = back.support
            second = rival
            bodyDelta = delta / DEG
        }
        if (back.support > support) reportMatch()
        if (back.support < WALL_POINTS || back.support < 2 * rival) return null
        if (delta > 25 * DEG) return null
        val head = scene.pose.p
        val far = norm(sub(at, head))
        if (norm(sub(back.place, at)) > .05 + .015 * far * far) {
            // The room is the same one, but the station stands beside its old place.
            conflict = around.size == PICTURES
            if (conflict) pushedStation = k
            return null
        }
        return station(k, back, far)?.also {
            // Report the accepted match even if a rejected candidate had more votes.
            reportMatch()
            pending.clear()
            result = it
        }
    }

    /** A match around a mount must place the hand as reliably as a wall match. */
    internal fun station(k: Int, back: Backing, far: Double): Result? {
        val fit = back.turnError * (far + ARM) + back.placeError
        val spread = roomSpread(fit)
        if (!(spread.placement < LOST_SD)) return null
        val turn = rot(.0, back.yaw, .0)
        val by = Move(turn, sub(back.place, mv(turn, known.bodies[k].p)))
        // A turn about this mount moves distant stations most. Nearby wall points
        // share depth errors even when the match has many votes.
        fun radius(arm: Double) = P80 * hypot(.010, hypot(back.placeError, arm * back.turnError))
        val accuracy =
            known.accuracy?.plus(
                radius(known.radius(known.bodies[k].p)),
                radius(hypot(far, HAND_DISTANCE)),
            )
        return Result(listOf(Way(by, listOf(k), spread, .0)), exact = true, accuracy)
    }

    internal fun add(pose: Pose, seen: Judge.Seen, floor: Double, still: Boolean): Result? {
        if (!plausible(pose, seen)) return null
        val far = norm(sub(seen.at.p, pose.p))
        val old = first
        if (old != null && norm(sub(seen.at.p, old.p)) < .5) return null
        pending.removeAll { pose.t - it.pose.t > 2.0 }
        if (pending.any { pose.t - it.pose.t < .14 && norm(sub(it.seen.at.p, seen.at.p)) < .5 })
            return null
        val v = Clear(pose, seen)
        pending += v
        val group =
            pending.filter {
                norm(sub(it.seen.at.p, seen.at.p)) < .03 + .006 * far * far &&
                    norm(turnOf(mm(it.seen.at.r, transpose(seen.at.r)))) < 7 * DEG
            }
        if (group.size < PICTURES) return null
        val burst = Burst(group.takeLast(PICTURES))
        val looks = listOfNotNull(old, burst)
        val choices =
            if (old == null) known.bodies.indices.map { listOf(it) }
            else
                known.bodies.indices.flatMap { a ->
                    known.bodies.indices
                        .filter { it != a && matchesSpan(a, it, old, burst) }
                        .map { listOf(a, it) }
                }
        fun orders(height: Double) =
            choices.mapNotNull { fit(looks, it, height, still) }.sortedBy { it.cost }
        // A normal floor helps distinguish similar mounts. If no order passes, the user may
        // have reset it. Require the same station geometry as in a visit with no floor.
        val ranked = orders(floor)
        val ways =
            if (floor.isFinite() && oldFloor.isFinite() && ranked.none { it.cost <= 9 })
                orders(Double.NaN)
            else ranked
        // Too many plausible orders do not disprove the survey.
        if (ways.size > 4) return null
        if (ways.isEmpty() || ways.first().cost > 9) {
            // A noisy body turn alone cannot disprove an unpublished survey. Do not accept
            // the fit. Keep looking if a pair has the right spacing and height difference.
            conflict = old != null && (result != null || choices.isEmpty())
            return null
        }
        pending.clear()
        if (old == null) first = burst
        val estimates = ways.mapNotNull { it.accuracy }
        val accuracy =
            if (estimates.size == ways.size)
                Accuracy(estimates.maxOf { it.stationError }, estimates.maxOf { it.handError })
            else null
        return Result(ways, accuracy = accuracy).also { result = it }
    }

    private fun matchesSpan(i: Int, j: Int, first: Burst, next: Burst): Boolean {
        val a = sub(known.bodies[j].p, known.bodies[i].p)
        val b = sub(next.p, first.p)
        val span = hypot(a[0], a[2])
        if (span <= .5 || span < (first.far + next.far) / 4) return false
        return abs(norm(a) - norm(b)) <= .05 && abs(a[1] - b[1]) <= .05 + span * .012
    }

    private fun fit(looks: List<Burst>, ids: List<Int>, floor: Double, still: Boolean): Way? {
        val mounts = ids.map { known.bodies[it] }
        val pair = ids.size > 1
        val head = looks.last().views.last().pose.p
        var yaw = turnAbout(mounts[0].r, looks[0].r)
        if (pair) {
            val a = sub(mounts[1].p, mounts[0].p)
            val b = sub(looks[1].p, looks[0].p)
            yaw = atan2(b[0], b[2]) - atan2(a[0], a[2])
        }
        var cost = 0.0
        var worstLean = 0.0
        for ((i, m) in mounts.withIndex()) {
            val l = looks[i]
            val lean = angle(m.r.copyOfRange(3, 6), l.up)
            if (!(lean < 8)) return null
            worstLean = max(worstLean, lean)
            cost += lean * lean / 6
            if (floor.isFinite() && oldFloor.isFinite()) {
                val h = abs((m.p[1] - oldFloor) - (l.p[1] - floor))
                // A floor can be reset between visits. It cannot decide between identical bodies.
                if (h > .25 && lean > 4) return null
                cost += h * h / (.06 * .06)
            }
            if (pair) {
                val turn = abs((turnAbout(m.r, l.r) - yaw).IEEErem(2 * PI)) / DEG
                if (turn > 9) return null
                cost += turn * turn / 9
            }
        }
        // Use the measured body turns for the outlines. The PC receives the listed turns.
        val layout = Layout(mounts.map { Listed("", it.r, it.p) })
        val start = DoubleArray(size(layout))
        start[0] = yaw.IEEErem(2 * PI)
        looks[0].p.copyInto(start, 3)
        val poses = ArrayList<Pose>()
        val obs = ArrayList<Obs>()
        for ((i, l) in looks.withIndex()) for (v in l.views) {
            val f = poses.size
            poses += v.pose
            for (o in v.seen.obs) {
                val t = add(o.t, o.n, -known.fat[ids[i]])
                obs += Obs(f, o.eye, i, o.y, t, o.n, o.s, o.late)
            }
        }
        val solution = Solver(rig, layout, squint = .25, body = .3).solve(start, poses, obs)
        val q = solution.q
        // One body cannot separate its own lean from a change in gravity.
        val rotation = if (pair) worldTurn(q) else rot(.0, q[0], .0)
        val by = Move(rotation, sub(q.copyOfRange(3, 6), mv(rotation, mounts[0].p)))
        // A bad fit is not evidence in favour of another ID. Retain a plausible rival.
        if (hypot(q[1], q[2]) > 1.5 * DEG || abs((q[0] - yaw).IEEErem(2 * PI)) > 7 * DEG) {
            if (worstLean > 4) return null
            cost += 20
        }
        if (
            cost < 9 &&
                still &&
                norm(sub(by.at(head), head)) < .08 &&
                norm(turnOf(rotation)) < 3 * DEG
        )
            cost *= .1
        val fit = solution.handSpread(head) ?: return null
        // Repeated pictures of a lone body cannot remove its yaw bias.
        val spread = Spread(known.handSD, if (pair) fit else max(.055, fit), baseline = pair)
        if (!spread.sd.isFinite()) return null
        val accuracy =
            known.accuracy?.let {
                if (pair) {
                    // The new baseline and the survey share the same geometry.
                    solution.accuracy(layout, head)?.let { fresh ->
                        Accuracy(
                            max(it.stationError, fresh.stationError),
                            max(it.handError, fresh.handError),
                        )
                    }
                } else {
                    // A bare housing cannot fix the room turn. Keep the measured floor.
                    val yaw = max(.9 * DEG, sqrt(checkNotNull(solution.cov)[0]))
                    val arm = known.radius(mounts.first().p)
                    Accuracy(hypot(it.stationError, P80 * arm * yaw), spread.sd)
                }
            }
        return Way(by, ids, spread, cost, accuracy)
    }

    companion object {
        internal fun agree(shift: Double, turn: Double) =
            shift + ARM * abs(turn) <= .04 && abs(turn) <= DEG

        const val PICTURES = 3
        /** The least score of a finder result that counts as a station. */
        const val SURE = .6
        /** Views of the memory that a look is compared with. */
        private const val VIEWS = 5
        private val FRONT = vec(.0, .0, -1.0)
    }
}

/** A change of gaze gets a new chance immediately. Do not run the finder continuously on a wall. */
class RecallTrigger(
    private val heights: List<Double>,
    /** Null from the map when no placement is available yet. */
    private val onMap: ((Pose) -> Boolean?)? = null,
) {
    private var last: Pose? = null
    /** Seconds between failed looks from the same place. Motion restores the normal cadence. */
    private var retry = .0
    /** Times of the looks at the room, whatever stands in it. */
    private val attempts = ArrayDeque<Double>()
    private var begun = Double.NaN
    /** The last look with the finder. */
    private var tried = Double.NEGATIVE_INFINITY
    /** After pictures that said nothing, the next look waits until then. */
    private var rest = Double.NEGATIVE_INFINITY
    private var blanks = 0
    /** Where the last look with the finder went. Null after the head has left that height. */
    private var gaze: DoubleArray? = null
    private val finds = ArrayDeque<Double>()

    /** The place is unknown. Then each turn towards another wall is a chance to see a station. */
    var missing = false

    // Notice even a small excursion between looks, including a turn that ends where it began.
    private fun noticeMotion(pose: Pose) {
        val previous = last ?: return
        if (retry == .0) return
        if (
            norm(sub(previous.p, pose.p)) >= .002 ||
                norm(turnOf(mm(pose.r, transpose(previous.r)))) >= .2 * DEG
        )
            retry = .0
    }

    fun due(pose: Pose, manual: Boolean, search: Recall, mayOpen: () -> Boolean): Boolean {
        noticeMotion(pose)
        // Notice also a quick look at the floor.
        val visible = if (search.result != null) search.expected(pose) else station(pose)
        if (!visible) gaze = null
        if (norm(pose.w) > .5) return false
        if (!manual) {
            if (pose.t < rest) return false
            // The map already placed the walls. Only spend the usual finder opportunities.
            if (onMap != null && !mayFind(pose, visible)) return false
            val direction = mv(pose.r, vec(.0, .0, -1.0))
            val previous = last
            val entering =
                previous != null &&
                    search.result?.byRoom == true &&
                    !search.expected(previous) &&
                    visible
            val delay =
                when {
                    search.result == null && retry > REPEAT -> retry
                    // A stationary user cannot give a second position. Try the mount instead.
                    search.waiting && mayFind(pose, visible) -> 1.0
                    else -> REPEAT
                }
            // Somebody who looks at a station gets it back, however many walls came before.
            if (search.canPlace && !mayPlace(pose) && !mayFind(pose, visible)) return false
            if (
                previous != null &&
                    !entering &&
                    pose.t - previous.t < delay &&
                    angle(direction, mv(previous.r, vec(.0, .0, -1.0))) < NEW_DIRECTION &&
                    norm(sub(previous.p, pose.p)) < (if (search.waiting) .10 else .25)
            )
                return false
            if (!search.canPlace && !visible) return false
        }
        return mayOpen()
    }

    /** The survey height is only a hint while the position is unknown. */
    private fun station(pose: Pose): Boolean {
        onMap?.invoke(pose)?.let { return it }
        val direction = mv(pose.r, vec(.0, .0, -1.0))
        val pitch = atan2(direction[1], hypot(direction[0], direction[2]))
        return heights.any { h ->
            val near = atan2(h, .7)
            val far = atan2(h, CAMERA_RANGE)
            pitch in (minOf(near, far) - 12 * DEG)..(maxOf(near, far) + 12 * DEG)
        }
    }

    private fun mayPlace(pose: Pose) = attempts.size < PER_MINUTE || pose.t - attempts.first() >= 60

    /** The finder needs the networks. In a room that stays unknown it runs less often. */
    private fun mayFind(pose: Pose, visible: Boolean): Boolean {
        if (!visible) return false
        val late = pose.t - begun > LONG
        val pause = if (late) RARELY else OFTEN
        return pose.t - tried >= pause || late && missing && turned(pose)
    }

    private fun turned(pose: Pose): Boolean {
        while (finds.isNotEmpty() && pose.t - finds.first() >= 60) finds.removeFirst()
        if (finds.size >= PER_MINUTE) return false
        val last = gaze ?: return true
        return angle(last, mv(pose.r, vec(.0, .0, -1.0))) >= NEW_DIRECTION
    }

    /** Looking away must not consume the next chance to see a station. */
    fun tryStation(pose: Pose, search: Recall): Boolean {
        if (search.result != null || !mayFind(pose, station(pose))) return false
        if (search.waiting && attempts.size == 1) return false
        tried = pose.t
        gaze = mv(pose.r, vec(.0, .0, -1.0))
        finds.addLast(pose.t)
        if (finds.size > PER_MINUTE) finds.removeFirst()
        return true
    }

    /** The search has begun, with or without a look at the walls. */
    fun began(now: Double) {
        if (begun.isNaN()) begun = now
    }

    /** False: enough looks at the room for this minute. Only the finder may run now. */
    fun attempted(pose: Pose): Boolean {
        began(pose.t)
        last = pose
        if (!mayPlace(pose)) return false
        attempts.addLast(pose.t)
        if (attempts.size > PER_MINUTE) attempts.removeFirst()
        return true
    }

    /**
     * The camera gave no usable picture. That was no look, but it must not repeat at once. False
     * after a few of them: the finder's session waits longer for a picture.
     */
    fun blank(pose: Pose): Boolean {
        attempts.removeLastOrNull()
        last = null
        retry = .0
        rest = pose.t + BLANK * (1 shl min(blanks, 4))
        return blanks++ < 2
    }

    /** The camera works. The head can have turned since the look was due. */
    fun saw(pose: Pose) {
        blanks = 0
        noticeMotion(pose)
        last = pose
    }

    /** One completed automatic look found no answer, with or without the finder. */
    fun missed() {
        // Even a motionless view can change when a light comes on.
        if (last != null) retry = (2 * retry).coerceIn(REPEAT, 60.0)
    }

    companion object {
        private const val REPEAT = 6.0
        const val PER_MINUTE = 8
        /** Degrees. */
        const val NEW_DIRECTION = 10
        /** Between two looks with the finder, s; and after [LONG] seconds without an answer. */
        const val OFTEN = 5.0
        const val RARELY = 20.0
        private const val LONG = 120.0
        private const val BLANK = 1.5
    }
}
