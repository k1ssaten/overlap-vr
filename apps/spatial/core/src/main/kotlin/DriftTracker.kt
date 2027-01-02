package io.github.haor.overlap.core

import kotlin.math.IEEErem
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

private const val DEG = PI / 180
internal const val CAMERA_RANGE = 6.0

/**
 * Keeps the answer of a finished measurement right while the user plays. The world of the headset
 * can slip against the room, slowly or in one step; then all stations seem to move as one body.
 * Short looks at them tell by how much. Everything here is in the headset's world.
 */
class DriftTracker(
    private val known: Known,
    now: Double,
    private val pivot: DoubleArray,
    recovery: Recall.Result? = null,
    private val tracking: Pause? = null,
) {
    enum class Word {
        /** No station was to be seen. */
        NOTHING,
        /** After a gap or a jump the stations are not even near the places where they should be. */
        LOST,
        /** They are where they should be, as far as this look can tell. */
        SAME,
        /** Something does not fit. Another look must say what it is. */
        DOUBT,
        /** The world has slipped: [bodies] are new. */
        SLIPPED,
        /** One station stands somewhere else, the others do not: only a new measurement helps. */
        PUSHED,
    }

    /** What one look says about one station: place and turn, and how far to trust them. */
    private data class Look(
        val k: Int,
        val y: DoubleArray,
        val ray: DoubleArray,
        val far: Double,
        val noise: DoubleArray,
        val round: Int,
        val time: Double,
        /** A second observation of this mount from its surroundings, with no outline term. */
        val room: Look? = null,
        val rejected: Look? = null,
    ) {
        val outline
            get() = far > .0
    }

    private fun moved(x: DoubleArray, p: DoubleArray) =
        add(add(pivot, x.copyOfRange(1, 4)), mv(rot(0.0, x[0], 0.0), sub(p, pivot)))

    private fun moved(x: DoubleArray, m: Move) = Move(mm(rot(0.0, x[0], 0.0), m.r), moved(x, m.p))

    private val size = 5 + known.bodies.size
    private val diagonal = size + 1

    /**
     * Turn about the pivot (rad), shift (m), eye error (1/m) and a yaw bias per outline (rad). Heat
     * changes the eye error. It moves a station along the ray by x[4] times distance squared.
     * Repeated looks can measure a change of yaw even from a consistently biased outline.
     */
    private inner class Track(var x: DoubleArray, var c: DoubleArray) {
        val looks = ArrayList<Look>()

        fun rounds(k: Int = -1) = looks.filter { k < 0 || it.k == k }.distinctBy { it.round }.size

        val stations
            get() = looks.map { it.k }.distinct()

        // Three pictures in one look, or two bodies in one picture, cannot confirm each other.
        fun backed(after: Int = 0) =
            looks
                .filter { it.round > after && it.round >= round - 2 && it.room != null }
                .distinctBy { it.round }
                .size >= 2

        // A changing outline bias can look exactly like a turn about this mount.
        // Only a background or another recent centre can resolve it.
        fun supportsTurn(): Boolean {
            val k = looks.last().k
            if (looks.any { it.k != k && at - it.time < TOGETHER }) return true
            // A large step can start a new track on the second mount. The
            // previous track's last look at the first must also fit the step.
            if (this !== sure && neighbour(k, at)?.let { surprise(it) < SURPRISE } == true)
                return true
            // A single-mount recovery supplies the other centre for its first check.
            if (
                this === sure &&
                    epoch == 0 &&
                    alone != null &&
                    alone != k &&
                    at - last[alone] < TOGETHER
            )
                return true
            val wall = looks.lastOrNull { it.room != null }?.room ?: return false
            if (wall.round == round) return true
            // A recent wall can support a smaller turn in the same direction.
            val turn = (x[0] - given[0]).IEEErem(2 * PI)
            val observed = (wall.y[3] - given[0]).IEEErem(2 * PI)
            return at - wall.time < TOGETHER && turn * observed >= turn * turn
        }

        fun wait(dt: Double, now: Double) {
            // Misses divide one wait. Only a new observation can restart its clock.
            val bounded = steady(now)
            fun growth(start: Double, short: Double, long: Double): Double {
                if (!bounded) return short * short * dt
                val until = (now - start).coerceIn(.0, LATER)
                val from = (now - dt - start).coerceIn(.0, LATER)
                val recent = min(TOGETHER, until) - min(TOGETHER, from)
                return short * short * recent + long * long * (until - from - recent)
            }

            // One centre refreshes position. A background or two centres refresh yaw.
            val wall = looks.lastOrNull { it.room != null }
            val turn = growth(max(paired, wall?.time ?: paired), SLIP_R, STEADY_R)
            c[0] += turn
            val last = looks.lastOrNull()
            if (last != null && now - paired > TOGETHER) {
                // Looking at the same centre cannot restart the clock for a turn about it.
                val p = place(last.k)
                val a = doubleArrayOf(1.0, pivot[2] + x[3] - p[2], .0, p[0] - pivot[0] - x[1])
                for (i in 0..3) for (j in 0..3) c[i * size + j] += turn * a[i] * a[j]
            }
            val shift = growth(seen, SLIP_P, STEADY_P)
            for (i in 1..3) c[diagonal * i] += shift
            c[diagonal * 4] += HEAT * HEAT * dt
        }

        fun place(k: Int) = moved(x, known.bodies[k].p)

        /** Offset from the current pivot in the new frame. */
        private fun arm(at: DoubleArray) = sub(sub(at, pivot), x.copyOfRange(1, 4))

        /** Point of the first answer that maps to a current body position. */
        fun original(at: DoubleArray) = add(pivot, tv(rot(.0, x[0], .0), arm(at)))

        /**
         * Change the axes on both sides of the covariance, including the correlations of the shift
         * with yaw, depth and outline errors.
         */
        fun rotate(r: DoubleArray) {
            for (i in x.indices) {
                val v = mv(r, DoubleArray(3) { c[size * (it + 1) + i] })
                for (j in 0..2) c[size * (j + 1) + i] = v[j]
            }
            for (i in x.indices) {
                val v = mv(r, DoubleArray(3) { c[size * i + it + 1] })
                v.copyInto(c, size * i + 1)
            }
        }

        /** Residual and transposed Jacobian, four columns per state variable. */
        private fun left(l: Look): Pair<DoubleArray, DoubleArray> {
            val p = place(l.k)
            val a = arm(p)
            val h = DoubleArray(4 * size)
            h[0] = a[2]
            h[2] = -a[0]
            h[3] = 1.0
            for (i in 0..2) {
                h[4 * (i + 1) + i] = 1.0
                h[16 + i] = l.ray[i] * l.far * l.far
            }
            val e = DoubleArray(4)
            for (i in 0..2) e[i] = l.y[i] - p[i] - x[4] * h[16 + i]
            // The surroundings do not share the yaw bias of the outline.
            val bias = 5 + l.k
            if (l.outline) h[4 * bias + 3] = 1.0
            e[3] = (l.y[3] - x[0] - x[bias] * h[4 * bias + 3]).IEEErem(2 * PI)
            return e to h
        }

        private fun spread(l: Look, h: DoubleArray): Pair<DoubleArray, DoubleArray> {
            val g =
                DoubleArray(4 * size) { n ->
                    x.indices.sumOf { c[size * (n / 4) + it] * h[4 * it + n % 4] }
                }
            val s = l.noise.copyOf()
            for (a in 0..3) for (b in 0..3) for (i in x.indices) s[4 * a + b] +=
                h[4 * i + a] * g[4 * i + b]
            return g to s
        }

        /** How surprising a look is: squared, in standard deviations, for four numbers. */
        fun surprise(l: Look): Double {
            val (e, h) = left(l)
            val body = dot(e, back(cholesky(spread(l, h).second, 4) ?: return 1e9, 4, e))
            return max(body, l.room?.let(::surprise) ?: .0)
        }

        /** Joint log likelihood. Score the outline conditional on the room, as in take. */
        fun scoreAndUpdate(l: Look): Double {
            val room = l.room?.let(::scoreAndUpdate) ?: .0
            val (e, h) = left(l)
            val root = cholesky(spread(l, h).second, 4) ?: return -1e9
            update(l)
            return room - .5 * dot(e, back(root, 4, e)) - (0..3).sumOf { ln(root[5 * it]) }
        }

        /** The same for a look that is a part of this track already. */
        fun rest(l: Look): Double {
            val body = left(l).first.let { dot(it, back(cholesky(l.noise, 4)!!, 4, it)) }
            return max(body, l.room?.let(::rest) ?: .0)
        }

        fun take(l: Look) {
            looks += l
            if (looks.size > MOST) looks.removeAt(0)
            l.room?.let(::update)
            update(l)
        }

        // Marginalise the last pose after each look. The eye error stays correlated with
        // the shift. The walls constrain the shift even along the line of sight.
        private fun update(l: Look) {
            val (e, h) = left(l)
            val (g, s) = spread(l, h)
            val root = cholesky(s, 4) ?: return
            val w = back(root, 4, e)
            val gain = Array(size) { back(root, 4, g.copyOfRange(4 * it, 4 * it + 4)) }
            // A lone body cannot distinguish a change of its bias from a turn about it.
            // Hold the bias and its variance, but keep updating the cross-covariances.
            val alone = l.outline && l.room == null && at - paired > TOGETHER
            x =
                DoubleArray(size) { i ->
                    if (alone && i >= 5) x[i] else x[i] + (0..3).sumOf { g[4 * i + it] * w[it] }
                }
            c =
                DoubleArray(size * size) { n ->
                    if (alone && n / size >= 5 && n % size >= 5) c[n]
                    else c[n] - (0..3).sumOf { gain[n / size][it] * g[4 * (n % size) + it] }
                }
        }

        fun plus(more: List<Look>) =
            Track(x.copyOf(), c.copyOf()).also {
                it.looks += looks
                more.forEach(it::take)
            }

        /** Variance of the shift of a place along a direction. */
        fun variance(at: DoubleArray, n: DoubleArray): Double {
            val a = arm(at)
            val h = doubleArrayOf(a[2] * n[0] - a[0] * n[2], n[0], n[1], n[2])
            var v = 0.0
            for (i in 0..3) for (j in 0..3) v += h[i] * c[size * i + j] * h[j]
            return v
        }
    }

    private var sure =
        Track(
            DoubleArray(size),
            DoubleArray(size * size).also {
                it[0] = START_R * START_R
                for (i in 1..3) it[diagonal * i] = START_P * START_P
                it[diagonal * 4] = SQUINT * SQUINT
                for (i in 5 until size) it[diagonal * i] = OUTLINE
            },
        )
    private var doubt: Track? = null
    /** A displacement against the background survives looks in which the wall is hidden. */
    private var displaced: Pair<Int, DoubleArray>? = null
    /** What the stations' places are made of now, and what they were when two stations agreed. */
    private var given = DoubleArray(size)
    private var firm = DoubleArray(size)
    private var at = now
    private var round = 0
    private var empty = 0
    private var missed = false
    private var blanks = 0
    private var doubts = 0
    private var needsOther = false
    /** The mount whose turn needs an independent check. */
    private var skip = -1
    private var pause = FIRST
    private var confirmSoon = false
    /** Corrections that looks have asked for in vain, and the stations in those looks. */
    private val wishes = ArrayList<Pair<DoubleArray, Set<Int>>>()
    /** The last correction. A drift goes on in its direction, an error of one view turns back. */
    private var went = DoubleArray(4)
    private var agreed = false

    /** Carries the places of the first answer to where they are now. */
    val move
        get() = moved(given, Move(ONE, DoubleArray(3)))

    /** The stations as they stand now. */
    val bodies
        get() = known.bodies.map { moved(given, it) }

    /** Look again after this time, as soon as a station is in view. */
    var next = now + FIRST
        private set

    /** A service failure delays the next look without adding evidence about the room. */
    fun unavailable(now: Double) {
        next = now + pause
    }

    /** The user wants the next check sooner. */
    fun ask(now: Double) {
        skip = -1
        next = min(next, now)
    }

    /** When a station was last seen where it should be. */
    var seen = now
        private set

    /** A gap invalidates all earlier pairs, even if the first look seems unchanged. */
    private var paired = now
    /**
     * One station and what stands around it can place the whole room. Nobody has seen the others
     * since then, and a small error of the turn moves them most.
     */
    private val alone = recovery?.takeIf { it.paired }?.best?.stations?.singleOrNull()
    /** A fresh search can check a disputed return without assuming where the mount is. */
    var needsRecall = false
        private set
    private val last =
        DoubleArray(known.bodies.size) {
            if (alone == null || it == alone) now else Double.NEGATIVE_INFINITY
        }
    /**
     * The stations that no look has shown for a while, although another one was in view. A look at
     * one of them tells the most about a turn. Empty when all are equally old.
     */
    val unseen: List<Int>
        get() = known.seen.filter { last[it] < last.max() - TOGETHER }

    /** The world has jumped, or can have jumped, since a station was last seen in its place. */
    private var changed = false

    private fun neighbour(k: Int, now: Double) =
        sure.looks.lastOrNull { it.k != k && now - it.time < TOGETHER }

    // Only evidence after an interruption can restore a bounded drift forecast.
    // A unique placement by two mounts or a mount and its background already has it.
    private var interruptedAt: Int? =
        if (recovery == null || recovery.paired && !recovery.byRoom && recovery.ways.size == 1) null
        else 0

    fun interrupted() {
        interruptedAt = round
    }

    private fun steady(now: Double) =
        interruptedAt == null &&
            undisputed &&
            !rough &&
            paired.isFinite() &&
            tracking?.current(now) != false

    /** No look since the measurement speaks against these places, and the world is still the same. */
    val undisputed
        get() =
            !changed && !lost && doubt == null && displaced == null &&
                !needsOther && !needsRecall && doubts == 0

    /** A fresh look can add a view only with an independent, recent second mount. */
    fun canLearn(now: Double) =
        if (changed || lost || doubt != null || displaced != null) emptySet()
        else known.seen.filterTo(mutableSetOf()) { neighbour(it, now) != null }

    /**
     * Register a new view directly to the original survey. Neither the previous placement nor any
     * background match contributes to the fitted transform.
     */
    internal fun toSurvey(survey: Known, k: Int): Move? {
        if (lost || doubt != null || displaced != null || changed) return null
        val a = sure.looks.lastOrNull { it.k == k && it.round == round } ?: return null
        val b = neighbour(k, at) ?: return null
        if (k !in survey.seen || b.k !in survey.seen) return null
        val p = survey.bodies[k].p
        val q = survey.bodies[b.k].p
        val old = sub(q, p)
        val u = a.y.copyOf(3)
        val v = b.y.copyOf(3)
        val fresh = sub(v, u)
        val span = hypot(old[0], old[2])
        if (span < .5 || span < (a.far + b.far) / 4) return null
        val yaw = atan2(fresh[0], fresh[2]) - atan2(old[0], old[2])
        val r = rot(.0, yaw, .0)
        if (norm(sub(mv(r, old), fresh)) > .020) return null
        val by = Move(r, mul(sub(add(u, v), mv(r, add(p, q))), .5))
        // Use the published placement only as a veto, with the survey's split limits.
        val before = known.bodies[k] * survey.bodies[k].back()
        val expected = move * before
        val change = turnAbout(before.r, r)
        val conflict = a.rejected != null || b.rejected != null
        for (l in listOf(a, b)) {
            val wall = l.room ?: l.rejected
            if (wall == null) {
                if (conflict) return null
                continue
            }
            val limit = if (conflict) .3 * DEG else CERTAIN * sqrt(wall.noise[15])
            if (abs((change - wall.y[3]).IEEErem(2 * PI)) > limit) return null
        }
        if (abs(turnAbout(expected.r, r)) > .3 * DEG || norm(sub(expected.at(p), by.at(p))) > .020)
            return null
        return by.back()
    }

    // A baseline can share all its uncertainty with the survey. Its own
    // precision cannot be recovered by subtracting variances from the total.
    val surveySD = recovery?.spread?.survey ?: known.handSD
    val exact
        get() = surveySD < LOST_SD

    private var initial = known.handSpread?.let { it * it } ?: known.initialVariance
    private var placement = recovery?.spread?.placement ?: .0
    private var precision = known.accuracy
    private var provisional = false
    internal val poorPlacement
        get() = placement >= LOST_SD

    // A precise placement may predict drift before another centre is seen.
    // It still cannot distinguish a pushed station from a moving background.
    private val rough
        get() = placement > matchSpread

    private val needsBaseline
        get() = provisional || poorPlacement

    /** Allow one baseline window to replace a poor placement, even if no look is possible. */
    internal fun needsSurvey(elapsed: Double) =
        poorPlacement && (elapsed >= TOGETHER || round > 0 && !provisional)

    private var start = handSpread(3 * START_P * START_P, START_R * START_R)
    private val matchSpread = handSpread(3 * AROUND_P * AROUND_P, AROUND_R * AROUND_R)

    private fun allowPlacement(scale: Double) {
        sure.c[0] += scale * AROUND_R * AROUND_R
        for (i in 1..3) sure.c[diagonal * i] += scale * AROUND_P * AROUND_P
    }

    /**
     * A new placement can be less certain than the survey it comes from. Otherwise a small turn
     * about the first station looks like a push of the second.
     */
    internal fun placed(survey: Known) {
        if (round != 0 || known === survey || known.fat !== survey.fat || recalled) return
        if (placement <= .0) return
        provisional = true
        val scale = min(1.0, placement * placement / (matchSpread * matchSpread))
        allowPlacement(scale)
        // The placement already includes this uncertainty. Subsequent drift is additional.
        start =
            handSpread(
                3 * (START_P * START_P + scale * AROUND_P * AROUND_P),
                START_R * START_R + scale * AROUND_R * AROUND_R,
            )
    }

    /**
     * The original survey's error is permanent. The uncertainty of placing that survey in a new
     * world can be replaced by two independent, recently observed centres.
     */
    internal fun refine(survey: Known, head: DoubleArray) {
        if (known === survey || known.fat !== survey.fat || recalled) return
        val previous = initial ?: return
        // Keep the uncertainty of one room match even when the centres agree perfectly.
        if (!provisional && matchSpread >= placement) return
        val k = sure.looks.lastOrNull()?.k ?: return
        val back = toSurvey(survey, k) ?: return
        val by = move * known.bodies[k] * survey.bodies[k].back()
        val diff = by * back
        if (norm(sub(diff.at(head), head)) + ARM * norm(turnOf(diff.r)) <= matchSpread) {
            placement = min(placement, matchSpread)
            val improved = surveySD * surveySD + matchSpread * matchSpread
            initial = min(previous, improved)
            val better = survey.accuracy?.plus(.010, .010)
            if (improved < previous && better != null)
                precision =
                    precision?.let {
                        Accuracy(
                            min(it.stationError, better.stationError),
                            min(it.handError, better.handError),
                        )
                    }
            provisional = false
        }
    }

    /** The movement of the last correction beside the user (m) and its turn (rad). */
    var shift = 0.0
        private set

    var turn = 0.0
        private set

    /** The stations are not where they should be, or one of them was pushed: measure again. */
    var lost = false
        private set

    private var pushedStation: Int? = null

    /** Only the survey that supplied these outline corrections shares the tracker's indices. */
    fun pushedIn(survey: Known) = pushedStation.takeIf { survey.fat === known.fat }

    /** Conflicting sightings cannot be cleared by repeating just one of them. */
    val disputed
        get() = lost && doubts > UNDECIDED

    /** Another one after each leap: a look must not go across it. */
    var epoch = 0
        private set

    /** Where station k should be now. */
    fun body(k: Int) = moved((doubt ?: sure).x, known.bodies[k])

    /** How far beside that to search, rad. */
    val reach
        get() = if (empty > 0 || !paired.isFinite()) WIDE else NARROW

    /**
     * A look at station k is worth the cameras now. Keep the normal schedule for a visible
     * mount if the other stations are all covered.
     */
    fun wants(k: Int, now: Double) =
        !lost &&
            k in known.seen &&
            (k != skip || known.seen.none { it != k && hidden[it] == 0 }) &&
            (now >= next ||
                now >= at + soon(k) &&
                    (!last[k].isFinite() && (alone == null || at == seen) ||
                        doubt?.stations?.contains(k) == false ||
                        completesPair(k)))

    // A brief turn away from the usual mount may be our only chance to fix depth and yaw.
    // A miss ends this opportunity until a fresh sighting, preserving the normal backoff.
    private fun completesPair(k: Int) =
        at == seen && last[k] < seen && (paired < seen || !resting && !referenced[k])

    // A player often looks away before the cameras are open. That must not delay the next chance.
    // Several looks in a row without a picture mean darkness: then each pause is twice the last
    // one. The same holds for a station that something hides while the other one is in view.
    private fun soon(k: Int) = SOON * (1 shl max(blanks - 2, hidden[k]).coerceIn(0, 5))

    /** How many looks in a row should have shown this station, but did not. */
    private val hidden = IntArray(known.bodies.size)

    // Low-pass the time since the last sighting. A confirming look cannot reset
    // the displayed drift in one step. A disagreement takes effect immediately.
    private var ageAtLook = .0
    private var ageAtPair = .0

    private fun age(dt: Double, previous: Double): Double {
        val t = dt.coerceIn(.0, LATER)
        return max(.0, t - LONG + (previous + LONG) * exp(-t / LONG))
    }

    private fun pairAt(now: Double) {
        needsRecall = false
        ageAtPair = if (paired.isFinite()) age(now - paired, ageAtPair) else .0
        paired = now
    }

    /** Typical displacement of a station and a hand. Never used to accept a fit. */
    fun accuracy(now: Double, head: DoubleArray): Accuracy? {
        val base = precision ?: return null
        if (
            lost ||
                changed && !recalled ||
                displaced != null ||
                doubt != null ||
                needsOther ||
                needsRecall ||
                doubts > 0
        )
            return null
        // Horizontal drift is about 0.5 mm per root second. Vertical drift is smaller.
        val time = age(now - seen, ageAtLook)
        val shift = .0005 * .0005 * (2 + 1.0 / 9) * time
        val yaw = .010 * DEG
        val pivotArm = known.radius(pivot)
        val headArm = sub(sure.original(head), pivot)
        val hand2 =
            headArm[0] * headArm[0] + headArm[2] * headArm[2] + HAND_DISTANCE * HAND_DISTANCE

        // With only one mount in view the room can also turn about its centre.
        val alone = if (recalled) .0 else max(.0, age(now - paired, ageAtPair) - TOGETHER)
        val anchor = last.indices.maxBy { last[it] }
        val radius = known.radius(known.bodies[anchor].p)
        val d = sub(sure.place(anchor), head)
        fun drift(arm2: Double, lone2: Double) =
            P80 * sqrt(shift + yaw * yaw * (time * arm2 + alone * lone2))

        // The filter may already see a shift that the published pose has not followed.
        val off =
            known.bodies.indices.sumOf {
                val delta = sub(sure.place(it), moved(given, known.bodies[it].p))
                dot(delta, delta)
            } / known.bodies.size
        val movedHead = norm(sub(head, moved(given, sure.original(head))))
        val turned = HAND_DISTANCE * (sure.x[0] - given[0]).IEEErem(2 * PI)
        return base.plus(
            hypot(sqrt(off), drift(pivotArm * pivotArm, radius * radius)),
            hypot(
                hypot(movedHead, turned),
                drift(hand2, d[0] * d[0] + d[2] * d[2] + HAND_DISTANCE * HAND_DISTANCE),
            ),
        )
    }

    /** Expected error at the user's hands and hip, m. It grows while no station is seen. */
    fun error(now: Double, head: DoubleArray) = estimate(now, head).sd

    class Estimate(val sd: Double, val placementSD: Double) {
        val uncertain
            get() = placementSD >= LOST_SD
    }

    fun estimate(now: Double, head: DoubleArray): Estimate {
        val t = doubt ?: sure
        val wait = if (steady(now)) max(.0, now - at) else (now - at).coerceIn(0.0, LATER)
        val hip = add(head, DOWN)
        val original = t.original(hip)
        fun distance(x: DoubleArray) =
            norm(sub(hip, moved(x, original))) + ARM * abs((t.x[0] - x[0]).IEEErem(2 * PI))
        // Repeated looks at a displaced mount also fit a slip of the whole room.
        // Keep the distance between the two explanations until another mount decides.
        val off = if (doubt == null) distance(given) else max(distance(given), distance(firm))
        // Predict with the same motion model as the next look, including a possible
        // turn about the last mount. Taking a picture does not cause that drift.
        val ahead = if (wait == .0) t else t.plus(emptyList()).also { it.wait(wait, now) }
        val tracked = handSpread(AXES.sumOf { ahead.variance(hip, it) }, ahead.c[0])
        // Later looks can reduce drift, but they cannot improve the original survey.
        val drift =
            if (initial == null) tracked * tracked else max(.0, tracked * tracked - start * start)
        // A turn about a lone station is known only as well as the turn of its body.
        val k = last.indices.maxBy { last[it] }
        val p = t.place(k)
        val lever = hypot(p[0] - head[0], p[2] - head[2]) + ARM
        val yaw =
            if (paired.isFinite()) min(BODY, SLIP_R * sqrt((now - paired).coerceIn(0.0, LATER)))
            else if (t.looks.isEmpty()) BODY
            else {
                // A turn about this mount leaves its centre fixed. Include both the observed
                // turn and its variance. Repetition cannot average out the shared bias.
                val angle = t.looks.sumOf { (it.y[3] - given[0]).IEEErem(2 * PI) }
                val variance =
                    t.looks.sumOf { it.noise[15] } + OUTLINE * t.looks.size * t.looks.size
                hypot(angle, sqrt(variance)) / t.looks.size
            }
        val alone = lever * yaw
        val observed =
            if (paired.isFinite()) observedDrift(t, k, now, lever, drift + alone * alone) else .0
        fun current(variance: Double): Double {
            val fit = variance + drift
            val measured = if (recalled) max(fit, alone * alone) else fit + alone * alone
            // The raw turn and the track describe the same drift. Keep the larger risk.
            return sqrt(max(measured + off * off, variance + observed * observed)) +
                if (lost || displaced != null || doubts > 0 || needsOther || needsRecall) FAR else .0
        }
        return Estimate(current(initial ?: .0), current(placement * placement))
    }

    private fun lone(t: Track, k: Int) =
        t.looks.size >= RECENT && t.looks.takeLast(RECENT).all { it.k == k && it.room == null }

    // The track carries both the shared bias and the noise of the outlines.
    // Check for a turn faster than it follows. A wall measures it directly.
    private fun observedDrift(
        t: Track,
        k: Int,
        now: Double,
        lever: Double,
        variance: Double,
    ): Double {
        val wall = t.looks.lastOrNull()?.room
        if (wall != null && wall.k == k) return lever * abs((wall.y[3] - given[0]).IEEErem(2 * PI))
        if (!lone(t, k)) return .0
        val recent = t.looks.takeLast(RECENT)
        // Until the survey is old, only a gross disagreement of the outlines
        // can outweigh it. The first few looks may have absorbed a real turn as bias.
        if (at - paired <= TOGETHER) {
            val turn = recent.sumOf { (it.y[3] - given[0]).IEEErem(2 * PI) } / recent.size
            return if (!referenced[k] && abs(turn) > CERTAIN * sqrt(OUTLINE)) lever * abs(turn)
            else .0
        }
        val bias = t.x[5 + k]
        val absolute =
            lever * abs(recent.sumOf { (it.y[3] - given[0] - bias).IEEErem(2 * PI) } / recent.size)
        // Estimate a steady change over all the looks. A constant bias drops out
        // of the slope. Require two separate groups of looks for this comparison.
        val all = t.looks
        if (referenced[k]) return hypot(absolute, sqrt(variance))
        if (all.size < 2 * RECENT || all.any { it.k != k }) return absolute
        val mid = all.sumOf { it.time } / all.size
        val span = all.last().time - all.first().time
        if (span <= .0) return absolute
        val delta = all.sumOf { (it.time - mid) * (it.y[3] - firm[0]).IEEErem(2 * PI) }
        val time2 = all.sumOf { (it.time - mid) * (it.time - mid) }
        // Between looks let an observed drift continue for one normal interval.
        val change = delta / time2 * (span + (now - all.last().time).coerceIn(.0, LONG))
        // A systematic drift can coexist with the random motion in the prediction.
        val remaining = (change - (given[0] - firm[0])).IEEErem(2 * PI)
        return max(absolute, hypot(lever * remaining, sqrt(variance)))
    }

    /**
     * A new placement from one body already includes the error of its yaw at the user. Do not count
     * an unseen neighbour as a second confirmation.
     */
    fun recalled(k: Int) {
        last.fill(Double.NEGATIVE_INFINITY)
        last[k] = at
        paired = Double.NEGATIVE_INFINITY
        changed = true
        next = at + FIRST
        recalled = true
    }

    private var recalled = false

    /** The bias of this outline was measured with an independent source of yaw. */
    private val referenced = BooleanArray(known.bodies.size)
    // Require evidence of drift before following small changes to a sound survey.
    private var resting = (known.handSpread ?: .0) <= start

    /**
     * What stands around station k shows that the room did not move over the gap, but for the error
     * of such a look. Another station settles that.
     */
    fun unmoved(now: Double, k: Int, onMap: Boolean = false) {
        if (lost) return
        resting = false
        needsOther = false
        displaced = null
        doubt = null
        forget()
        if (!onMap) {
            allowPlacement(1.0)
            interruptedAt = null
        }
        last[k] = now
        pairAt(now)
        ageAtLook = age(now - seen, ageAtLook)
        seen = now
        changed = false
        empty = 0
        doubts = 0
        next = now + SOON
    }

    /** The world may have moved: look as soon as possible. */
    fun hurry(now: Double, onMap: Boolean = false) {
        interrupted()
        needsRecall = false
        recalled = false
        // A settled map is one room estimate, never a new sighting. Keep the age and drift.
        if (onMap) {
            allowPlacement(1.0)
            doubt = null
        } else {
            // No pose connects the two worlds. Start with a full turn and the camera range.
            paired = Double.NEGATIVE_INFINITY
            doubt =
                Track(
                    sure.x.copyOf(),
                    DoubleArray(size * size).also {
                        it[0] = PI * PI / 3
                        for (i in 1..3) it[diagonal * i] = CAMERA_RANGE * CAMERA_RANGE
                        for (i in 4 until size) it[diagonal * i] = sure.c[diagonal * i]
                    },
                )
        }
        sure.looks.clear()
        forget()
        last.fill(Double.NEGATIVE_INFINITY)
        hidden.fill(0)
        changed = true
        empty = 0
        blanks = 0
        doubts = 0
        next = min(next, now)
        displaced = null
        needsOther = false
        epoch++
    }

    /**
     * The head poses have jumped from one world to the next while the head itself went on smoothly.
     * by carries the old world into the new one. A look must confirm it soon.
     */
    fun leap(now: Double, by: Move) {
        interrupted()
        needsRecall = false
        val turn = turnAbout(ONE, by.r)
        fun over(x: DoubleArray): DoubleArray {
            val t = sub(by.at(add(pivot, x.copyOfRange(1, 4))), pivot)
            return x.copyOf().also {
                it[0] += turn
                t.copyInto(it, 1)
            }
        }
        firm = over(firm)
        given = over(given)
        for (t in listOfNotNull(sure, doubt)) {
            t.x = over(t.x)
            t.rotate(by.r)
            t.c[0] += LEAP_R * LEAP_R
            for (i in 1..3) t.c[diagonal * i] += LEAP_P * LEAP_P
            // The estimates follow the jump. Old pictures cannot resolve a disputed correction.
            t.looks.clear()
        }
        displaced = null
        needsOther = false
        forget()
        epoch++
        changed = true
        empty = 0
        next = min(next, now + SOON)
    }

    private fun alike(g: Glimpse, p: DoubleArray): Boolean {
        val v = sub(p, g.eye)
        val far = norm(v)
        val d = sub(g.at, p)
        val deep = dot(d, v) / far
        val side = norm(sub(d, mul(v, deep / far)))
        return side < 4 * beside(far, g.turning) && abs(deep) < 4 * along(far, g.turning)
    }

    /** Disposition of the background fit supplied to the last look, for diagnostics only. */
    var backgroundStatus = "outline"
        private set

    /** One match against the survey per look. Shared lens errors put a floor on its precision. */
    private fun surroundings(k: Int, turn: Double, b: Backing): Look? {
        fun reject(reason: String): Nothing? {
            backgroundStatus = reason
            return null
        }
        if (b.support < WALL_POINTS) return reject("matches")
        if (b.turnSD !in .0..AROUND_R) return reject("turnSD")
        if (b.placeSD !in .0..OPEN_P) return reject("placeSD")
        if (abs((turn - b.yaw).IEEErem(2 * PI)) > 4 * BODY) return reject("conflict")
        val noise = DoubleArray(16)
        val place = max(AROUND_P, b.placeSD)
        for (i in 0..2) noise[5 * i] = place * place
        val yaw = max(WALL, b.turnSD)
        noise[15] = yaw * yaw
        return Look(k, b.place + b.yaw, DoubleArray(3), .0, noise, round, at)
    }

    private fun looksOf(all: List<Glimpse>, background: Pair<Int, Backing>?) =
        all.filter { it.clear && it.turning < QUICK }
            .groupBy { it.k }
            .mapNotNull { (k, g) ->
                val p = DoubleArray(3) { j -> median(DoubleArray(g.size) { g[it].at[j] }) }
                val near = g.filter { alike(it, p) }
                if (near.size < 2 || 2 * near.size <= g.size) return@mapNotNull null
                fun mean(f: (Glimpse) -> Double) = near.sumOf(f) / near.size
                val q = DoubleArray(3) { j -> mean { it.at[j] } }
                val v = sub(q, DoubleArray(3) { j -> mean { it.eye[j] } })
                val far = norm(v)
                val ray = mul(v, 1 / far)
                val w = mean { it.turning }
                val side = beside(far, w)
                val deep = along(far, w)
                val noise = DoubleArray(16)
                for (i in 0..2) {
                    for (j in 0..2) noise[4 * i + j] = ray[i] * ray[j] * (deep * deep - side * side)
                    noise[5 * i] += side * side
                }
                noise[15] = OUTLINE
                val turn = mean { turnAbout(known.bodies[k].r, it.start) + it.turn }
                val room =
                    background?.takeIf { it.first == k }?.let { surroundings(k, turn, it.second) }
                val body =
                    Look(k, doubleArrayOf(q[0], q[1], q[2], turn), ray, far, noise, round, at)
                when {
                    room == null -> body
                    movesAlone(body, room) -> {
                        backgroundStatus = "conflict"
                        body.copy(rejected = room)
                    }
                    else -> {
                        backgroundStatus = "used"
                        body.copy(room = room)
                    }
                }
            }

    /**
     * One finished look. all: also the pictures in which a station should have been, but was not.
     * head: where the user's head is.
     */
    fun take(
        now: Double,
        all: List<Glimpse>,
        head: DoubleArray,
        background: Pair<Int, Backing>? = null,
    ): Word {
        backgroundStatus = "outline"
        confirmSoon = false
        agreed = false
        blanks = if (all.isEmpty()) blanks + 1 else 0
        var word = if (lost) Word.LOST else judge(now, all, head, background)
        if (unconfirmedMount && displaced == null && !needsOther) {
            // Two clear crops can contradict the only placement even when their depths
            // disagree. An outline of that same mount cannot settle the room's turn.
            if ((word == Word.NOTHING || word == Word.SAME) && contradicts(all)) word = Word.DOUBT
            if (word == Word.DOUBT) needsRecall = true
        }
        doubts = if (word == Word.DOUBT && !needsOther) doubts + 1 else 0
        if (doubts > UNDECIDED) {
            lost = true
            word = Word.LOST
        }
        val later = min(1.5 * max(pause, FIRST), LONG)
        pause =
            when (word) {
                Word.DOUBT -> if (needsOther) later else SOON
                Word.SAME -> if (confirmSoon) FIRST else later
                Word.SLIPPED ->
                    if (!agreed && (shift > LEAST_P || abs(turn) > LEAST_R)) FIRST else later
                // Look again soon only when a station should have been there. Pictures that show
                // nothing at all must not open the cameras every few seconds.
                Word.NOTHING -> if (missed) SOON else min(2 * pause, 2 * LONG)
                else -> later
            }
        // Allow two quick retries after a gap even if only this mount is in view.
        if (
            !paired.isFinite() &&
                word == Word.SAME &&
                sure.looks.size in 1..2 &&
                estimate(now, head).uncertain
        )
            pause = SOON
        // Another outline of the same mount cannot settle a disputed turn. Leave the
        // other mount due in passing. A manual request or a change of world starts afresh.
        if (
            word == Word.SAME &&
                doubt == null &&
                known.seen.size > 1 &&
                paired.isFinite() &&
                now - paired > TOGETHER
        ) {
            val k = sure.looks.last().k
            if (!referenced[k] && lone(sure, k) && estimate(now, head).uncertain) skip = k
        }
        next = now + pause
        return word
    }

    private val unconfirmedMount
        get() =
            alone != null && epoch == 0 && !referenced[alone] &&
                last.indices.none { it != alone && last[it].isFinite() }

    private fun contradicts(all: List<Glimpse>) =
        all.filter { it.clear && it.turning < QUICK }.groupBy { it.k }.any { (k, group) ->
            val expected = moved(given, known.bodies[k].p)
            group.count { !alike(it, expected) } >= 2
        }

    private fun judge(
        now: Double,
        all: List<Glimpse>,
        head: DoubleArray,
        background: Pair<Int, Backing>?,
    ): Word {
        val dt = max(0.0, now - at)
        at = now
        missed = false
        round++
        sure.wait(dt, now)
        doubt?.wait(dt, now)
        val looks = looksOf(all, background)
        for (k in all.map { it.k }.distinct()) hidden[k] =
            if (looks.any { it.k == k }) 0 else hidden[k] + 1
        if (looks.isEmpty()) {
            // In the dark, or behind a door, there is nothing to be seen either.
            if (all.count { !it.clear } < 2) return Word.NOTHING
            missed = ++empty <= RETRIES
            // A curtain, a door or a raised arm hides a station as well. The head poses tell each
            // jump of the world, so without one the stations are still where they were. Only the
            // error grows, as in a game in which no station comes into view.
            if (!changed || empty < RETRIES) return Word.NOTHING
            empty = 0
            lost = true
            return Word.LOST
        }
        empty = 0
        needsOther = false
        skip = -1
        var d = doubt
        // A rigid slip cannot separate a station from the walls behind it. Require the
        // same displacement twice, with the room itself still where we expect it.
        val previous = displaced
        for (l in looks) {
            val wall = l.room ?: continue
            val offset = apart(l, wall) ?: continue
            if (sure.surprise(wall) >= SURPRISE) continue
            if (previous?.first == l.k) {
                val old = previous.second
                val sum = add(offset, old)
                if (
                    dot(sum, sum) > 2 * SURPRISE &&
                        norm(sub(offset, old)) < min(norm(offset), norm(old))
                )
                    return pushed(l.k)
            }
            displaced = l.k to offset
            return Word.DOUBT
        }
        if (previous != null) {
            val l = looks.find { it.k == previous.first } ?: return Word.DOUBT
            if (l.room == null && sure.surprise(l) >= SURPRISE) return Word.DOUBT
            displaced = null
        }
        // A weaker match can still favour the pending turn. A lone outline must
        // rule it out, since a turn about that station leaves its centre fixed.
        val pending = d?.takeIf { it.looks.any { l -> l.room != null } }
        if (
            looks.all { l ->
                val cost = sure.surprise(l)
                cost < SURPRISE &&
                    !largeTurn(l, head) &&
                    (pending == null ||
                        pending.surprise(l) >= if (l.room == null) SURPRISE else cost)
            }
        ) {
            if (
                d == null ||
                    d.looks.isEmpty() ||
                    d.rounds() < 2 && looks.any { it.k in d!!.stations }
            ) {
                doubt = null
                val before = sure.x
                looks.forEach(sure::take)
                confirm(looks, now)
                return give(sure, head, before)
            }
        }
        // Looks that do not fit must agree with each other; else the newer ones count.
        // Linearise the first fit after a gap around the observed turn.
        if (!paired.isFinite() && d?.looks?.isEmpty() == true)
            d.x[0] = (looks.first().room ?: looks.first()).y[3]
        d = d?.plus(looks)
        if (d == null || d.looks.any { d!!.rest(it) > SURPRISE }) {
            doubt
                ?.takeIf { it.rounds() > 1 && it.looks.none { l -> l.room != null } }
                ?.let { sure = it }
            d = open().plus(looks)
        }
        doubt = d
        if (d.rounds() < 2 || d.looks.any { d.rest(it) > SURPRISE }) return Word.DOUBT
        val both = d.stations
        // A rotating display can fill the picture. Keep both explanations until the
        // body also turns or a different station confirms the change.
        if (both.size == 1 && d.looks.any { it.room != null } && turnsAlone(d)) {
            needsOther = true
            return Word.DOUBT
        }
        if (d.backed()) {
            sure = d
            doubt = null
        } else if (both.size > 1) {
            val moved = both.singleOrNull { !stands(d, it) }
            val odds = if (moved != null) pushedOdds(d, moved) else Double.NEGATIVE_INFINITY
            if (moved != null && odds > RARE) {
                // A rough starting position cannot tell which of two stations stood still.
                if (needsBaseline) return Word.DOUBT
                if (d.rounds(moved) < 2) return Word.DOUBT
                return pushed(moved)
            }
            if (odds > 0 && d.rounds() < 6) return Word.DOUBT
            sure = d
            doubt = null
        }
        confirm(d.looks, now)
        return give(d, head, null)
    }

    /** Even a plausible turn of a distant wall needs a second look if it would lose the hand. */
    private fun largeTurn(l: Look, head: DoubleArray): Boolean {
        val wall = l.room ?: return false
        val turn = abs((wall.y[3] - sure.x[0]).IEEErem(2 * PI))
        val lever = hypot(wall.y[0] - head[0], wall.y[2] - head[2]) + ARM
        return turn > CERTAIN * sqrt(wall.noise[15]) && lever * turn >= LOST_SD
    }

    /** A moving wall can otherwise be fitted by changing the angle between the eyes. */
    private fun movesAlone(l: Look, wall: Look): Boolean {
        val body = sure.surprise(l)
        val side = apart(l, wall)
        if (side != null) {
            // A rough placement can cover both readings. Use the other centre and
            // the measured turn of the room to decide which of the two moved.
            if (needsBaseline) {
                val other =
                    neighbour(l.k, at)
                        ?: doubt?.looks?.lastOrNull { it.k != l.k && at - it.time < TOGETHER }
                        ?: return true
                val line = sub(known.bodies[l.k].p, known.bodies[other.k].p)
                val change = other.room?.let { (it.y[3] - wall.y[3]).IEEErem(2 * PI) } ?: .0
                val span = mv(rot(.0, wall.y[3] + change * .5, .0), line)
                val predicted = add(other.y.copyOf(3), span)
                if (
                    dot(sub(l.y.copyOf(3), predicted), side) <=
                        dot(sub(predicted, wall.y.copyOf(3)), side)
                )
                    return true
            }
            return body < SURPRISE && body <= sure.surprise(wall)
        }
        if (body >= SURPRISE) return false
        val gap = sub(l.y.copyOf(3), wall.y.copyOf(3))
        if (needsBaseline && dot(gap, gap) > SURPRISE * wall.noise[0]) return true
        val p = sure.place(l.k)
        val delta = sub(wall.y.copyOf(3), p)
        val change = add(sub(l.y.copyOf(3), p), l.ray, -sure.x[4] * l.far * l.far)
        return dot(delta, delta) > SURPRISE * wall.noise[0] &&
            norm(change) < norm(sub(change, delta))
    }

    /** The change since earlier views of this body cancels its persistent outline bias. */
    private fun turnsAlone(d: Track): Boolean {
        val k = d.looks.first().k
        val step = (d.x[0] - sure.x[0]).IEEErem(2 * PI)
        if (abs(step) < CERTAIN * WALL) return false
        if (d.looks.any { sure.surprise(it.copy(room = null)) >= SURPRISE }) return false
        val before = sure.looks.filter { it.k == k && it.room != null }
        if (before.isEmpty()) return true
        val bias = before.sumOf { (it.y[3] - it.room!!.y[3]).IEEErem(2 * PI) } / before.size
        val turn = d.looks.sumOf { (it.y[3] - bias - sure.x[0]).IEEErem(2 * PI) } / d.looks.size
        return abs(turn) < abs(turn - step)
    }

    /**
     * Sideways separation in standard deviations. Only this part is independent of heat. A single
     * candidate warrants another look. The two must clear the joint test above.
     */
    private fun apart(l: Look, wall: Look): DoubleArray? {
        val v = sub(l.y.copyOf(3), wall.y.copyOf(3))
        val side = sub(v, mul(l.ray, dot(v, l.ray)))
        val width = beside(l.far, QUICK)
        val z = mul(side, 1 / sqrt(wall.noise[0] + width * width))
        return z.takeIf { dot(it, it) > CERTAIN * CERTAIN }
    }

    private fun pushed(k: Int): Word {
        pushedStation = k
        lost = true
        doubt = null
        given = firm
        return Word.PUSHED
    }

    /** These looks are explained. Two stations within a short time fix the whole world. */
    private fun confirm(looks: List<Look>, now: Double) {
        ageAtLook = age(now - seen, ageAtLook)
        seen = now
        changed = false
        looks.forEach { last[it.k] = now }
        if (doubt == null && (sure.backed() || last.count { now - it < TOGETHER } > 1)) {
            if (sure.backed() || sure.stations.size > 1) looks.forEach { referenced[it.k] = true }
            pairAt(now)
            interruptedAt?.let { after ->
                val k = sure.looks.last().k
                if (
                    sure.backed(after) ||
                        sure.looks.any { it.round > after && it.k != k && now - it.time < TOGETHER }
                )
                    interruptedAt = null
            }
            recalled = false
            if (sure.supportsTurn()) firm = sure.x
        }
    }

    private fun stands(d: Track, k: Int) =
        d.looks
            .filter { it.k == k }
            .let { l -> 2 * l.count { sure.surprise(it.copy(room = null)) < SURPRISE } > l.size }

    /**
     * A pushed station and a world that slipped can look nearly the same: the pair seems to turn
     * about the station that stands. But a slip hardly ever leaves one of them at its place. The
     * logarithm of how much better a push explains the looks at the others.
     */
    private fun pushedOdds(d: Track, moved: Int): Double {
        val (one, others) = d.looks.partition { it.k == moved }
        val slip = open().plus(one)
        val rest = sure.plus(emptyList())
        return others.sumOf { rest.scoreAndUpdate(it) - slip.scoreAndUpdate(it) }
    }

    private fun open() =
        Track(sure.x.copyOf(), sure.c.copyOf()).also {
            it.c[0] += OPEN_R * OPEN_R
            for (i in 1..3) it.c[diagonal * i] += OPEN_P * OPEN_P
        }

    /**
     * A shift across the ray is independent of stereo depth. If the wall also moves the hand that
     * way, how strongly did the previous look support it, in standard deviations?
     */
    private fun sideways(l: Look, head: DoubleArray, before: DoubleArray): Double? {
        val wall = l.room ?: return null
        val p = known.bodies[l.k].p
        val old = moved(given, p)
        val v = sub(l.y.copyOf(3), old)
        val side = sub(v, mul(l.ray, dot(v, l.ray)))
        val width = beside(l.far, QUICK)
        if (norm(side) < CERTAIN * width) return null
        val turn = rot(.0, wall.y[3] - given[0], .0)
        val atHead = add(wall.y.copyOf(3), mv(turn, sub(head, old)))
        val n = mul(unit(side), 1 / width)
        if (dot(sub(atHead, head), n) < 1) return null
        return dot(sub(moved(before, p), old), n)
    }

    /** This look alone shows a station clearly beside its place. */
    private fun evident(t: Track) =
        t.looks.any {
            val off = sub(it.y.copyOf(3), moved(given, known.bodies[it.k].p))
            it.round == round && norm(cross(it.ray, off)) > BESIDE
        }

    /** From one state to another: how far the hip and, by the turn, the hands move, m. */
    private fun step(from: DoubleArray, to: DoubleArray, original: DoubleArray) =
        sub(moved(to, original), moved(from, original)) +
            ARM * (to[0] - from[0]).IEEErem(2 * PI)

    /**
     * Whether other looks have asked for this correction, too. Each view of a station has an error
     * of a few mm of its own. To follow each of them would move the devices to and fro by that
     * much. Two stations must agree, or three looks if only one is in view. original: the point of
     * the first answer that is at the hip now.
     */
    private fun agrees(t: Track, original: DoubleArray): Boolean {
        val now = t.looks.filter { it.round == round }
        // The estimate still leans to the looks before. This one may not want the correction.
        val stay = Track(t.x.copyOf().also { given.copyInto(it, 0, 0, 4) }, t.c)
        if (now.any { t.rest(it) >= stay.rest(it) }) {
            wishes.clear()
            return false
        }
        val by = step(given, t.x, original)
        wishes.removeAll { (x, _) -> norm(step(x, t.x, original)) >= norm(by) }
        wishes += t.x to now.map { it.k }.toSet()
        val asked = wishes.size + if (dot(by, went) > 0) 1 else 0
        return asked >= if (wishes.flatMap { it.second }.distinct().size > 1) 2 else 3
    }

    private fun forget() {
        skip = -1
        wishes.clear()
        went = DoubleArray(4)
    }

    /** Moves the stations when this surely makes it better. */
    private fun give(t: Track, head: DoubleArray, before: DoubleArray?): Word {
        val hip = add(head, DOWN)
        // As on the PC, measure both placements at the point that ends up at the hip.
        val original = t.original(hip)
        val old = moved(given, original)
        val d = sub(hip, old)
        val l = norm(d)
        val r = t.x[0] - given[0]
        // A second independent view of the room resolves a turn about a lone mount.
        // Below the PC's rest thresholds a smaller correction has no effect.
        val backed = t.backed()
        val far = if (backed) l > .0015 || abs(r) > .001 else l > LEAST_P || abs(r) > LEAST_R
        if (!far || !t.supportsTurn()) {
            wishes.clear()
            if (far && doubt != null) {
                needsOther = true
                return Word.DOUBT
            }
            return Word.SAME
        }
        if (before != null) {
            // Ask successive estimates to agree on a turn seen against a sparse background.
            val alone = !backed && paired.isFinite() && at - paired > TOGETHER
            val last = t.looks.last()
            if (alone && resting && !referenced[last.k]) {
                // Without an independent reference, an apparent change of the outline
                // alone is not enough to move a precise survey.
                val centre = sub(t.place(last.k), moved(given, known.bodies[last.k].p))
                if (norm(cross(last.ray, centre)) < LEAST_P && abs(r) < CERTAIN * BODY)
                    return Word.SAME
            }
            val following = alone && (referenced[last.k] || !resting)
            val weight = if (backed && !resting || following) 1.0 else CERTAIN
            val along = mul(d, 1 / max(l, 1e-9))
            val shiftSD = sqrt(t.variance(hip, along))
            // A correction is a change between two estimates with the same outline bias.
            val b = 5 + last.k
            val shared = if (following) t.c[b] * t.c[b] / t.c[b * diagonal] else .0
            val turnSD = sqrt(max(.0, t.c[0] - shared))
            fun clear(x: DoubleArray) =
                dot(sub(moved(x, original), old), along) > weight * shiftSD ||
                    (x[0] - given[0]) * r > weight * turnSD * abs(r)
            if (!clear(t.x) || (backed && resting || alone) && !clear(before)) {
                wishes.clear()
                if (!backed || !resting) return Word.SAME
                val evidence = sideways(last, head, before)
                confirmSoon = clear(t.x) || evidence != null
                if (evidence == null || evidence < 1 || l <= shiftSD) return Word.SAME
            } else if (backed && !resting && !rough && !evident(t)) {
                agreed = agrees(t, original)
                if (!agreed) {
                    confirmSoon = l > WORTH
                    return Word.SAME
                }
            }
        }
        wishes.clear()
        went = step(given, t.x, original)
        resting = false
        shift = l
        turn = r
        given = t.x
        return Word.SLIPPED
    }

    private companion object {
        /** How much the first answer may be off, against later looks. */
        const val START_R = .1 * DEG
        const val START_P = .006
        const val SQUINT = .005
        /** Slow slipping, for each root of a second. */
        const val SLIP_R = .012 * DEG
        const val SLIP_P = .0006
        // Longer waits in uninterrupted tracking, after the short-term corrections settle.
        const val STEADY_R = .008 * DEG
        const val STEADY_P = .00045
        const val HEAT = .0001
        /** A step can be as large as this. */
        const val OPEN_R = 1.5 * DEG
        const val OPEN_P = .05
        /** How exactly a leap is known. */
        const val LEAP_R = .15 * DEG
        const val LEAP_P = .005
        /** How exactly the surroundings of a station tell the place of the room. */
        const val WALL = .25 * DEG
        const val AROUND_R = .4 * DEG
        const val AROUND_P = .012
        val ONE = rot(0.0, 0.0, 0.0)
        /** One look tells the turn of a body only as well as this. */
        const val BODY = .9 * DEG
        // Equal independent and shared parts give the same variance of n looks as
        // weighting successive yaw variances by 1, 2, ..., n before averaging.
        const val OUTLINE = BODY * BODY / 2
        const val SURPRISE = 20.0
        /** A push is so much rarer than a slip (logarithm). */
        const val RARE = 2.0
        const val LEAST_P = .008
        const val LEAST_R = .25 * DEG
        const val CERTAIN = 2.5
        /** No error of a single view moves a station so far to the side, m. */
        const val BESIDE = .02
        /** A correction of this size is worth another look soon, m. */
        const val WORTH = .006
        const val RECENT = 3
        const val MOST = 16
        /** Quick new looks at a station that is not to be seen where it should be. */
        const val RETRIES = 3
        /** So many doubtful looks one after the other cannot be cleared by more of them. */
        const val UNDECIDED = 6
        const val NARROW = 3.0 * DEG
        const val WIDE = 6.5 * DEG
        /** Head turns above this blur the picture, rad/s. */
        const val QUICK = 1.0
        /** Pauses, s. */
        const val SOON = 3.0
        const val FIRST = 15.0
        const val LONG = 40.0
        /** Looks at two stations within this time belong together, s. */
        const val TOGETHER = 90.0
        /** The headset knows its room: its own drift does not go on for ever, s. */
        const val LATER = 600.0
        /** What the user must expect when the stations are lost, m. */
        const val FAR = .1
        val DOWN = vec(0.0, -.6, 0.0)
        val AXES = listOf(vec(1.0, 0.0, 0.0), vec(0.0, 1.0, 0.0), vec(0.0, 0.0, 1.0))
    }
}

/** The turn about the vertical from one body to the other, rad. */
internal fun turnAbout(from: DoubleArray, to: DoubleArray): Double {
    val m = mm(to, transpose(from))
    return atan2(m[2] - m[6], m[0] + m[8])
}
