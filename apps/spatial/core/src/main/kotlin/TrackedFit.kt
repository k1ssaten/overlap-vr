package io.github.haor.overlap.core

import kotlin.math.sqrt

// The PC checks the survey and the current placement separately, in metres.
internal const val LOST_SD = .05
// A limited survey still brings the devices back after one station is seen again. That look
// adds up to 55 mm, and the PC refuses 120 mm in total.
internal const val ROUGH_SD = .10

/** A limited survey may fill a gap. It must not replace an exact one that still holds. */
val Known.exact: Boolean
    get() = handSD < LOST_SD

val Known.handSD
    get() = handSpread ?: sqrt(initialVariance ?: .0)

/** Keep corrections relative to the original fit, even after a change of tracking frame. */
class TrackedFit<T>(
    first: T,
    private val known: Known,
    now: Double,
    head: DoubleArray,
    private val recovery: Recall.Result? = null,
    tracking: Pause? = null,
) {
    var first = first
        private set

    /** Add late stations in the original frame. DriftTracker still applies its whole correction once. */
    fun extend(place: (T, Recall.Result) -> T?): Boolean {
        if (recovery == null || keep.lost) return false
        first = place(first, recovery) ?: return false
        return true
    }

    /** A single outline cannot confirm the turn, even after later checks of the same mount. */
    val provisional = recovery?.paired == false
    /** Indices into the measured bodies. SteamVR can now list fewer stations. */
    val indices = known.bodies.indices

    /** After a recall the PC can list the same stations in a different order. */
    fun unmeasuredAt(k: Int, place: DoubleArray) =
        k in indices && k !in known.seen && norm(sub(place, known.bodies[k].p)) < Live.MAX_SD

    private val started = System.nanoTime()
    val keep = DriftTracker(known, now, head, recovery, tracking)
    /** The clock must advance even if no station comes into view. */
    val needsSurvey
        get() = !provisional && !checking && keep.needsSurvey((System.nanoTime() - started) * 1e-9)

    init {
        if (recovery != null && !recovery.paired) keep.recalled(recovery.best.stations.single())
        else if (keep.poorPlacement) keep.ask(now)
    }

    val glance = Glance(known)
    private var beforeGap: Move? = null

    /** Where the stations of [DriftTracker.unseen] stand in the places of [first]. */
    val unseen
        get() = keep.unseen.map { known.bodies[it].p }

    val checking
        get() = beforeGap != null

    var byMap = false
        private set

    /** The map only carries an existing, undisputed placement of this very survey. */
    fun resume(survey: Known, now: Double, head: DoubleArray): Boolean {
        if (survey.fat !== known.fat || provisional || !byMap && !keep.undisputed || keep.lost)
            return false
        beforeGap = keep.body(0)
        keep.hurry(now, onMap = true)
        byMap = true
        return !keep.estimate(now, head).uncertain
    }

    /** An outline can refute the centre, but its uncertain yaw cannot refute the whole room. */
    fun preferMap(survey: Known, answer: Recall.Result, now: Double, head: DoubleArray): Boolean {
        if (!byMap || answer.sd < keep.error(now, head)) return false
        val way = answer.ways.singleOrNull() ?: return true
        val k = way.stations.firstOrNull() ?: return true
        val measured = way.by * survey.bodies[k]
        val old = keep.bodies[k]
        if (!answer.paired) return norm(sub(measured.p, old.p)) <= 3 * way.sd
        val by = measured * old.back()
        return norm(sub(by.at(head), head)) + ARM * norm(turnOf(by.r)) <= way.sd
    }

    fun recheck(now: Double) {
        byMap = false
        beforeGap = keep.body(0)
        keep.hurry(now)
    }

    /** The surroundings of station k tell that the world is the same after the gap. */
    fun unmoved(now: Double, k: Int) {
        keep.unmoved(now, k, byMap)
        byMap = false
        beforeGap = null
    }

    /** A map check uses the current placement, independent of the drift check schedule. */
    fun shows(pose: Pose) = known.seen.any { glance.shows(pose, keep.body(it)) }

    fun due(stations: IntRange, time: () -> Double) =
        stations.filter { keep.wants(it, time()) }.associateWith { keep.body(it) }

    class Check(
        val word: DriftTracker.Word,
        val sd: Double,
        val uncertain: Boolean,
        val afterGap: Boolean,
        val change: Move?,
    ) {
        val rollback
            get() = word == DriftTracker.Word.PUSHED

        val renew
            get() = rollback || word == DriftTracker.Word.SLIPPED
    }

    /** A sighting can shift the estimate without resolving the gap. */
    fun glance(
        now: Double,
        seen: List<Glimpse>,
        head: DoubleArray,
        background: Pair<Int, Backing>? = null,
        survey: Known? = null,
    ): Check {
        if (survey != null && !checking) keep.placed(survey)
        val word = keep.take(now, seen, head, background)
        val accepted = word == DriftTracker.Word.SAME || word == DriftTracker.Word.SLIPPED
        // hurry discarded all pre-gap looks. A new pair can also settle the gap itself.
        if (survey != null && accepted) keep.refine(survey, head)
        val estimate = keep.estimate(now, head)
        val before = beforeGap
        val change =
            when (word) {
                DriftTracker.Word.NOTHING,
                DriftTracker.Word.LOST,
                DriftTracker.Word.PUSHED -> null
                else -> before?.let { keep.body(0) * it.back() }
            }
        if (keep.lost) byMap = false
        if (!estimate.uncertain && accepted) {
            byMap = false
            beforeGap = null
        }
        return Check(word, estimate.sd, estimate.uncertain, before != null, change)
    }
}
