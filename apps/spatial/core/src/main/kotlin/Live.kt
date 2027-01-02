package io.github.haor.overlap.core

import kotlin.math.IEEErem
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sqrt

private const val DEG = PI / 180

fun angle(a: DoubleArray, b: DoubleArray) =
    acos((dot(a, b) / norm(a) / norm(b)).coerceIn(-1.0, 1.0)) / DEG

/** Evidence for the named housing relative to the other shell of the same generation. */
class Housing private constructor(val name: String, val logOdds: Double) {
    companion object {
        // One vote. The entire history is not more than that, so a fresh look can overrule even a
        // long series of correlated errors.
        internal val VOTE = ln(9.0)
        /** For the housing that is not the usual one: one vote is not enough. */
        internal val SURE = ln(15.0)

        fun read(name: String?, odds: Double?): Housing? {
            if (name.isNullOrBlank() || odds == null || !odds.isFinite() || abs(odds) > VOTE)
                return null
            return Housing(name, odds)
        }

        /**
         * Log odds for a shell. bodies: how much better it explains the size and the turn of the
         * stations. all: the same for everything. What is left are the outlines in single pictures.
         * With real pictures they prefer the shell with the step also for a station without one,
         * most of all while the head moves, and all pictures share this error. Together they are
         * one vote.
         */
        internal fun evidence(bodies: Double, all: Double) =
            bodies + (all - bodies).coerceIn(-VOTE, VOTE)

        /** evidence: for the [other] one. */
        internal fun choose(
            usual: String,
            other: String,
            evidence: Double,
            old: Housing?,
        ): Housing {
            val history =
                when (old?.name) {
                    usual -> -old.logOdds
                    other -> old.logOdds
                    else -> .0
                }
            val odds = evidence + history
            return if (odds > SURE) Housing(other, odds) else Housing(usual, -odds)
        }
    }

    internal fun bounded() = Housing(name, logOdds.coerceIn(-VOTE, VOTE))
}

/**
 * From the finder's detections to the place of the PC's stations in the headset's room, picture by
 * picture. spots() and drawn() may be called while another thread is in feed().
 */
class Live(
    rig: Rig,
    val layout: Layout,
    private val shapes: List<Shape>,
    net: Net,
    private val trust: Double = 2.0,
    swell: Double = .15,
    squint: Double = .75,
    thin: Double = 0.0,
    jitter: Double = 1.0,
    judge: Judge? = null,
    private val say: (String) -> Unit = {},
    /** It may have been filled before the list of the stations was known. */
    val sight: Sightings = Sightings(rig),
    /** The final lens trial has the network to itself. Start it while cutting the next pictures. */
    overlap: Boolean = false,
    /** The earlier measurement, if it still holds at this position in this world. */
    private val reference: ((DoubleArray) -> Standing?)? = null,
) {
    enum class Phase {
        LOOKING,
        UNSURE,
        ALIGNED,
    }

    /**
     * A placement of the listed stations. support: how well it explains what was seen; least: the
     * same for its weakest station; count: how many stations it explains.
     */
    class Way(
        val q: DoubleArray,
        val support: Double,
        val least: Double,
        val count: Int,
        val sights: List<Pair<Int, Spot>>,
    )

    class Result(
        val q: DoubleArray,
        val shape: Int,
        val cost: Double,
        val n: Int,
        val used: List<Pair<Int, Sight>>,
        val solution: Solution,
        val bad: Int,
        val blur: DoubleArray,
        /** The two outlines per used sight, before another fit changes the reading cache. */
        val obs: List<Obs>,
        // A later trial can replace the readings. Compare places in the fixed-size crops.
        // Once both outlines are clear, sharpness cannot tell a mirror from a station.
        internal val cropBlur: DoubleArray =
            DoubleArray(used.size) { maxOf(Judge.CLEAR, checkNotNull(used[it].second.read).blur) },
    ) {
        // The window also holds crops and outliers that could not support this answer.
        val seen = List(blur.size) { k -> used.count { it.first == k } }
    }

    private val outlines = Outlines(layout, shapes, net, trust, sight, overlap)
    val reads
        get() = outlines.reads

    private val base = rig
    /** The lens of the present answer, with the correction of this visit. */
    @Volatile
    var rig = base
        private set

    private val makeSolver = { lens: Rig -> Solver(lens, layout, swell, squint, thin, jitter) }
    private var solver = makeSolver(base)
    private var correction: EyeShift? = null

    /** Correction relative to the supplied rig. Save it only with a sound alignment. */
    val eyeShift: EyeShift?
        get() {
            val r = result ?: return null
            val bias = correction ?: return null
            val cov = r.solution.cov ?: return null
            return EyeShift(bias.x + r.q.last(), bias.y, sqrt(cov.last()), bias.roll, bias.scale)
        }

    private val memory
        get() = sight.places

    private val placements = Placements(layout, shapes)

    init {
        if (judge != null) sight.narrow(judge, shapes)
    }

    private var fresh = 0
    @Volatile
    var phase = Phase.LOOKING
        private set

    @Volatile
    var result: Result? = null
        private set

    // A new solve and its acceptance checks must start with the unadjusted fit.
    @Volatile
    private var fit: Result? = null
        set(value) {
            field = value
            eyeDifference = null
            singleEyes = false
            result =
                value?.run {
                    val adjusted = placed(this)
                    if (adjusted === q) this
                    else Result(adjusted, shape, cost, n, used, solution, bad, blur, obs, cropBlur)
                }
        }

    private fun placed(r: Result): DoubleArray {
        val q = r.solution.withGravity(layout)
        return if (odd(q)) r.q else q
    }

    val shape
        get() = result?.let { shapes[it.shape] }

    /** Cost of the next best assignment minus the cost of the chosen one. */
    var margin = 0.0
        private set

    /**
     * Placements that put the stations at the same places in another order. Below [PLAIN] of
     * [margin] the pictures cannot tell which one is right.
     */
    @Volatile
    var others: List<DoubleArray> = emptyList()
        private set

    /** Turn (deg) and shift (mm) between the answers from every other picture. */
    var halves = doubleArrayOf(Double.NaN, Double.NaN)
        private set

    private val window = List(layout.size) { ArrayList<Sight>() }
    /** Where the head was when the first pictures of each station were taken. */
    private val origin = arrayOfNulls<DoubleArray>(layout.size)
    private var lost = 0
    private var checked = 0.0
    private var again = 0.0
    private var sure = 0
    // Only keep coordinates. Keeping previous Results here would retain the camera crops.
    private val recent = ArrayList<List<DoubleArray>>()
    @Volatile
    internal var stable = 0
        private set
    private var checkedHousing = false
    private var tiltTrial = 0
    private var housingError: Accuracy? = null
    private var housing: Housing? = null
    private var eyeDifference: Accuracy? = null
    private var singleEyes = false
    val seen
        get() = result?.seen ?: List(layout.size) { 0 }

    val spotted
        get() = sight.spotted

    /** Time of the last picture in a completed solver update, including rejected pictures. */
    internal var solvedThrough = Double.NEGATIVE_INFINITY
        private set

    /** A solver can contradict a placement between guide ticks, even while Finish is pressed. */
    class Evidence internal constructor() {
        @Volatile
        var refuted = false
            internal set
    }

    internal var evidence = Evidence()
        private set
    private var lostOrder: DoubleArray? = null

    private fun refute() {
        evidence.refuted = true
        evidence = Evidence()
        lostOrder = null
        recent.clear()
        stable = 0
    }

    fun reset() {
        refute()
        sight.clear()
        solvedThrough = Double.NEGATIVE_INFINITY
        begin()
    }

    /** Forgets the answer, but not what was seen. */
    private fun begin() {
        outlines.fittedCentres = emptySet()
        checkedHousing = false
        tiltTrial = 0
        housingError = null
        housing = null
        recent.clear()
        stable = 0
        window.forEach { it.clear() }
        origin.fill(null)
        fit = null
        phase = Phase.LOOKING
        sure = 0
        again = 0.0
        margin = 0.0
        halves = doubleArrayOf(Double.NaN, Double.NaN)
        others = emptyList()
    }

    fun add(id: Int, pose: Pose, finds: List<Find>, cutter: Cutter) =
        feed(sight.spots(id, pose, finds, cutter))

    /** [beforeCheck] may show the updated fit, but cannot confirm it yet. */
    fun feed(new: List<Spot>, beforeCheck: (() -> Unit)? = null): Phase {
        // A sound answer has proved its correction with many pictures.
        sight.take(new, if (result == null) 8 else 3, lens = !sound)
        if ((result != null || lostOrder != null) && sight.eyeShift?.disagrees(correction) == true) {
            restart("the eye correction changed")
        }
        if (result != null && mistaken()) restart("a station is another thing")
        fresh += new.size
        val r = fit
        if (r == null) {
            // The judgement may be wrong in a bad light: after a while it is tried without it.
            // A user who still looks at the first station has not given the second one a chance.
            val firm = memory.filter { it.worth > 1.2 && !it.strange }.map { it.since }.sorted()
            val late = fresh >= 40 && firm.size >= 2 && memory.maxOf { it.last } - firm[1] > DARK
            if (fresh >= 5 && sight.groups >= 2 || late) {
                fresh = 0
                search()
            }
        } else if (new.isNotEmpty()) {
            follow(r, new, beforeCheck)
        }
        if (new.isNotEmpty()) {
            record(new)
            solvedThrough = maxOf(solvedThrough, new.maxOf { it.sight.pose.t })
        }
        return phase
    }

    /** How station k was seen itself. Null: only the list and the other station put it there. */
    internal fun evidence(q: DoubleArray, k: Int): String? {
        val p = stationPlace(q, layout, k)
        return sight.witnesses.firstOrNull { it.supports(p) }?.by
    }

    /** Movement can show later that a thing on the ray of a station is not one. */
    private fun mistaken(): Boolean {
        val q = result?.q ?: return false
        val things = memory.filter { it.strange }
        return things.isNotEmpty() &&
            window.indices.any { k ->
                val p = stationPlace(q, layout, k)
                window[k].isNotEmpty() &&
                    evidence(q, k) == null &&
                    things.any { t ->
                        val eye = t.spots.last().o
                        angle(sub(p, eye), sub(checkNotNull(t.crossing).at, eye)) < 3.5
                    }
            }
    }

    /** Five good updates within 4 mm of the current answer. */
    val steady
        get() = stable == REST && sound

    private fun record(new: List<Spot>) {
        val current = result
        if (current == null || !sound) {
            recent.clear()
            stable = 0
            return
        }
        // A discarded crop or a look elsewhere cannot confirm an unchanged fit.
        if (current.used.none { (_, s) -> new.any { it.sight === s } }) return
        // A changing disparity can mimic opposite range errors at the two stations.
        // Check the proposed correction before recording stability, not after publication.
        if (current.solution.driftSignal >= DRIFT || stable >= REST - 1) compareEyes(current)
        val position = places(checkNotNull(result).q)
        recent.add(position)
        if (recent.size > REST) recent.removeAt(0)
        stable =
            recent
                .takeLastWhile { previous ->
                    position.indices.all { norm(sub(position[it], previous[it])) < REST_DISTANCE }
                }
                .size
        if (stable == REST) confirmHousing()
    }

    /**
     * Early ranking sees at most four views of each station. Before publishing, give the other
     * housing of this generation the same full sweep. Reading copies keeps the active cache intact
     * if the alternative loses. No other station order is introduced here.
     */
    fun confirmHousing(): Boolean {
        val ok = checkHousing()
        if (ok) result?.let { compareEyes(it) }
        return ok
    }

    private fun otherHousing(current: Result, views: List<Pair<Int, Sight>>): Result? {
        val generation = shapes[current.shape].generation
        val choices =
            shapes.indices.filter { it != current.shape && shapes[it].generation == generation }
        if (choices.isEmpty()) return null
        return choices
            .mapNotNull { index ->
                val shots = views.map { (k, s) -> k to trial(s) }
                // The first outlines start at the other housing's pose. Read again at
                // the corrected pose and let refine remove outliers before comparing.
                val a = refine(current.q, shots, index, 3) ?: return@mapNotNull null
                if (vague(a) || odd(a.q) || !placements.same(a.q, current.q))
                    return@mapNotNull null
                if (
                    current.seen.indices.any { k ->
                        current.seen[k] >= MIN_VIEWS && a.seen[k] < MIN_VIEWS
                    }
                )
                    return@mapNotNull null
                a
            }
            .minByOrNull { score(it, false) }
    }

    // A leaning shell cannot reach the normal housing check. Give the other shell a
    // trial on the same sweep, then require it to earn confirmation in its own right.
    private fun checkTilt() {
        val current = fit ?: return
        if (checkedHousing || current.n < tiltTrial + MIN_VIEWS || !odd(current.q)) return
        if (missing(current, lost, stable).singleOrNull() != Need.TILT) return
        tiltTrial = current.n
        val other = otherHousing(current, currentViews()) ?: return
        if (score(other, false) >= score(current, false)) return
        fit = other
        compareHalves()
        recent.clear()
        stable = 0
    }

    private fun checkHousing(): Boolean {
        val current = fit ?: return false
        if (checkedHousing || !sound) return sound
        checkedHousing = true
        val views = currentViews()
        val best = otherHousing(current, views) ?: return true
        // The table begins with the usual housing of a generation.
        val (usual, rare) =
            if (current.shape < best.shape) current to best else best to current
        // score() normalises to eight views. Convert the full cost difference to
        // log odds. Compare only one pair of shells with the same station order.
        val all = (score(usual, false) - score(rare, false)) * min(current.n, best.n) / 16
        val bodies = (solver.bodies(usual.q) - solver.bodies(rare.q)) / 2
        val odds = Housing.evidence(bodies, all)
        val old = shapes[current.shape].name
        val otherName = shapes[best.shape].name
        val choice =
            Housing.choose(
                shapes[usual.shape].name,
                shapes[rare.shape].name,
                odds,
                sight.housingPrior,
            )
        var switched = false
        if (choice.name == otherName) {
            val originalHalves = halves
            fit = best
            compareHalves()
            if (sound) switched = true
            else {
                fit = current
                halves = originalHalves
            }
        }
        val head = current.used.maxBy { it.second.pose.t }.second.pose.p
        val a = placed(current)
        val b = placed(best)
        val first = Move(worldTurn(a), stationPlace(a, layout, 0))
        val other = Move(worldTurn(b), stationPlace(b, layout, 0))
        val by = other * first.back()
        val hand = norm(sub(by.at(head), head)) + ARM * norm(turnOf(by.r))
        val station = places(a).maxOf { norm(sub(by.at(it), it)) }
        val selected = if (switched) otherName else old
        // A rejected trial cannot vote. Even a successful fit contributes only once,
        // when the final room replaces the online room with the same entry prior.
        say(
            "housing: %s, was %s; log odds for %s %.1f, bodies %.1f of %.1f, %d crops"
                .format(selected, old, shapes[rare.shape].name, odds, bodies, all, views.size)
        )
        if (selected == choice.name) housing = choice.bounded()
        val confidence = if (selected == choice.name) choice.logOdds else -choice.logOdds
        val probability = 1 / (1 + exp(confidence))
        housingError = Accuracy(probability * station, probability * hand)
        if (switched) {
            // A different fit has to earn its own history of stable updates.
            recent.clear()
            stable = 0
            recheck()
        }
        return sound
    }

    // If both stations are in view together, the same disparity affects both
    // ranges. It cannot imitate the opposite errors of two separate sweeps.
    private fun separateSweeps(r: Result): Boolean {
        val times =
            r.used.groupBy({ it.first }, { it.second.pose.t }).values.filter {
                it.size >= MIN_VIEWS
            }
        if (times.size < 2) return false
        val centres = times.map { it.average() }
        val spread =
            times.map { t ->
                val mean = t.average()
                t.sumOf { (it - mean) * (it - mean) } / t.size
            }
        return centres.indices.any { i ->
            (0 until i).any { j ->
                val gap = centres[i] - centres[j]
                gap * gap > spread[i] + spread[j]
            }
        }
    }

    private fun meanEyes(q: DoubleArray, a: DoubleArray, b: DoubleArray): DoubleArray {
        // Keep disparity and outline corrections from the stereo fit.
        val middle = q.copyOf()
        for (i in 0 until 6 + 3 * layout.size) middle[i] = a[i] + .5 * (b[i] - a[i])
        middle[0] = a[0] + .5 * (b[0] - a[0]).IEEErem(2 * PI)
        return middle
    }

    private fun change(u: DoubleArray, v: DoubleArray, head: DoubleArray): Accuracy {
        fun room(q: DoubleArray) = Move(worldTurn(q), stationPlace(q, layout, 0))
        val x = room(u).back()
        val y = room(v).back()
        val turn = norm(turnOf(mm(x.r, transpose(y.r))))
        val hand = hypot(norm(sub(x.at(head), y.at(head))), HAND_DISTANCE * turn)
        val stations = places(u).zip(places(v)) { p, q -> norm(sub(p, q)) }
        return Accuracy(sqrt(stations.sumOf { it * it } / stations.size), hand)
    }

    private fun compareEyes(r: Result) {
        if (eyeDifference != null) return
        val frames = Frames(r.used)
        val obs = r.obs.mapIndexed { i, o -> o.of(frames.index(r.used[i / 2].second)) }
        val eyes =
            List(2) { e ->
                val a = solver.solve(r.solution.q, frames.poses, obs.filter { it.eye == e }, 5)
                if (a.cov == null || !a.cost.isFinite()) return
                a.withGravity(layout)
            }
        val a = eyes[0]
        val b = eyes[1]
        // The same head poses and shape are shared by both fits. Average the poses,
        // not their information. Leave disparity and outline corrections to stereo.
        val middle = meanEyes(r.q, a, b)
        val head = r.used.maxBy { it.second.pose.t }.second.pose.p
        val difference = change(middle, r.q, head)
        val between = change(a, b, head)
        val signal = r.solution.driftSignal
        singleEyes =
            signal >= DRIFT &&
                separateSweeps(r) &&
                between.handError < 2 * difference.handError &&
                eyes.all { !odd(it) && placements.same(it, r.q) } &&
                !odd(middle)
        if (singleEyes) {
            result =
                Result(
                    middle,
                    r.shape,
                    r.cost,
                    r.n,
                    r.used,
                    r.solution,
                    r.bad,
                    r.blur,
                    r.obs,
                    r.cropBlur,
                )
        }
        // In three modes, the expected noise energy is three. A weak signal leaves
        // the stereo fit in place. A strong one still has finite precision.
        val fraction = min(1.0, sqrt(if (singleEyes) 3 / signal else signal / DRIFT))
        val spread = if (singleEyes) .5 else .0
        eyeDifference =
            Accuracy(
                hypot(fraction * difference.stationError, spread * between.stationError),
                hypot(fraction * difference.handError, spread * between.handError),
            )
    }

    private fun places(q: DoubleArray) = List(layout.size) { stationPlace(q, layout, it) }

    private fun search() {
        val begun = System.nanoTime()
        val before = longArrayOf(reads.toLong(), outlines.cutting, outlines.asking)
        find()
        if (phase == Phase.LOOKING) return
        say(
            "%s after %.0f ms: %d readings, small pictures %.0f ms, network %.0f ms"
                .format(
                    phase,
                    (System.nanoTime() - begun) / 1e6,
                    reads - before[0],
                    (outlines.cutting - before[1]) / 1e6,
                    (outlines.asking - before[2]) / 1e6,
                )
        )
    }

    private fun Way.views(k: Int) =
        sights.mapNotNull { (station, spot) ->
            spot.sight.takeIf { station == k && it.eyes.isNotEmpty() }
        }

    private fun Way.sample(copy: Boolean = false) =
        window.indices.flatMap { k -> spread(views(k), 4).map { k to if (copy) trial(it) else it } }

    /**
     * The first and the last view of a look are often taken while the head turns to the station or
     * away from it. They are two of the four samples, and two blurred ones hide a clear station.
     * Null: a look without them would be the same.
     */
    private fun Way.calmSample(): List<Pair<Int, Sight>>? {
        val calm =
            window.indices.flatMap { k ->
                val all = views(k)
                val still = all.filter { norm(it.pose.w) < .5 }
                spread(if (still.size >= 4) still else all, 4).map { k to it }
            }
        return calm.takeIf { it != sample() }
    }

    private class Candidate(val score: Double, val fit: Result, val way: Way)

    // If there is no fit, a clear but tilted solution still speaks against the list.
    private var rejectedTilt = false

    private fun rank(c: List<Way>): List<Candidate> {
        // The shape that most looks have voted for goes first.
        val votes = memory.filter { !it.wrong }.flatMap { it.shapes }
        val order =
            shapes.indices.sortedByDescending { s -> votes.count { it.name == shapes[s].name } }
        val fitted = ArrayList<Pair<Result, Way>>()
        fun compare(w: Way, pick: List<Pair<Int, Sight>>) {
            // A wrong shape bends the directions, so each one gets its chance before anything is
            // called odd. The two shells of a 2.0 often differ by less than one, and the right one
            // is nearly always ahead: the votes of single looks are the weaker sign.
            var best = refine(w.q, pick, order[0], 6) ?: return
            for (s in order.drop(1)) refine(w.q, pick, s, 5)?.let {
                val lead =
                    if (shapes[it.shape].generation == shapes[best.shape].generation) 0 else 1
                if (badness(it) < badness(best) - lead) best = it
            }
            if (vague(best)) return
            if (odd(best.q, 1.7)) rejectedTilt = true else fitted += best to w
        }
        for (w in c) compare(w, w.sample())
        if (fitted.isEmpty() && !rejectedTilt)
            for (w in c) w.calmSample()?.let { compare(w, it) }
        // Only the refined, visible centres can establish that these are different places.
        val apart =
            fitted.any { (a, _) ->
                !placements.alike(
                    a.q,
                    fitted.first().first.q,
                    a.seen.indices.filter { a.seen[it] > 0 },
                )
            }
        val tries =
            fitted.mapTo(ArrayList()) { (fit, way) -> Candidate(score(fit, apart), fit, way) }
        if (apart) removeImages(tries)
        tries.sortBy { it.score }
        say(
            "ways: " +
                tries.joinToString {
                    "%.0f (%d sights, blur %s)"
                        .format(
                            it.score,
                            it.fit.n,
                            it.fit.blur.joinToString("/") { b -> "%.2f".format(b) },
                        )
                }
        )
        return tries
    }

    private fun find() {
        rejectedTilt = false
        val c = placements.candidates(memory)
        if (c.isEmpty()) {
            phase = Phase.LOOKING
            return
        }
        correction = sight.eyeShift
        rig = correction?.applyTo(base) ?: base
        solver = makeSolver(rig)
        val tries = rank(c)
        if (tries.isEmpty()) return
        val winner = tries.first()
        // With one way only the other order of the stations was never seen as possible.
        margin = if (tries.size > 1) tries[1].score - winner.score else 99.0
        val best = winner.fit
        rejectedTilt = odd(best.q, 1.3)
        val visible = winner.way.sights.map { it.first }.distinct()
        val close = tries.drop(1).filter { it.score - winner.score < PLAIN }
        // Other places need more pictures. For the same places in another order there are no better
        // ones: in a room that looks the same after a half turn only a step of the user tells.
        if (
            close.size >= MAX_ORDERS ||
                close.any { !placements.alike(best.q, it.fit.q, visible) } ||
                close.isNotEmpty() && best.n < 8 ||
                rejectedTilt
        ) {
            phase = Phase.UNSURE
            return
        }
        others =
            tries.drop(1).map { placed(it.fit) }.filter { placements.alike(best.q, it, visible) }
        window.forEach { it.clear() }
        for (k in window.indices) {
            val views = winner.way.views(k).sortedBy { it.pose.t }
            val w = window[k]
            val station = stationPlace(best.q, layout, k)
            if (views.size > KEEP - 2 && sweepEnds(views, station) != null) {
                w += views
                while (w.size > KEEP - 2) trimViews(w, station)
            } else w += spread(views, KEEP - 2)
        }
        val views = currentViews()
        val full = refine(best.q, views, best.shape, 3)
        fit =
            when {
                full == null -> best
                !vague(full) -> full
                margin < PLAIN || visible.size < 3 -> best
                // The four samples can favour the wrong shell. A vague full sweep would
                // otherwise prevent confirmHousing from ever testing the other one.
                else ->
                    shapes.indices.firstNotNullOfOrNull { index ->
                        if (
                            index == best.shape ||
                                shapes[index].generation != shapes[best.shape].generation
                        )
                            return@firstNotNullOfOrNull null
                        refine(best.q, views, index, 3)?.takeIf {
                            !vague(it) && placements.same(it.q, best.q)
                        }
                    } ?: refitCentres(best, full, views) ?: best
            }
        // After a loss of outlines, a new search can settle on a different pair or order.
        lostOrder?.let { if (!placements.same(it, checkNotNull(fit).q)) refute() }
        lostOrder = null
        lost = 0
        phase = Phase.ALIGNED
        compareHalves()
    }

    // A repeatable finder bias can put a triangulated centre off the outline in every crop.
    // Only a clear fit in an unambiguous order can supply a replacement centre.
    private fun refitCentres(
        best: Result,
        full: Result,
        views: List<Pair<Int, Sight>>,
        following: Boolean = false,
    ): Result? {
        if (margin < PLAIN || !full.cost.isFinite()) return null
        val centres = outlines.cropPoses(best.q, Frames(views).requests(views), renew = !following)
        val blurred = centres.keys.filter { full.blur[it] >= VAGUE && best.blur[it] < VAGUE }
        if (blurred.isEmpty()) return null
        val previous = outlines.fittedCentres
        outlines.fittedCentres = previous + blurred
        // Refresh every displaced crop together. Keep the live fit and its unchanged readings.
        val next =
            if (following) updateFit(best, views, most = views.size)
            else refine(best.q, views, best.shape, 3)
        if (
            next != null &&
                !vague(next) &&
                placements.same(next.q, best.q) &&
                // Recover the sampled outline. Only two stations need a full set of views.
                blurred.all { next.seen[it] >= best.seen[it] }
        )
            return next
        outlines.fittedCentres = previous
        return null
    }

    /** Where no station is, everything fits, but nothing is clear. */
    private fun vague(r: Result) = !r.cost.isFinite() || r.used.any { !(r.blur[it.first] < VAGUE) }

    /** Several views of one station do not determine a placement. */
    private fun paired(sights: List<Pair<Int, Sight>>) =
        sights.any { it.first != sights.first().first }

    private fun spread(s: List<Sight>, n: Int): List<Sight> =
        if (s.size <= n) s else List(n) { s[it * (s.size - 1) / (n - 1)] }

    /**
     * How unsure the network is about the outlines of each station: median spread in px of the
     * picture. It gives no clear line where no station is.
     */
    private fun blur(o: List<Obs>) =
        DoubleArray(layout.size) { k ->
            o.filter { it.k == k }
                .let { l ->
                    if (l.isEmpty()) Double.NaN
                    else
                        median(DoubleArray(l.size) { i -> median(l[i].s) }) /
                            (trust * sqrt(DOTS / 12.0))
                }
        }

    /** Two stations can share a picture. Dropping one sight must not renumber later poses. */
    private class Frames(sights: List<Pair<Int, Sight>>) {
        private val indices = HashMap<Int, Int>()
        val poses = ArrayList<Pose>()

        init {
            for ((_, s) in sights) indices.getOrPut(s.id) {
                poses.add(s.pose)
                poses.lastIndex
            }
        }

        fun index(s: Sight) = indices.getValue(s.id)

        fun requests(sights: List<Pair<Int, Sight>>) =
            sights.map { (k, s) -> Outlines.Wish(s, index(s), k) }
    }

    /** Reads and solves in turn. A sighting that fits much worse than the others is left out. */
    fun refine(q0: DoubleArray, sights: List<Pair<Int, Sight>>, shape: Int, rounds: Int): Result? {
        // Keep the whole room pose. Levelling it about the first station can move the
        // other outlines out of reach. Refit the bodies and lens for this set of views.
        var q = q0.copyOf().also { it.fill(0.0, 6) }
        val frames = Frames(sights)
        var use = sights
        var d: DoubleArray? = null
        var last: Solution? = null
        var bad = 0
        var seen = listOf<Obs>()
        for (round in 0 until rounds) {
            val obs = ArrayList<Obs>()
            val who = ArrayList<Pair<Int, Sight>>()
            val got = outlines.read(rig, frames.requests(use), shape, q, d, true)
            for ((i, u) in use.withIndex()) got[i]?.let {
                obs += it
                who += u
            }
            if (!paired(who)) return null
            use = who
            seen = obs
            val previous = q
            val a = solver.solve(q, frames.poses, obs, 6, d)
            q = a.q
            d = a.d
            last = a
            if (round >= 1 && window.indices.none { outlines.moved(previous, q, it) }) break
            val n = who.size
            if (round >= 1 && round + 1 < rounds && n > 4) {
                val each = DoubleArray(n) { a.each[2 * it] + a.each[2 * it + 1] }
                val limit = 4 * median(each) + 40
                val good = who.filterIndexed { i, _ -> each[i] <= limit }
                if (good.size >= 3) {
                    bad += n - good.size
                    use = good
                }
            }
        }
        return Result(q, shape, last!!.cost, use.size, use, last, bad, blur(seen), seen)
    }

    private fun currentViews() = window.flatMapIndexed { k, w -> w.map { k to it } }

    private fun follow(r: Result, new: List<Spot>, beforeCheck: (() -> Unit)?) {
        var grew = false
        // One detection has one outline and one cache. Two stations may lie on the same ray.
        val places = places(r.q)
        if (closer(places, new.last().sight.pose)) {
            sight.clear()
            restart("the user came closer to the stations")
            return
        }
        val byStation = new.filter { it.sight.eyes.isNotEmpty() }.groupBy { it.nearest(places) }
        val excluded = sight.outlier(places, r.seen, margin)
        for (k in 0 until layout.size) {
            if (k == excluded) {
                if (window[k].isNotEmpty()) {
                    window[k].clear()
                    grew = true
                }
                continue
            }
            val shots = byStation[k] ?: continue
            val w = window[k]
            // A fit can take seconds. Keep spaced views across the queue, not just its best one.
            for (frame in shots.groupBy { it.sight.id }.values) {
                val s = frame.maxBy { it.score }.sight
                if (w.isNotEmpty() && s.pose.t - w.last().pose.t < .2) continue
                w += s
                grew = true
                if (w.size > KEEP) trimViews(w, places[k])
            }
        }
        // A turn away from a mirror can reveal the real pair without updating either
        // station of the old fit. Give those views the same chance as in the first search.
        val elsewhere =
            byStation.containsKey(null) &&
                sight.groups > window.count { it.isNotEmpty() } &&
                fresh >= 5
        if (!grew) {
            if (elsewhere) recheck(placesOnly = true)
            return
        }
        val all = currentViews()
        val update = updateFit(r, all)
        // A new intersection can take over the crops long after the first search.
        val next =
            when {
                update == null -> null
                !vague(update) -> update
                lost == 0 && sound -> refitCentres(r, update, all, following = true)
                else -> null
            }
        if (next == null) {
            // The outlines were lost. One bad picture does that, but it does not stay so.
            if (++lost > 4) restart("the outlines are lost", keepOrder = true)
            return
        }
        lost = 0
        fit = next
        checkTilt()
        val now = new.last().sight.pose.t
        if (now - checked > 1.5) {
            checked = now
            beforeCheck?.invoke()
            compareHalves()
            if (now >= again) {
                recheck()
                again = now + if (sure >= 4) 15 else 3
                return
            }
        }
        if (elsewhere) recheck(placesOnly = true)
    }

    /**
     * The user has gone to a much better place and has stopped there. An answer that began at the
     * old place, with its pictures, would hold the better ones back.
     */
    private fun closer(places: List<DoubleArray>, now: Pose): Boolean {
        for (k in window.indices) if (origin[k] == null && window[k].isNotEmpty()) {
            val eyes = window[k].map { it.pose.p }
            origin[k] = DoubleArray(3) { i -> median(DoubleArray(eyes.size) { eyes[it][i] }) }
        }
        val seen = places.indices.filter { origin[it] != null }
        return seen.size >= 2 &&
            norm(now.v) < STANDS &&
            seen.all { k ->
                val before = norm(sub(places[k], origin[k]!!))
                val after = norm(sub(places[k], now.p))
                after < NEARER * before && before - after > LESS
            }
    }

    /** One more round from the present answer, with small turns kept. */
    private fun updateFit(r: Result, all: List<Pair<Int, Sight>>, most: Int = 5): Result? {
        val frames = Frames(all)
        val obs = ArrayList<Obs>()
        val who = ArrayList<Pair<Int, Sight>>()
        val got = outlines.read(rig, frames.requests(all), r.shape, r.q, null, false, most)
        for ((i, u) in all.withIndex()) got[i]?.let {
            obs += it
            who += u
        }
        if (!paired(who)) return null
        val a = solver.solve(r.q, frames.poses, obs, 5)
        val each = DoubleArray(who.size) { a.each[2 * it] + a.each[2 * it + 1] }
        val limit = 4 * median(each) + 40
        val bad = who.indices.filter { each[it] > limit }
        if (bad.isEmpty() || who.size - bad.size < 3)
            return Result(a.q, r.shape, a.cost, who.size, who, a, 0, blur(obs), obs)
        val kept = who.filterIndexed { i, _ -> i !in bad }
        if (!paired(kept)) return null
        val good = obs.filterIndexed { i, _ -> i / 2 !in bad }
        val b = solver.solve(a.q, frames.poses, good, 4)
        return Result(b.q, r.shape, b.cost, kept.size, kept, b, bad.size, blur(good), good)
    }

    /** Two answers from half of the pictures each. */
    private fun compareHalves() {
        val r = fit ?: return
        halves = doubleArrayOf(Double.NaN, Double.NaN)
        val byStation = r.used.groupBy { it.first }.values
        val h = List(2) { m -> byStation.flatMap { l -> l.filterIndexed { i, _ -> i % 2 == m } } }
        if (h.all(::paired)) {
            val a =
                h.map { x ->
                    val frames = Frames(x)
                    val obs =
                        outlines
                            .read(rig, frames.requests(x), r.shape, r.q, null, false, 5)
                            .filterNotNull()
                            .flatten()
                    if (obs.map { it.k }.distinct().size < 2) return
                    solver.solve(r.q, frames.poses, obs, 5).q
                }
            val m =
                a.map { q ->
                    places(q).let { p -> mul(p.reduce { u, v -> add(u, v) }, 1.0 / p.size) }
                }
            halves =
                doubleArrayOf(
                    abs(wrapDegrees((a[0][0] - a[1][0]) / DEG)),
                    1e3 * norm(sub(m[0], m[1])),
                )
        }
    }

    /**
     * How badly the pictures fit an answer, for each sighting: the cost plus the price of being
     * unsure. Without the second part a place with nothing to see would win, because everything
     * fits a vague outline.
     */
    private fun badness(r: Result, blur: DoubleArray = r.blur) =
        r.cost / r.n +
            2 *
                (2 * DOTS / (trust * trust * DOTS / 12.0)) *
                blur.filter { !it.isNaN() }.map { ln(it) }.average()

    // For different places compare uncertainty in the network's fixed-size crops.
    // In camera pixels an equally clear reflection would win just by being farther away.
    private fun score(r: Result, apart: Boolean) =
        8 * (if (apart) badness(r, r.cropBlur) else r.cost / r.n) + if (r.n < 6) 40 else 0

    /**
     * Reflection carries the centroid to its image. Their perpendicular bisector is the only
     * possible mirror plane. Every centre must reflect across it, and the cameras and the real
     * stations must all be on the same side. A partial list is ambiguous.
     */
    private fun reflected(image: Result, real: Result): Boolean {
        if (image.seen.any { it < 2 } || real.seen.any { it < 2 }) return false
        // A trial copies a sight but shares its two crops. One detection cannot be both.
        if (image.used.any { (_, s) -> real.used.any { it.second.eyes === s.eyes } }) return false
        val virtual = places(image.q)
        val actual = places(real.q)
        fun centre(p: List<DoubleArray>) = mul(p.reduce { a, b -> add(a, b) }, 1.0 / p.size)
        val a = centre(actual)
        val b = centre(virtual)
        val delta = sub(a, b)
        val tolerance = 2 * MAX_SD
        if (norm(delta) <= 2 * tolerance) return false
        val axis = unit(delta)
        val middle = mul(add(a, b), .5)
        fun side(p: DoubleArray) = dot(axis, sub(p, middle))
        // The small ranking sample can miss a step across the proposed plane.
        if (
            actual.any { side(it) <= tolerance } ||
                memory.any { p -> p.spots.any { side(it.sight.pose.p) <= tolerance } } ||
                real.used.any { side(it.second.pose.p) <= tolerance } ||
                image.used.any { side(it.second.pose.p) <= tolerance }
        )
            return false
        val left = actual.toMutableList()
        for (p in virtual) {
            val height = side(p)
            if (height >= -tolerance) return false
            val body = add(p, axis, -2 * height)
            val match = left.singleOrNull { norm(sub(it, body)) < tolerance } ?: return false
            left.remove(match)
        }
        return true
    }

    // A mixed pair can have the listed spacing too. Exclude the same detections from
    // every order, even if that order assigns the image to a different station.
    private fun removeImages(tries: MutableList<Candidate>, current: Result? = null) {
        val images = HashSet<Spot>()
        for (c in tries) {
            if (
                (current != null && reflected(c.fit, current)) ||
                    tries.any { it !== c && reflected(c.fit, it.fit) }
            )
                c.way.sights.mapTo(images) { it.second }
        }
        if (images.isNotEmpty()) tries.removeAll { c -> c.way.sights.any { it.second in images } }
    }

    /** Share the pictures, but do not overwrite the current order's cached readings. */
    private fun trial(s: Sight) = Sight(s.id, s.pose, s.eyes, s.score)

    /** An error in coarse range can make the same two directions suggest another pair. */
    private fun rival(w: Way, r: Result): Candidate? {
        val known = places(r.q).filterIndexed { k, _ -> r.seen[k] > 0 }
        val outside = w.sights.filter { it.second.nearest(known) == null }
        if (outside.size < 2) return null
        val a = refine(w.q, w.sample(copy = true), r.shape, 6) ?: return null
        if (vague(a) || odd(a.q)) return null
        // The refined centre must be new, and supported by at least two of those views.
        val different =
            a.seen.indices.any { k ->
                !placements.alike(a.q, r.q, listOf(k)) &&
                    a.used.count { (i, s) ->
                        i == k && outside.any { (j, p) -> j == k && p.sight.id == s.id }
                    } >= 2
            }
        return if (different) Candidate(score(a, apart = true), a, w) else null
    }

    /**
     * Later pictures may show that the places were wrong, or that the stations are the other way
     * round.
     */
    private fun recheck(placesOnly: Boolean = false) {
        val r = fit ?: return
        fresh = 0
        val c = placements.candidates(memory)
        val mine = c.firstOrNull { placements.same(it.q, r.q) }
        val visible = window.indices.filter { window[it].isNotEmpty() }
        // A new station in the rival still counts against the old answer.
        val (orders, rivals) =
            c.partition {
                placements.alike(r.q, it.q, visible) &&
                    placements.alike(it.q, r.q, it.sights.map { s -> s.first }.distinct())
            }
        val alternatives = rivals.mapNotNullTo(ArrayList()) { rival(it, r) }
        if (alternatives.isNotEmpty()) {
            removeImages(alternatives, r)
            val current = score(r, apart = true)
            val count = window.count { it.size >= 2 }
            if (
                alternatives.any { candidate ->
                    say("rival places: score %.1f against %.1f".format(candidate.score, current))
                    (mine == null && candidate.fit.seen.count { it >= 2 } > count) ||
                        reflected(r, candidate.fit) ||
                        candidate.score < current + PLAIN
                }
            ) {
                restart("another pair of places also fits")
                search()
                return
            }
        }
        // If the finder now suggests only other places, it has no evidence about this order.
        if (placesOnly || orders.isEmpty()) return
        val swaps = orders.filterNot { placements.same(it.q, r.q) }
        if (swaps.isEmpty()) {
            sure++
            others = emptyList()
            margin = 99.0
            return
        }
        val pick = window.indices.flatMap { k -> spread(window[k], 5).map { k to trial(it) } }
        val a = refine(r.q, pick, r.shape, 4)?.takeUnless(::vague) ?: return
        val current = places(r.q)
        val tries =
            swaps
                .mapNotNull { w ->
                    val other = places(w.q)
                    val map = current.map { p -> other.indices.minBy { norm(sub(other[it], p)) } }
                    if (visible.map { map[it] }.distinct().size < visible.size)
                        return@mapNotNull null
                    refine(w.q, pick.map { map[it.first] to it.second }, r.shape, 4)
                        ?.takeIf { !vague(it) && !odd(it.q, 1.7) }
                        ?.let { map to it }
                }
                .sortedBy { it.second.cost / it.second.n }
        if (tries.size >= MAX_ORDERS) {
            val costs = (tries.map { it.second.cost / it.second.n } + a.cost / a.n).sorted()
            if ((costs[MAX_ORDERS] - costs.first()) * 8 < PLAIN) {
                restart("too many orders to send to the PC")
                return
            }
        }
        others = tries.map { placed(it.second) }
        if (tries.isEmpty()) {
            margin = 99.0
            return
        }
        val (map, b) = tries.first()
        margin = (b.cost / b.n - a.cost / a.n) * 8
        if (margin > PLAIN) sure++ else sure = 0
        // A tie cannot save an order whose tilt already prevents confirmation.
        if ((margin < -PLAIN || margin < 0 && odd(r.q)) && !odd(b.q)) {
            refute()
            say("the stations are the other way round, by %.0f".format(-margin))
            val old = window.map { it.toList() }
            outlines.fittedCentres = emptySet()
            window.forEach { it.clear() }
            for (k in old.indices) window[map[k]] += old[k]
            fit = refine(b.q, currentViews(), r.shape, 4)?.takeUnless(::vague) ?: b
            // The old winner may be far behind two nearly equal new orders.
            val rest = (tries.drop(1).map { it.second } + a).sortedBy { it.cost / it.n }
            val next = rest.first()
            margin = (next.cost / next.n - b.cost / b.n) * 8
            others = rest.map(::placed)
            compareHalves()
        }
    }

    /** Enough pictures from both stations, and both halves of the pictures agree. */
    val sound: Boolean
        get() = fit?.let { missing(it, lost, stable).isEmpty() } == true

    /**
     * Outline of station k as this picture's left eye should show it, x and y in the source
     * picture.
     */
    fun drawn(pose: Pose, k: Int): FloatArray? {
        val r = result ?: return null
        val p = stationPlace(r.q, layout, k)
        val c = rig.camera(pose, 0, null, 0, rig.lateAt(pose, 0, null, 0, p))
        val o = outline(rig, c, 0, stationTurn(r.q, layout, k), p, shapes[r.shape]) ?: return null
        return FloatArray(o.at.size) {
            (if (it % 2 == 0) o.at[it] else o.at[it] / rig.image.stretch).toFloat()
        }
    }

    /** Begins anew with what was seen so far. */
    private fun restart(why: String, keepOrder: Boolean = false) {
        if (keepOrder) lostOrder = fit?.q else refute()
        say("$why: start again")
        begin()
        fresh = 5
    }

    /**
     * An answer from what was seen before the list was known, without a new picture. True when it
     * is as good as one with the cameras open.
     */
    fun settle(): Boolean = settleViews() && sound

    private fun settleViews(): Boolean {
        if (result == null) {
            sight.lookBack()
            search()
            solvedThrough = spotted.maxOfOrNull { it.last } ?: solvedThrough
        }
        for (go in 0..2) {
            val r = fit ?: return false
            val all = currentViews()
            fit = updateFit(r, all)?.takeUnless(::vague) ?: return false
            compareHalves()
            checkTilt()
            if (go == 0) recheck()
        }
        return true
    }

    /** A closed sweep cannot collect more pictures. Only a late list gets this decision. */
    fun settleLate(): LateAnswer {
        val complete = settleViews()
        if (complete && sound && confirmHousing())
            return LateAnswer.Ready(surveyProgress(this, true, late = true))
        val r = fit
        if (r == null && rejectedTilt) return LateAnswer.ListMismatch
        val needs = r?.let { missing(it, lost, stable) }.orEmpty()
        return judgeLate(r.takeIf { complete }, needs)
    }

    /** Only after the measurement. This fit cannot change the answer. */
    fun cameraReport() =
        result?.let { cameraTiming(base, layout, it) } ?: "camera fit unknown: no paired solution"

    /** The numbers behind the answer, one line for all and one for each station. */
    fun report(): List<String> {
        val r =
            result
                ?: return listOf(
                    "$phase, " + spotted.take(4).joinToString { "%.1f".format(it.worth) }
                )
        val body = 6 + 3 * layout.size
        val checks = ArrayList<String>()
        val waits = missing(r, lost, stable, checks)
        fun deg(i: Int) = "%.2f".format(r.q[i] / DEG)
        return listOf(
            "cost %.0f with %d readings, %d left out; margin %.0f to %d others; halves %.2f deg %.1f mm; tilt %s %s deg; squint %.2f px; shape %d"
                .format(
                    r.cost,
                    r.n,
                    r.bad,
                    margin,
                    others.size,
                    halves[0],
                    halves[1],
                    deg(1),
                    deg(2),
                    r.q.last(),
                    r.shape,
                ) + waits.let { if (it.isEmpty()) "" else "; waits for ${it.joinToString { need -> need.label }}" }
        ) +
            listOfNotNull(
                eyeShift?.let {
                    "right eye %.2f %.2f px, roll %.2f deg, horizontal sd %.2f px (fit only), scale %+.2f%%"
                        .format(it.x, it.y, it.roll / DEG, it.sd, it.scale * 100)
                }
            ) +
            List(layout.size) { k ->
                val at = stationPlace(r.q, layout, k)
                val far = r.used.filter { it.first == k }.map { norm(sub(at, it.second.pose.p)) }
                "station %d: %d pictures from %.2f to %.2f m, side %.2f m, blur %.2f px, fat %.2f px, turns %s %s %s deg"
                    .format(
                        k + 1,
                        r.seen[k],
                        far.minOrNull() ?: Double.NaN,
                        far.maxOrNull() ?: Double.NaN,
                        side(k),
                        r.blur[k],
                        r.q[body + k],
                        deg(6 + 3 * k),
                        deg(7 + 3 * k),
                        deg(8 + 3 * k),
                    )
            } +
            checks
    }

    /** How far the eye has moved across the line of sight to station k, m. */
    fun side(k: Int): Double {
        val r = result ?: return 0.0
        return side(
            stationPlace(r.q, layout, k),
            r.used.filter { it.first == k }.map { it.second.pose.p },
        )
    }

    fun place(k: Int): DoubleArray? = result?.let { stationPlace(it.q, layout, k) }

    private var checkedAnswer: DoubleArray? = null
    private var disagreement = .0

    // Alternating pictures share slow changes in exposure, viewpoint and disparity. Check the
    // first and last half of each sweep separately. Use the existing readings, never the network.
    private fun timeDifference(r: Result, head: DoubleArray): Double {
        if (checkedAnswer === r.q) return disagreement
        val groups =
            r.used.indices.groupBy { r.used[it].first }.values.filter { it.size >= MIN_VIEWS }
        if (groups.size < 2) return .0
        val half =
            List(2) { m ->
                val ids =
                    groups.flatMap { g ->
                        val sorted = g.sortedBy { r.used[it].second.pose.t }
                        if (m == 0) sorted.take(g.size / 2) else sorted.takeLast(g.size / 2)
                    }
                val poses = ids.map { r.used[it].second.pose }
                val obs =
                    ids.flatMapIndexed { f, i ->
                        listOf(r.obs[2 * i].of(f), r.obs[2 * i + 1].of(f))
                    }
                // Audit the estimator that produced the answer. Stereo depth can
                // disagree between halves even when both single-eye fits are stable.
                val q =
                    if (singleEyes) {
                        fun eye(e: Int) =
                            solver
                                .solve(r.q, poses, obs.filter { it.eye == e }, 5)
                                .withGravity(layout)
                        meanEyes(r.q, eye(0), eye(1))
                    } else solver.solve(r.q, poses, obs, 5).withGravity(layout)
                Move(worldTurn(q), stationPlace(q, layout, 0)).back()
            }
        val at = norm(sub(half[0].at(head), half[1].at(head)))
        val angle = norm(turnOf(mm(half[0].r, transpose(half[1].r))))
        // Half the difference estimates the standard error of the mean of two halves.
        disagreement = .5 * hypot(at, HAND_DISTANCE * angle)
        checkedAnswer = r.q
        return disagreement
    }

    private var riskAt: DoubleArray? = null
    private var riskLens: SelfCal.Estimate? = null
    private var risk: Accuracy? = null

    /** A verified refinement smaller than one stable update can wait for the closed survey. */
    internal fun canDefer(estimate: SelfCal.Estimate): Boolean {
        val r = result ?: return false
        if (phase != Phase.ALIGNED || margin < PLAIN || !sound) return false
        val head = r.used.maxBy { it.second.pose.t }.second.pose.p
        val delta = lensChange(r, head, estimate) ?: return false
        return maxOf(delta.handError, delta.stationError) < REST_DISTANCE
    }

    // Compare *the same outlines* under the proposed and the retained camera.
    // A WAIT estimate is never published, even as a side effect of checking risk.
    private fun lensChange(r: Result, head: DoubleArray, alternative: SelfCal.Estimate): Accuracy? {
        if (r.q === riskAt && riskLens === alternative) return risk
        val lens = alternative.rig
        val frames = Frames(r.used)
        val obs =
            r.obs.mapIndexed { i, o ->
                val f = frames.index(r.used[i / 2].second)
                val u = o.s.indices.sumOf { o.t[it * 2] } / o.s.size
                val v = o.s.indices.sumOf { o.t[it * 2 + 1] } / o.s.size
                Obs(f, o.eye, o.k, o.y, o.t, o.n, o.s, lens.late(u, v, o.eye))
            }
        val trial = makeSolver(lens).solve(r.solution.q, frames.poses, obs, 5)
        riskAt = r.q
        riskLens = alternative
        risk =
            if (trial.cov != null && trial.cost.isFinite())
                change(r.q, trial.withGravity(layout), head)
            else null
        return risk
    }

    private fun opticalRisk(r: Result, head: DoubleArray, distance: Double): Accuracy {
        val other = sight.alternative
        val fit = other ?: sight.calibration
        fun unknown(): Accuracy {
            val prior = P80 * SelfCal.designSpread(distance, rig.reference().n[0])
            return Accuracy(prior, prior)
        }
        // A pending sweep stores the disputed flag but not the failed calibration attempt.
        if (sight.unverified && other == null && fit?.verified == true) return unknown()
        if (fit == null) return if (sight.unverified) unknown() else Accuracy(.0, .0)
        if (!fit.supported) {
            val design = unknown()
            // Poor background matches do not measure the change in the cameras. An independent
            // placement can bound the effect at the hand, even when it cannot certify a lens.
            if (
                !sight.seasoned ||
                    sight.calibration?.verified != true ||
                    !fit.translated ||
                    !steady ||
                    margin < PLAIN
            )
                return design
            val old = reference?.invoke(head) ?: return design
            if (
                !old.seasoned ||
                    old.shape != shape?.name ||
                    old.places.size != layout.size ||
                    !old.seen.containsAll(r.seen.indices.filter { r.seen[it] >= MIN_VIEWS })
            )
                return design
            val turn = worldTurn(r.q)
            val now =
                layout.stations.mapIndexed { k, s ->
                    Move(mm(turn, s.r), stationPlace(r.q, layout, k))
                }
            val by = settle(old.places, now)
            // The errors can be correlated. Charge the full change at arm's length and
            // any list correction a rigid motion cannot explain, on top of the old spread.
            val bound =
                old.sd +
                    norm(sub(by.at(head), head)) +
                    ARM * norm(turnOf(by.r)) +
                    miss(old.places, now)
            return Accuracy(design.stationError, min(design.handError, P80 * bound))
        }
        // No independent translation: a fractional baseline error scales depth.
        val scale = if (fit.translated) .0 else distance * fit.sd[27] / norm(fit.rig.offset)
        val station = hypot(fit.atRange(distance), scale)
        val hand = hypot(fit.atRange(HAND_DISTANCE), scale)
        if (other == null) return Accuracy(P80 * station, P80 * hand)
        if (!steady && !checkedHousing) return unknown()
        val delta = lensChange(r, head, other) ?: return unknown()
        return Accuracy(
            P80 * hypot(station, delta.stationError),
            P80 * hypot(hand, delta.handError),
        )
    }

    private fun accuracy(r: Result, head: DoubleArray): Accuracy? {
        val fixed = r.solution.accuracy(layout, head) ?: return null
        val distance =
            r.used.map { (k, _) -> norm(sub(head, stationPlace(r.q, layout, k))) }.average()
        val optics = opticalRisk(r, head, distance)
        // A varying horizontal disparity has range leverage z²/(f B). Side motion provides
        // a second baseline when the optical one changes. The Legendre modes are orthogonal.
        val q = r.q
        val drift =
            sqrt(
                (1..3).sumOf { i ->
                    val v = q[q.lastIndex - i]
                    v * v / (2 * i + 1)
                }
            )
        val parallax =
            r.seen.indices.filter { r.seen[it] >= MIN_VIEWS }.minOfOrNull { side(it) } ?: .0
        // With coincident cameras there is no stereo range term. The remaining
        // range information comes from outline size and motion, already in the fit.
        val baseline = norm(rig.offset)
        val depth =
            if (singleEyes || baseline == .0) .0
            else drift * distance * distance / (rig.n[0] * hypot(baseline, parallax))
        // A calculation without new pictures never gets steady. Its confirmed answer needs the same
        // check, or it would look more exact than the one that it is compared with.
        val sweep = if (steady || checkedHousing) timeDifference(r, head) else .0
        // Temporal halves and single-eye disagreement measure errors already
        // represented in the fit. Use their envelope instead of counting them twice.
        val eyes = eyeDifference
        val centres = r.seen.indices.filter { r.seen[it] >= 4 }.map { stationPlace(q, layout, it) }
        val observed = P80 * maxOf(sweep, depth)
        val station = maxOf(fixed.stationError, observed, P80 * (eyes?.stationError ?: .0))
        val hand = maxOf(fixed.handError, observed, P80 * (eyes?.handError ?: .0))
        // The fitted tilt already contributes to hand variance. Compare with a
        // level room rather than charging for the same axis a second time.
        val estimate =
            Accuracy(station, maxOf(hand, pairTilt(centres, head, q)))
                .plus(optics.stationError, optics.handError)
        val housing = housingError ?: return estimate
        return estimate.plus(housing.stationError, housing.handError)
    }

    /** What a later look needs to find the stations again. */
    fun known(): Known? {
        val r = result ?: return null
        val fat = 6 + 3 * layout.size
        val head = r.used.maxBy { it.second.pose.t }.second.pose.p
        val radius = accuracy(r, head)
        // The fit conditions on one camera and one housing. DriftTracker and the PC
        // must also see the uncertainty that survives those choices. These
        // estimates share the same fit, so take the larger RMS, not their sum.
        val spread = r.solution.handSpread(head)?.let { maxOf(it, (radius?.handError ?: .0) / P80) }
        return Known(
            rig,
            shapes[r.shape],
            List(layout.size) { Move(stationTurn(r.q, layout, it), stationPlace(r.q, layout, it)) },
            r.q.copyOfRange(fat, fat + layout.size),
            r.q.last(),
            r.seen.indices.filter { r.seen[it] >= 4 },
            r.solution.cov?.let {
                val variance = r.solution.horizontalVariance(head)
                // With two stations the loose fit overstates variance by a factor of two
                // near level. Keep the full estimate from half a degree of tilt onwards.
                if (layout.size != 2) return@let variance
                val tilt = hypot(r.q[1], r.q[2]) / LEVEL
                variance * min(1.0, .5 + .5 * tilt * tilt)
            },
            spread,
            radius,
            if (sight.verifiedNow) housing ?: sight.housingPrior else sight.housingPrior,
        )
    }

    companion object {
        /** Above half a degree, a biased outline can tilt a pair even with a small residual. */
        internal const val LEVEL = .5 * DEG
        /** The link carries the chosen order and at most three others. */
        private const val MAX_ORDERS = 4
        const val KEEP = 14
        private const val REST = 5
        private const val REST_DISTANCE = .004
        // Three independent Gaussian modes exceed this energy with probability < 0.00002.
        private const val DRIFT = 25.0
        /** Two places wait so long for clear outlines before any will do, s. */
        private const val DARK = 8.0
        /** A better place is this part of the first distance away, and at least LESS nearer, m. */
        private const val NEARER = .8
        private const val LESS = .7
        /** Slower than somebody who walks, m/s. */
        private const val STANDS = .25
        /** Maximum horizontal standard deviation at the head, m. */
        internal const val MAX_SD = .03
        /** Four pictures of each station in each of the two independent fits. */
        internal const val MIN_VIEWS = 8
        /** With this margin the pictures alone tell the order of the stations. */
        const val PLAIN = 12.0
        /** Points of a station that count. */
        const val FIRM = .9
        /** The network sees no outline with this spread, px. */
        const val VAGUE = 1.2
        const val POINTS = 11
    }
}

/** A sweep takes a few seconds. Do not pin a view from an earlier visit to the station. */
private fun sweepEnds(views: List<Sight>, station: DoubleArray): Pair<Int, Int>? {
    if (views.last().pose.t - views.first().pose.t > 5.0) return null
    val line = sub(station, views.first().pose.p)
    val length = hypot(line[0], line[2])
    if (length < .01) return null
    fun across(i: Int): Double {
        val p = views[i].pose.p
        return line[0] * p[2] - line[2] * p[0]
    }
    val left = views.indices.minBy(::across)
    val right = views.indices.maxBy(::across)
    // Allow for the first and last samples falling just short of the turning points.
    return if (across(right) - across(left) >= length * Guide.SIDE * .8) left to right else null
}

/** Keep both turning points and the latest pair of views. Elsewhere use the original spacing. */
internal fun trimViews(views: MutableList<Sight>, station: DoubleArray) {
    val ends = sweepEnds(views, station)
    val drop =
        (0 until views.size - 2).minBy { i ->
            if (i == ends?.first || i == ends?.second) Double.POSITIVE_INFINITY
            else {
                val a = views[i].pose
                val b = views[i + 1].pose
                norm(sub(a.p, b.p)) + .1 * min(1.0, b.t - a.t)
            }
        }
    views.removeAt(drop)
}
