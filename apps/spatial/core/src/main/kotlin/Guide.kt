package io.github.haor.overlap.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** What the user should do now. */
enum class Step {
    /** Look for the first station. */
    FIND,
    /** Wait for a clear outline, then move from side to side while looking at it. */
    HOLD,
    /** Take a step to the side. */
    WALK,
    /** Look for one more station. */
    OTHER,
    /** The user can finish now or look at another station without pressing a button. */
    MORE,
    /** The bars filled, but the pictures could not confirm a placement. Stop without an answer. */
    RETRY,
    /** The measurement is complete. Some listed stations may be out of reach. */
    DONE,
}

/** Where something is, seen from the head. */
enum class Way {
    AHEAD,
    LEFT,
    RIGHT,
    BEHIND,
    UP,
    DOWN,
}

/** Why it takes longer than usual. */
enum class Hint {
    NONE,
    /** The stereo images disagree with the expected projection. */
    CAMERA,
    /** The guide cannot separate a camera error from depth. */
    PARALLAX,
    /** Nothing like a station was seen for a long time. */
    FAR,
    /** The solver needs fresh, clear views for the stability check. */
    STILL,
    /** The pictures fit in more than one way. */
    UNSURE,
}

/** A station in the headset's room: the known pose, or only a place that faces the user. */
class Target(
    val at: Move,
    /** The whole look, 0 to 1: first the outline, then the movement to both sides. */
    val part: Double,
    val known: Boolean,
    val shape: Shape? = null,
    /** The movement to both sides. Null while the outline is not complete. */
    val reach: Reach? = null,
    /** How much of the outline is drawn, 0 to 1. */
    val outline: Double = if (known) 1.0 else .0,
)

/** One moment of the guide. */
class Cue(
    val step: Step,
    /** Everything that was found so far; the first one is the one to look at now. */
    val targets: List<Target>,
    /** Which way to turn, in the steps FIND and OTHER. */
    val way: Way,
    /** The place to walk to, at the height of the head. */
    val walk: DoubleArray?,
    val hint: Hint,
    /** A usable pair can be saved while the user looks at another station. */
    val canFinish: Boolean = step == Step.MORE,
)

/** Keep a sentence long enough to read. Never queue obsolete instructions. */
class ReadingTime<T : Any> {
    var shown: T? = null
        private set

    private var until = .0
    private var last = .0

    /** A brief loss of the outline need not interrupt a sweep. */
    fun recent(now: Double, duration: Double = 1.2) = shown != null && now - last < duration

    fun clear() {
        shown = null
        until = .0
    }

    /** The first bar grows out of the brackets. Do not ask for a sweep before it appears. */
    fun framing(now: Double, acquiring: Boolean): Boolean {
        if (shown != null) return false
        if (acquiring) until = now + .24
        return now < until
    }

    fun show(now: Double, next: T, interrupt: Boolean = false): T {
        if (interrupt) {
            clear()
            return next
        }
        val old = shown
        if (old != null && old != next && now < until) return old
        last = now
        if (old == next) return next
        shown = next
        until = now + 1.2
        return next
    }
}

/** Advice for a stalled visit. A number is available only after matching the PC list. */
class Advice(
    val action: Action,
    val station: Int? = null,
    /** Only a deliberate user choice may accept this fit. Null means keep measuring. */
    val handSpread: Double? = null,
    /** The approach is still pending, but the user can now sweep from the better place. */
    val atWall: Boolean = false,
) {
    enum class Action {
        FIND,
        CENTER,
        LEAN,
        CHECK_LIST,
        /** Both stations are far away on one side: go towards them, then look at each again. */
        NEAR,
        /** They stand close together: go to the front of the middle between them. */
        MIDDLE,
        /** The user lies on the back, and the stations are at the edge of the view: sit up. */
        SIT,
    }
}

/** A cropped view can tilt a room even when the two halves agree. */
class LateFit internal constructor(val costPerReading: Double, val tilt: Double) {
    internal val level = tilt < Live.LEVEL
    // Cropping can bias both eyes together. Check the residual even with a clear station order.
    internal val close = costPerReading < 12.0
}

/** What the guide needs to know from the solver. */
class Progress(
    val phase: Live.Phase,
    val spotted: List<Spotted>,
    /** Pose, number of pictures and side of each listed station, when there is an answer. */
    val stations: List<Measured>,
    /** The answer is good and does not move any more. */
    val steady: Boolean,
    /** Other orders of the stations that fit nearly as well, and how much worse the next one is. */
    val others: List<List<Move>> = emptyList(),
    val margin: Double = 99.0,
    val shape: Shape? = null,
    /** How this headset's right eye differs from the usual one, measured with the answer. */
    val eyes: EyeShift? = null,
    /** For the looks that keep the answer right later. */
    val known: Known? = null,
    val incompatible: Boolean = false,
    val unverified: Boolean = false,
    /** The camera worker has assessed the pictures at least once or finished without a fit. */
    val surveyed: Boolean = false,
    /** The same pictures are being placed through a revised lens. */
    val refitting: Boolean = false,
    val lateFit: LateFit? = null,
    private val evidence: Live.Evidence? = null,
    /** The finder can fill an outline before the solver returns the corresponding fit. */
    val solvedThrough: Double = Double.POSITIVE_INFINITY,
    /** Consecutive valid solves that agree with the current placement. */
    internal val confirmations: Int = 0,
    /** Display only. The last fit cannot describe a new finder box or an outline refusal. */
    internal val extraFinds: List<Spotted> = emptyList(),
    internal val rejected: List<DoubleArray> = emptyList(),
) {
    val refuted
        get() = evidence?.refuted == true

    /** Keep the outlines, but only the new fit can confirm the placement. */
    fun duringRefit() =
        Progress(
            phase,
            spotted,
            stations,
            false,
            shape = shape,
            refitting = true,
            solvedThrough = solvedThrough,
        )

    internal val handSD
        get() = known?.handSD ?: .0

    /**
     * A late list cannot ask for another sweep. A clear order and a close outline fit can support
     * a limited placement. Keep the full survey SD so the PC still asks for a better measurement.
     */
    val trackable: Boolean
        get() =
            !refuted && (known?.initialVariance ?: .0) < Live.MAX_SD * Live.MAX_SD &&
                when {
                    !unverified -> handSD < ROUGH_SD
                    lateFit == null -> handSD < LOST_SD
                    handSD < LOST_SD -> lateFit.level || lateFit.close
                    else ->
                        steady && margin >= Live.PLAIN && handSD < 2 * Live.MAX_SD &&
                            lateFit.level && lateFit.close
                }

    /** The same placement with the times of the newest finds, while the solver is still busy. */
    fun refreshed(finds: List<Spot>, now: Double, sight: Sightings? = null): Progress {
        val time = finds.firstOrNull()?.sight?.pose?.t ?: return this
        if (stations.isEmpty() || now - time > Guide.GAP) return this
        val places = stations.map { it.at.p }
        val seen = finds.mapNotNull { s -> s.nearest(places)?.let { it to s.score } }.toMap()
        val preview = sight?.preview(finds, now).orEmpty().filter { it.last == time }
        // Reserve one detection per listed place. A second box beside it keeps its own vote.
        val assigned =
            seen.keys.mapNotNull { i ->
                val near = finds.minByOrNull { it.matchError(places[i]) } ?: return@mapNotNull null
                preview
                    .minByOrNull { near.matchError(it.at) }
                    ?.takeIf { near.matchError(it.at).isFinite() }
            }
        val extra = preview - assigned.toSet()
        if (seen.isEmpty() && extra.isEmpty() && sight?.rejected.isNullOrEmpty()) return this
        return Progress(
            phase,
            spotted,
            stations.mapIndexed { k, s ->
                seen[k]?.let { Measured(s.at, s.seen, s.side, s.body, s.last, time, it) } ?: s
            },
            steady,
            others,
            margin,
            shape,
            eyes,
            known,
            incompatible,
            unverified,
            surveyed,
            refitting,
            lateFit,
            evidence,
            solvedThrough,
            confirmations,
            extra,
            sight?.rejected.orEmpty(),
        )
    }
}

/** at: in the directions of the list. body: how it really stands, for the drawing. */
class Measured(
    val at: Move,
    val seen: Int,
    val side: Double,
    val body: Move = at,
    /** Time of the newest picture that took part in this placement. */
    val last: Double? = null,
    /** When the finder last saw it. The solver can be seconds behind. */
    val found: Double? = null,
    val score: Double = 1.0,
) {
    internal val newest
        get() = if (last == null || found == null) last ?: found else max(last, found)
}

/**
 * Leads the user through the measurement. All steps follow from what was really measured: a step
 * that is not needed any more is left out.
 */
class Guide(
    layout: Layout?,
    val glimpses: Glimpses = Glimpses(),
    /** The lens of this headset is not known yet: only views from farther apart can show it. */
    private val firstLens: Boolean = false,
) {
    /** Null: the PC has not told the stations yet. Then they are only looked at. */
    var layout = layout
        set(v) {
            field = v
            holding = null
            reset()
            progressAt = Double.NaN
            pairAt = Double.NaN
            waitingSince = Double.NaN
            bestRun = 0
            completeStations = 0
            confirmUntil = Double.NEGATIVE_INFINITY
            confirmedThrough = Double.NEGATIVE_INFINITY
            finish = null
            views = IntArray(v?.size ?: 0)
            bars = IntArray(views.size)
            pairProgress = -1
            most = .0
            advice = null
            checkingDistance = false
            level = Double.NaN
            place = null
            extra = null
            refused.clear()
        }

    var advice: Advice? = null
        private set

    /** A few more pictures can replace a sideways sweep with a request to come closer. */
    var checkingDistance = false
        private set

    private var progressAt = Double.NaN
    private var pairAt = Double.NaN
    private var waitingSince = Double.NaN
    private var pairPicture = Double.NEGATIVE_INFINITY
    private var bestRun = 0
    private var completeStations = 0
    private var confirmUntil = Double.NEGATIVE_INFINITY
    private var confirmedThrough = Double.NEGATIVE_INFINITY
    private var pairProgress = -1
    private var advanced = Double.NaN
    private var views = IntArray(layout?.size ?: 0)
    private var bars = IntArray(views.size)
    private var most = .0
    /** When the user last did not look steeply up. */
    private var level = Double.NaN
    /** The better place that the user was asked to go to. */
    private var place: Advice.Action? = null
    /** Largest angle between the two stations since then, deg. */
    private var widest = .0
    private var moving = false
    /** After the directions widen, wait for the user to stop at the new place. */
    private var restAt: DoubleArray? = null
    private var stillSince = .0
    private var atWall = false
    /** Until this time an answer from the old place must not end the visit. */
    private var until = Double.NEGATIVE_INFINITY
    /** What the user did not do. It is not asked again. */
    private val refused = HashSet<Advice.Action>()
    private var fitted = false

    private val enough
        get() = if (layout == null) ALONE else ENOUGH

    private var step = Step.FIND
    private var since = Double.NaN
    private var from: DoubleArray? = null
    private var goal: DoubleArray? = null
    private var walked = false
    /** Since this time every station has enough pictures. */
    private var full = Double.NaN
    private var side: Way? = null
    private var focus: Int? = null
    private var unsure = Double.NaN
    /** For how long a station was in view without new pictures, and how many it had, s. */
    private val vain = HashMap<Int, Pair<Int, Double>>()
    private var before = Double.NaN

    private val looks = ArrayList<Sweep>()
    var aim = Aim.FREE
        private set

    private var watching: Spotted? = null
    private var holding: Cue? = null
    private var extra: Sweep? = null
    private var extraUntil = .0

    private var centres = emptyList<DoubleArray>()

    // A jump in finder depth may still be the same sweep. If two outlines exist, each owns
    // its own progress even if the other would also pass the tolerance.
    private fun look(at: DoubleArray) =
        looks
            .filter { sweep ->
                sweep.matches(at) &&
                    centres.none { norm(sub(it, sweep.at)) < norm(sub(at, sweep.at)) }
            }
            .minByOrNull { norm(sub(it.at, at)) }

    private fun sweep(at: DoubleArray, head: Move) =
        Sweep(at, head.p, way = if (firstLens) FIRST_SIDE else SIDE)

    // The joint fit keeps even an outdated list rigid. End a sweep early only if both
    // centres also agree with the places measured independently of that list.
    private fun required(p: Progress): Int {
        if (!p.steady || p.margin < Live.PLAIN || p.stations.size != 2) return PICTURES
        for (s in p.stations) {
            if (p.spotted.none { it.body != null && norm(sub(it.at, s.at.p)) < Live.MAX_SD })
                return PICTURES
        }
        return Live.MIN_VIEWS
    }

    private fun watch(now: Double, head: Move, p: Progress) {
        centres =
            if (p.stations.isEmpty()) p.spotted.filter { it.body != null }.map { it.at }
            else p.stations.map { it.at.p }
        // Forget a passing glimpse. A complete outline survives until the user looks again.
        looks.removeAll { it.outline < 1 && now - it.last > VAIN }
        for (l in looks) {
            if (l.lost(now)) l.locked = false
            if (!inView(head, l.at)) l.paused = true
        }
        fun see(at: DoubleArray, last: Double, pictures: Double) {
            if (!inView(head, at) || now - last > GAP) return
            val old = look(at)
            // A list can arrive with complete sets of pictures already available.
            if (old == null && pictures >= 1) return
            val l = old ?: sweep(at, head).also { looks += it }
            l.see(last, at, head.p, min(1.0, pictures))
        }
        if (p.stations.isEmpty()) {
            for (s in p.spotted) if (s.body != null && s.worth > FOUND) {
                see(s.at, s.last, if (enoughPictures(s)) 1.0 else s.worth / enough)
                if (layout == null) {
                    val seen = look(s.at)
                    if (seen != null) seen.captured(s)
                    // Remember a complete group even if it arrived after the user turned away.
                    else if (s.enoughAlone) looks += sweep(s.at, head).also { it.complete() }
                }
            }
        } else {
            val required = required(p)
            for (s in p.stations) if (s.seen > 0)
                see(s.at.p, s.newest ?: now, s.seen / required.toDouble())
        }
    }

    private fun reach(at: DoubleArray) = look(at)?.reach

    private fun part(at: DoubleArray, ready: Boolean) = look(at)?.part ?: if (ready) 1.0 else .0

    private fun locked(at: DoubleArray) = look(at)?.let { it.locked || it.part >= 1 } ?: true

    private fun outline(at: DoubleArray) = look(at)?.outline ?: 1.0

    /** Station indices and the suggested step belong to one placement. */
    private fun reset() {
        vain.clear()
        before = Double.NaN
        full = Double.NaN
        from = null
        goal = null
        walked = false
        side = null
        focus = null
        watching = null
        since = Double.NaN
        unsure = Double.NaN
    }

    /** The answer offered at Finish and the looks that qualified it belong together. */
    class Finish internal constructor(val progress: Progress, val cue: Cue)

    var finish: Finish? = null
        private set

    // One station can gain pictures while the solver drops some at another. Count each view
    // and each tenth of a sweep once, even if the fit disappears or the targets change order.
    private fun noteProgress(now: Double, p: Progress) {
        if (views.size <= 2) return
        // During a new search there are no counts, but the user can still fill a known outline.
        val stations = p.stations.ifEmpty { finish?.progress?.stations ?: return }
        for ((k, s) in stations.withIndex()) {
            val pictures = min(s.seen, PICTURES)
            val part = part(s.at.p, s.seen >= PICTURES)
            // Without a timestamp the same picture can be displayed on every guide tick.
            val tenths =
                if (p.stations.isNotEmpty() && s.newest == null && part < 1) 0
                else (part * PICTURES).toInt()
            if (pictures <= views[k] && tenths <= bars[k]) continue
            views[k] = max(views[k], pictures)
            bars[k] = max(bars[k], tenths)
            advanced = now
            progressAt = now
            if (!pairAt.isNaN()) pairAt = now
        }
    }

    // Full rings can precede the last few good solves. A preview, a repeated tick or
    // a fit that keeps losing and regaining the same run cannot renew this wait.
    private fun awaitingConfirmation(now: Double, p: Progress): Boolean {
        if (p.steady || p.refuted || p.refitting || p.phase != Live.Phase.ALIGNED) return false
        val full = p.stations.count { it.seen >= PICTURES }
        if (full < 2) return false
        // The intermediate display can already include pictures from an unfinished batch.
        if (p.stations.none { it.last != null && it.last > p.solvedThrough }) {
            val grew = completeStations >= 2 && full > completeStations
            if (grew) bestRun = 0
            if (grew || p.confirmations > bestRun) {
                confirmUntil = now + NEXT_SOLVE
                confirmedThrough = p.solvedThrough
            } else if (
                p.confirmations < bestRun ||
                    p.confirmations == 0 && p.solvedThrough > confirmedThrough
            ) {
                // The run broke, or another solve still fails the placement checks.
                confirmUntil = Double.NEGATIVE_INFINITY
            }
            completeStations = max(completeStations, full)
            bestRun = max(bestRun, p.confirmations)
        }
        // At most four intervals remain between the first and fifth confirming solves.
        return now < confirmUntil && now - pairAt < 4 * STALLED
    }

    /**
     * Check the new placement on its own. Neither the old bars nor an offer to finish with
     * only part of the list can turn a refusal into an automatic answer.
     */
    fun reconsider(now: Double, head: Move, p: Progress): Cue? {
        val trial = Guide(layout, firstLens = firstLens)
        trial.held = held
        return trial.next(now, head, p).takeIf { it.step == Step.DONE }
    }

    /** A diagonal can be complete while the user is already turning to a third station. */
    private fun offerMore(now: Double, head: Move, p: Progress, done: Cue): Cue {
        val full = done.targets.count { it.part >= 1 }
        val old = finish
        if (old == null && (p.stations.size <= 2 || full == p.stations.size)) return done
        if (old == null) advanced = now
        val known = old?.progress?.known
        if (
            known == null ||
                p.corrects(known) &&
                    (p.handSD < known.handSD || full > old.cue.targets.count { it.part >= 1 })
        )
            finish = Finish(p, done)
        if (full == p.stations.size || now - advanced >= MORE_WAIT) return checkNotNull(finish).cue
        val next =
            done.targets.firstOrNull { t ->
                t.part < 1 &&
                    inView(head, t.at.p) &&
                    p.stations.any {
                        it.body === t.at && now - (it.newest ?: Double.NEGATIVE_INFINITY) <= GAP
                    }
            }
        val targets = if (next == null) done.targets else listOf(next) + (done.targets - next)
        return Cue(Step.MORE, targets, Way.AHEAD, null, Hint.NONE)
    }

    /** Transfer only the surviving looks. No deadlines, solver order or Finish offer transfers. */
    fun without(
        at: DoubleArray,
        neighbours: List<DoubleArray> = centres.sortedBy { norm(sub(at, it)) }.drop(1),
    ): Guide =
        Guide(layout, glimpses.without(at, neighbours), firstLens).also { next ->
            looks.filterNotTo(next.looks) { sweep ->
                sweep.matches(at) &&
                    neighbours.none { norm(sub(it, sweep.at)) < norm(sub(at, sweep.at)) }
            }
        }

    /** The ring can check another box without interrupting an offer to finish. */
    private fun promptForCheck(canFinish: Boolean) =
        aim.state == Aim.State.CHECKING && !(canFinish && glimpses.checkingAlone)

    /** The bars and the solver keep every look. Only one open look can lead the user. */
    fun display(cue: Cue, head: Move): Cue {
        if (cue.step == Step.DONE || cue.step == Step.RETRY || cue.step == Step.WALK) return cue
        val full = cue.targets.filter { it.part >= 1 }
        val at = aim.at
        val closest =
            at?.let { p ->
                cue.targets
                    .filter { samePlace(head.p, p, it.at.p) }
                    .minByOrNull { norm(sub(p, it.at.p)) }
            }
        val next =
            when {
                at == null -> null
                (promptForCheck(cue.canFinish) || aim.state == Aim.State.WAIT && aim.part < 1) &&
                    closest !in full -> Target(facing(at, head.p), .0, false)
                aim.state == Aim.State.ACCEPTED || aim.state == Aim.State.WAIT ->
                    closest?.takeIf { it.part < 1 }
                else -> null
            }
        if (next != null)
            return Cue(
                if (full.isEmpty() && !next.known) Step.FIND else Step.HOLD,
                listOf(next) + full,
                Way.AHEAD,
                null,
                cue.hint,
                cue.canFinish,
            )
        if (full.size == cue.targets.size && cue.way == Way.AHEAD) return cue
        val step =
            when {
                cue.canFinish -> Step.MORE
                full.isEmpty() -> Step.FIND
                else -> Step.OTHER
            }
        return Cue(step, full, Way.AHEAD, null, cue.hint, cue.canFinish)
    }

    // A fit identifies the listed stations. The other outlines still need all the evidence
    // required without a list. Recheck it on every update, even after the sweep filled its bar.
    private fun apart(head: Move, p: Progress): List<Spotted> {
        if (p.stations.isEmpty()) return emptyList()
        return p.spotted.filter { s ->
            s.enoughAlone && s.shape != null && part(s.at, true) >= 1 &&
                p.stations.none { station ->
                    norm(sub(station.at.p, s.at)) < .35 || samePlace(head.p, station.at.p, s.at)
                }
        }
    }

    /** Draw these beside the guide. They have no station number in the PC list. */
    fun unlisted(head: Move, p: Progress): List<Target> =
        apart(head, p).map { Target(checkNotNull(it.body), 1.0, true, it.shape) }

    private fun chooseAim(
        now: Double,
        head: Move,
        p: Progress,
        excluded: List<Spotted>,
        gaze: Gaze?,
    ): Aim {
        val completed = ArrayList<Spotted>()
        val candidates =
            if (p.stations.isEmpty()) {
                p.spotted.filterTo(completed) { it.body != null && done(it) }
                p.spotted
            } else {
                val listed =
                    p.stations.mapNotNull { station ->
                        val last = station.newest ?: return@mapNotNull null
                        val seen = station.seen > 0
                        if (!seen && station.found == null) return@mapNotNull null
                        val item =
                            Spotted(
                                station.body.p,
                                if (seen) 1.0 else .4,
                                station.side,
                                last,
                                station.body.takeIf { seen },
                                score = station.score,
                            )
                        if (part(station.at.p, station.seen >= PICTURES) >= 1) completed += item
                        item
                    }
                val independent = apart(head, p)
                completed += independent
                val extra = p.extraFinds.filterNot { f ->
                    independent.any { samePlace(head.p, f.at, it.at) }
                }
                listed + extra + independent
            }
        return glimpses.next(now, head, candidates, excluded, gaze, layout, completed, p.rejected)
    }

    /** An exact place still holds in this world. Set it before next(). */
    var held = false

    /** Call it about ten times a second. now is in seconds, head is the pose in the room. */
    fun next(now: Double, head: Move, p: Progress, excluded: List<Spotted> = emptyList()): Cue =
        next(now, head, p, excluded, null)

    fun next(now: Double, head: Move, p: Progress, excluded: List<Spotted>, gaze: Gaze?): Cue {
        if (
            p.incompatible || p.refitting || finish?.progress?.refuted == true ||
                held && finish?.progress?.known?.exact == false
        )
            finish = null
        if (p.incompatible) {
            aim = Aim.FREE
            advice = null
            return Cue(Step.RETRY, emptyList(), Way.AHEAD, null, Hint.CAMERA)
        }
        val cause = cause(now, head, p)
        if (p.stations.isEmpty() && !before.isNaN()) reset()
        watch(now, head, p)
        aim = chooseAim(now, head, p, excluded, gaze)
        val cue = direct(now, head, p, cause)
        noteProgress(now, p)
        if (cue.step == Step.DONE) {
            advice = null
            pairAt = Double.NaN
            waitingSince = Double.NaN
            // A result that already qualifies must not depend on another sweep. The fit can become
            // unsteady meanwhile, and the display can go off.
            if (p.handSD >= LOST_SD && finish == null) {
                val sweep = improve(now, head, p, cue)
                if (sweep != null) return sweep
            }
            if (p.trackable && (!held || p.known?.exact != false))
                return offerMore(now, head, p, cue)
            finish?.let { return it.cue }
            val hint = if (p.unverified) Hint.PARALLAX else Hint.UNSURE
            return Cue(Step.RETRY, cue.targets, Way.AHEAD, null, hint)
        }
        // The last fit may have lost its order or its stability. Give it the normal stall
        // interval to recover, then close with the answer that was offered to the user. That
        // answer is kept, so the user can still finish with it.
        finish?.let {
            advice = null
            if (now - advanced >= STALLED) return it.cue
            return Cue(cue.step, cue.targets, cue.way, cue.walk, Hint.NONE, canFinish = true)
        }
        val pairFull = cue.targets.count { it.part >= 1 } >= 2
        // Wait for the batch that filled the pair, not for every subsequent finder picture.
        // A solver that never replies leaves the pictures available for Resume.
        if (layout != null && pairFull && pairAt.isNaN() && waitingSince.isNaN()) {
            pairPicture =
                p.stations.mapNotNull { it.newest }.maxOrNull()
                    ?: p.spotted.maxOfOrNull { it.last } ?: Double.NEGATIVE_INFINITY
            if (p.solvedThrough < pairPicture) waitingSince = now
        }
        if (!waitingSince.isNaN()) {
            if (p.solvedThrough < pairPicture) {
                advice = null
                if (now - waitingSince >= 3 * STALLED)
                    return Cue(Step.RETRY, cue.targets, Way.AHEAD, null, Hint.FAR)
                return Cue(cue.step, cue.targets, cue.way, cue.walk, Hint.NONE)
            }
            waitingSince = Double.NaN
            advanced = now
            progressAt = now
            pairAt = now
        }
        // Give the user time to act on the advice. Changing arrows, new pictures of the
        // same station and a failed fit must not start the wait again.
        if (pairFull && pairAt.isNaN()) pairAt = now
        val confirming = pairFull && layout != null && awaitingConfirmation(now, p)
        if (pairFull && !confirming && !cue.canFinish && now - pairAt >= 2 * STALLED) {
            advice = null
            // A missing picture is worth resuming. Conflicting measurements are not.
            val need = required(p)
            val short = p.stations.isNotEmpty() && p.stations.count { it.seen >= need } < 2
            val hint = if (layout == null || short) Hint.FAR else Hint.UNSURE
            return Cue(Step.RETRY, cue.targets, Way.AHEAD, null, hint)
        }
        // Once two stations have been observed and the first camera survey has returned,
        // HOLD and OTHER can alternate without another usable view. Only count
        // a new picture or another tenth of a sweep, not subpixel fluctuations.
        if (p.surveyed && layout != null && !cue.canFinish) {
            val pair =
                p.stations.count { it.seen > 0 } >= 2 || p.spotted.count(::enoughPictures) >= 2
            if (pair || pairProgress >= 0) {
                val pictures = p.stations.sumOf { min(it.seen, PICTURES) }
                val progress = pictures + cue.targets.sumOf { (it.part * PICTURES).toInt() }
                if (progress > pairProgress) {
                    pairProgress = progress
                    advanced = now
                } else if (!confirming && now - advanced >= STALLED) {
                    advice = null
                    val hint = if (p.unverified) Hint.PARALLAX else Hint.UNSURE
                    return Cue(Step.RETRY, cue.targets, Way.AHEAD, null, hint)
                }
            }
        }
        val complete = cue.targets.size >= 2 && cue.targets.all { it.known && it.part >= 1 }
        val slow = complete && now - pairAt >= CONFIRM
        if (p.refitting && complete) {
            advice = null
            return Cue(Step.HOLD, cue.targets, Way.AHEAD, null, if (slow) Hint.STILL else Hint.NONE)
        }
        advice = advise(now, p, cue, cause)
        if (!confirming && p.unverified && !cue.canFinish && now - progressAt >= STALLED) {
            advice = null
            // A partial search has not failed a parallax check. Resume can use these pictures.
            val partial = p.stations.isEmpty() && p.spotted.count(::enoughPictures) < 2
            val hint = if (partial) Hint.FAR else Hint.PARALLAX
            return Cue(Step.RETRY, cue.targets, Way.AHEAD, null, hint)
        }
        // A search and a refit can each take several seconds. The user can already supply
        // the fresh pictures for the five stable updates. A busy solver is not a conflicting pair.
        if (
            slow &&
                advice == null &&
                (cue.step == Step.HOLD ||
                    cue.step == Step.OTHER && cue.targets.size == layout?.size)
        ) {
            val hint =
                if (
                    layout != null &&
                        (p.phase == Live.Phase.UNSURE ||
                            p.stations.isEmpty() && cue.hint == Hint.UNSURE)
                )
                    Hint.UNSURE
                else Hint.STILL
            return Cue(cue.step, cue.targets, cue.way, cue.walk, hint)
        }
        return cue
    }

    /**
     * One more sideways sweep in this camera session. Keep the completed outlines and the deadline
     * even if the solver briefly loses the fit or the user turns away.
     */
    private fun improve(now: Double, head: Move, p: Progress, cue: Cue): Cue? {
        val old = extra
        if (old != null && (now >= extraUntil || old.part >= 1)) return null
        val target =
            cue.targets
                .filter { it.part >= 1 && (old == null || old.matches(it.at.p)) }
                .minByOrNull { turn(head, it.at.p) } ?: return null
        val sweep =
            old
                ?: Sweep(target.at.p, head.p, outlined = true).also {
                    extra = it
                    extraUntil = now + PATIENCE
                    progressAt = now
                    advanced = now
                }
        val at = target.at.p
        val last = p.stations.first { it.body === target.at }.newest ?: now
        if (inView(head, at) && now - last <= GAP) sweep.see(last, at, head.p, 1.0)
        if (sweep.part >= 1) return null
        // The extra sweep is a request for better precision. The original look is complete.
        advice = Advice(Advice.Action.LEAN)
        val first = Target(target.at, target.part, true, target.shape, sweep.reach)
        return Cue(
            Step.HOLD,
            listOf(first) + (cue.targets - target),
            way(head, at),
            null,
            Hint.NONE,
        )
    }

    /**
     * What about the place of the user keeps the answer open. Each cause needs another move. Null
     * when there is none, or when the user has not done it for a while.
     */
    private fun cause(now: Double, head: Move, p: Progress): Advice.Action? {
        checkingDistance = false
        if (level.isNaN() || mv(head.r, vec(.0, .0, -1.0))[1] < STEEP) level = now
        // Somebody who stands below a station looks as steeply up, but at the station.
        val seen =
            p.stations
                .map { it.at.p }
                .ifEmpty { p.spotted.filter { it.body != null || it.worth > FOUND }.map { it.at } }
        val low = seen.isNotEmpty() && seen.all { rise(sub(it, head.p)) < STEEP - .15 }
        if (low && now - level > LYING && now - level < LYING + STALLED) {
            // To sit up helps enough. Do not ask somebody in bed to walk as well.
            refused += Advice.Action.NEAR
            return Advice.Action.SIT
        }
        val asked = place
        if (fitted && p.stations.isEmpty() && asked != null) {
            // The solver begins anew at the better place, and so do the sweeps.
            looks.clear()
            holding = null
            progressAt = now
            most = .0
            refused.clear()
            until = now + ARRIVES
            widest = .0
            if (asked == Advice.Action.NEAR) place = null
        }
        fitted = p.stations.isNotEmpty()
        // Another station can still give the missing direction.
        if (p.stations.size < 2 || p.stations.any { it.seen == 0 }) return null
        val flat = p.stations.map { sub(it.at.p, head.p).also { v -> v[1] = .0 } }
        val opening = flat.maxOf { a -> flat.maxOf { b -> angle(a, b) } }
        // Seen one behind the other, they fix the direction well enough.
        val inLine =
            flat.any { a -> flat.any { b -> abs(norm(a) - norm(b)) > LINE * norm(sub(a, b)) } }
        val variance = p.known?.initialVariance ?: .0
        val next =
            when {
                // The answer can come to rest at a wrong place. Do not wait for its variance.
                !inLine && opening < (if (asked == Advice.Action.MIDDLE) APART else CLOSE) ->
                    Advice.Action.MIDDLE
                // Pictures from the way are not enough: go on until the answer is a good one.
                asked == Advice.Action.NEAR && (variance > FINE || moving && now < until) -> asked
                !p.steady && variance > ROUGH && flat.minOf(::norm) > REMOTE && opening < 90 ->
                    if (p.stations.count { it.seen >= Live.MIN_VIEWS } >= 2) Advice.Action.NEAR
                    else {
                        checkingDistance = Advice.Action.NEAR !in refused
                        null
                    }
                else -> null
            }.takeIf { it !in refused }
        place = next
        if (next == null) return null
        if (next != asked) {
            // An answer that was complete before the request may stand.
            until = if (p.steady) now else now + STARTS
            widest = opening
            moving = false
            restAt = null
            atWall = false
        } else if (opening > widest + WIDER) {
            // On the way to the better place the two directions move apart.
            if (next == Advice.Action.NEAR && !atWall) {
                restAt = head.p
                stillSince = now
            }
            until = now + ARRIVES
            widest = opening
            moving = true
        } else if (!atWall && now > until + STALLED) {
            refused += next
            place = null
        }
        arrival(now, head, p, variance)
        return place
    }

    /** Wait for the user to stop, then require new views of both stations. */
    private fun arrival(now: Double, head: Move, p: Progress, variance: Double) {
        restAt?.let { at ->
            // Allow natural sway, then keep the sweep itself from restarting this wait.
            if (norm(sub(head.p, at)) > .04) {
                restAt = head.p
                stillSince = now
            } else if (now - stillSince >= 1.2) {
                restAt = null
                atWall = true
            }
        }
        // Only a fit with pictures of both stations from here can ask for another approach.
        if (atWall && variance > FINE && p.stations.count { (it.last ?: .0) > stillSince } >= 2) {
            atWall = false
            // Time spent waiting for pictures does not count as ignoring the new request.
            until = max(until, now)
        }
    }

    /** Repeated pictures, restarts and a change of arrow must not reset the wait. */
    private fun advise(now: Double, p: Progress, cue: Cue, cause: Advice.Action?): Advice? {
        if (cue.step == Step.DONE || cue.canFinish) return null
        // Without a list the solver has no counts. A clear outline can arrive after a turn,
        // when its ring is no longer visible. Ignore raw previews and small score fluctuations.
        val views =
            if (layout == null)
                p.spotted.sumOf { if (it.body == null) 0 else (2 * min(it.worth, ALONE)).toInt() }
            else p.stations.sumOf { min(it.seen, PICTURES) }
        val progress = views + cue.targets.sumOf { it.part }
        if (progressAt.isNaN() || progress > most) {
            progressAt = now
            most = progress
        }
        val waited = now - progressAt
        // The arrow to the side is a request of its own.
        if (cause == null && (waited < STALLED || cue.step == Step.WALK)) return null
        if (cause == null && p.stations.isEmpty())
            return Advice(
                if (layout != null && p.spotted.count(::done) >= 2) Advice.Action.CHECK_LIST
                else Advice.Action.FIND
            )
        val estimate =
            if (
                waited >= 2 * STALLED &&
                    p.trackable &&
                    required(p) < PICTURES &&
                    p.stations.all { it.seen >= Live.MIN_VIEWS }
            )
                p.known?.handSpread
            else null
        if (cause != null)
            return Advice(
                cause,
                handSpread = estimate,
                atWall = cause == Advice.Action.NEAR && atWall,
            )
        // A third station in a closet need not participate in the answer.
        val pair = p.stations.indices.sortedByDescending { p.stations[it].seen }.take(2)
        val missing = pair.filter { p.stations[it].seen < PICTURES }
        // A broad sweep cannot get steadier by asking for the same movement again.
        if (
            missing.isEmpty() &&
                pair.all { p.stations[it].side >= SIDE } &&
                cue.targets.all { it.part >= 1 } &&
                p.phase == Live.Phase.ALIGNED
        )
            return null
        val k = missing.minByOrNull { p.stations[it].seen } ?: pair.minBy { p.stations[it].side }
        return Advice(
            if (missing.isEmpty()) Advice.Action.LEAN else Advice.Action.CENTER,
            k + 1,
            estimate,
        )
    }

    private fun direct(now: Double, head: Move, p: Progress, cause: Advice.Action?): Cue {
        // Keep the last outline through a brief gap, without counting the missing pictures.
        holding?.let { cue ->
            val at = cue.targets.first().at.p
            val l = look(at)
            if (
                l != null &&
                    l.locked &&
                    inView(head, at) &&
                    p.stations.none { it.seen > 0 && l.matches(it.at.p) } &&
                    p.spotted.none { it.body != null && l.matches(it.at) }
            ) {
                l.paused = true
                return cue
            }
        }
        if (since.isNaN()) since = now
        if (layout == null || p.phase != Live.Phase.UNSURE) unsure = Double.NaN
        else if (unsure.isNaN()) unsure = now
        val cue = if (p.stations.isEmpty()) before(now, head, p) else after(now, head, p, cause)
        if (cue.step != step) {
            step = cue.step
            since = now
            if (step != Step.OTHER) side = null
        }
        holding =
            cue.takeIf {
                val t = it.targets.firstOrNull()
                it.step == Step.HOLD && it.way == Way.AHEAD && t != null && t.part > 0 && t.part < 1
            }
        return cue
    }

    private fun hint(now: Double, late: Double) =
        when {
            now - unsure > SLOW -> Hint.UNSURE
            now - since > late -> Hint.FAR
            else -> Hint.NONE
        }

    // The turn starts its own clock. The user may just have spent a long time on the first box.
    private fun otherHint(now: Double) = if (step == Step.OTHER) hint(now, LATE) else Hint.NONE

    /** The names of the stations are not known yet. */
    private fun before(now: Double, head: Move, p: Progress): Cue {
        // A passing glimpse must not keep the user looking at an empty place.
        val active =
            p.spotted
                .filter {
                    now - it.last <= GAP || it.worth > SEEN && (done(it) || now - it.last <= VAIN)
                }
                .filterNot {
                    // A full set of finder pictures without an outline still gets a bounded look.
                    it.body == null &&
                        (it.worth <= FOUND ||
                            layout == null &&
                                (it.full || it.worth >= ALONE || look(it.at)?.part == 1.0))
                }
        val good = active.filter { it.worth > FOUND }
        val open = good.filter { !done(it) }
        fun showing(target: Spotted) = targets(head, listOf(target) + (active - target))
        // A new score does not change the subject of an unfinished look. One missing
        // picture may pause it, but may not send the user to another station.
        fun visible(s: Spotted) =
            !done(s) && (s.worth > FOUND || now - s.last <= GAP) && inView(head, s.at)
        val previous = watching?.takeIf { now - it.last <= GAP }
        val same =
            previous?.let { old ->
                active
                    .filter { samePlace(head.p, old.at, it.at) }
                    .minByOrNull { norm(sub(old.at, it.at)) } ?: old
            }
        val subject = same?.takeIf(::visible) ?: active.filter(::visible).maxByOrNull { it.worth }
        watching = subject
        val canFinish = layout == null && good.count(::done) >= 2
        val preview =
            aim.at
                ?.takeIf { at ->
                    promptForCheck(canFinish || finish != null) &&
                        active.none { samePlace(head.p, at, it.at) }
                }
                ?.let { at -> Spotted(at, .0, .0, now) }
        // Keep the next look first for the ring, but leaving now always finishes the pair.
        if (canFinish) {
            val next = subject ?: preview ?: good.maxBy { it.last }
            val step = if (preview != null && look(preview.at) != null) Step.HOLD else Step.MORE
            return Cue(step, showing(next), Way.AHEAD, null, Hint.NONE, canFinish = true)
        }
        if (subject != null && subject.worth > FOUND)
            return Cue(Step.HOLD, showing(subject), Way.AHEAD, null, hint(now, SLOW))
        val glimpse = subject ?: preview
        if (glimpse != null) {
            val cue = if (good.isEmpty()) Step.FIND else Step.HOLD
            return Cue(cue, showing(glimpse), Way.AHEAD, null, Hint.NONE)
        }
        val first =
            good.maxByOrNull { it.last }
                ?: return Cue(Step.FIND, emptyList(), Way.AHEAD, null, hint(now, SLOW))
        val here = good.filter { inView(head, it.at) }.maxByOrNull { it.worth } ?: first
        if (good.none(::done))
            return Cue(Step.HOLD, showing(here), way(head, here.at), null, hint(now, SLOW))
        // It was seen in passing: the way back to it is known.
        open
            .minByOrNull { turn(head, it.at) }
            ?.let {
                return Cue(Step.OTHER, showing(it), way(head, it.at), null, otherHint(now))
            }
        // Every listed station has been looked at, and the solver is still busy with them.
        val listed = layout
        if (listed != null && good.count(::done) >= listed.size) {
            if (full.isNaN()) full = now
            if (now - full < BUSY)
                return Cue(Step.HOLD, showing(here), way(head, here.at), null, Hint.NONE)
        }
        // One turn to the same side passes every direction, also when the guess is wrong: it must
        // not change on the way.
        val turn = side ?: other(head, here.at).let { if (it == Way.LEFT) Way.LEFT else Way.RIGHT }
        side = turn
        // Two finished stations without a fit need another viewpoint, not another lap.
        val advice =
            if (layout != null && step == Step.OTHER && good.size >= 2 && now - since > LATE)
                Hint.UNSURE
            else otherHint(now)
        return Cue(Step.OTHER, showing(here), turn, null, advice)
    }

    /** The places of all stations are known, and they get better. */
    private fun after(now: Double, head: Move, p: Progress, cause: Advice.Action?): Cue {
        // The bar keeps its high point, but only the current pictures may justify DONE.
        val required = required(p)
        val latest = p.stations.mapNotNull { it.last }.maxOrNull()
        val parts =
            p.stations.map { s ->
                // Finish the sweep while the user is still looking. Once they have turned away,
                // a steady fit may suffice. Count new pictures of another station, never idle time.
                if (
                    required < PICTURES &&
                        s.seen >= required &&
                        s.last != null &&
                        latest != null &&
                        latest - s.last > GAP
                )
                    1.0
                else part(s.at.p, s.seen >= PICTURES)
            }
        // A fit can finish a look before a sweep does, or even before the list arrives.
        // Losing one of its pictures changes eligibility below, never the displayed high point.
        for (i in parts.indices) if (parts[i] >= 1) {
            val at = p.stations[i].at.p
            val sweep = look(at) ?: sweep(at, head).also { looks += it }
            sweep.complete()
        }
        // One that stands behind something, or is switched off in the closet, must not hold up
        // the others.
        val gone = p.stations.indices.filter { missing(it, now, head, p.stations[it]) }
        before = now
        val order =
            p.stations.indices.filter { it !in gone || parts[it] >= 1 }.sortedBy { parts[it] >= 1 }
        val targets =
            order.map {
                val station = p.stations[it]
                val at = station.at.p
                Target(station.body, parts[it], locked(at), p.shape, reach(at), outline(at))
            }
        if (
            p.steady && !p.refuted &&
                (place == null || now >= until) &&
                parts.indices.count { parts[it] >= 1 && p.stations[it].seen >= required } >= 2
        )
            return Cue(Step.DONE, targets, Way.AHEAD, null, Hint.NONE)
        val open = order.filter { parts[it] < 1 || p.stations[it].seen < required }
        // One that is in view first, then the nearest turn of the head.
        val choices = open.filter { inView(head, p.stations[it].at.p) }.ifEmpty { open }
        // A small sway between equally close stations must not reverse the arrow.
        val next =
            choices.minByOrNull {
                turn(head, p.stations[it].at.p) - if (it == focus) 5 * PI / 180 else 0.0
            }
        focus = next
        if (next != null) {
            val s = p.stations[next].at.p
            val sorted = targets.sortedByDescending { it.at === p.stations[next].body }
            return if (inView(head, s)) Cue(Step.HOLD, sorted, Way.AHEAD, null, hint(now, LATE))
            else Cue(Step.OTHER, sorted, way(head, s), null, otherHint(now))
        }
        // The head moves enough when it turns from one station to the other. Only when the answer
        // still moves after a while, a step to the side helps.
        if (full.isNaN()) full = now
        val weak =
            order.map { p.stations[it] }.minByOrNull { it.side } ?: return before(now, head, p)
        // A later window can drop the picture that completed the step.
        if (step == Step.WALK && weak.side >= SIDE) walked = true
        // One request at a time: the advice names a better move.
        if (cause == null && !walked && weak.side < SIDE && now - full > SETTLES)
            walkFrom(now, head, weak.at.p)?.let {
                return Cue(Step.WALK, targets, Way.AHEAD, it, Hint.NONE)
            }
        val see = order.map { p.stations[it] }.minByOrNull { turn(head, it.at.p) }!!
        return Cue(
            Step.HOLD,
            targets.sortedByDescending { it.at === see.body },
            way(head, see.at.p),
            null,
            if (now - since > LATE) Hint.UNSURE else hint(now, LATE),
        )
    }

    private fun missing(k: Int, now: Double, head: Move, s: Measured): Boolean {
        val (seen, time) = vain[k] ?: (s.seen to 0.0)
        val dt = if (before.isNaN()) 0.0 else min(.5, now - before)
        val next =
            if (s.seen != seen || s.newest.let { it != null && now - it < GAP }) s.seen to 0.0
            else seen to if (inView(head, s.at.p)) time + dt else time
        vain[k] = next
        return next.second > VAIN
    }

    private fun targets(head: Move, spotted: List<Spotted>): List<Target> {
        val limit = PendingSweep.MAX_STATIONS
        // A passing finder box must not displace a complete station from the saved sweep.
        val shown =
            if (spotted.size <= limit) spotted
            else {
                var spare = limit - spotted.count(::done)
                spotted.filter { done(it) || spare-- > 0 }.take(limit)
            }
        return shown.map {
            // Keep the sweep for a confirmed return. A finder box alone gets only the ring.
            if (layout == null && it.body == null)
                return@map Target(facing(it.at, head.p), .0, false)
            val known = it.body != null && locked(it.at)
            Target(
                it.body ?: facing(it.at, head.p),
                part(it.at, enoughPictures(it)).let { progress ->
                    if (layout == null && !it.enoughAlone) min(progress, .9) else progress
                },
                known,
                it.shape,
                reach(it.at),
                if (known) outline(it.at) else .0,
            )
        }
    }

    private fun done(s: Spotted) = enoughPictures(s) && part(s.at, true) >= 1

    /** Without a list the place must also be one that the precise network knows. */
    private fun enoughPictures(s: Spotted) =
        // With weak finder scores even a full set of clear pictures can fall short.
        if (layout == null) s.enoughAlone else s.body != null && s.full || s.worth >= enough

    /** Where to walk; null when the user has done it, or does not do it. */
    private fun walkFrom(now: Double, head: Move, station: DoubleArray): DoubleArray? {
        val start = from
        val end = goal
        if (start == null || end == null) {
            val v = sub(station, head.p)
            val l = hypot(v[0], v[2])
            if (l < .3) return null
            // To the side on which the other stations are: there is room between them.
            val right = vec(-v[2] / l, 0.0, v[0] / l)
            val sign = if (other(head, station) == Way.LEFT) -1.0 else 1.0
            from = head.p.copyOf()
            goal = add(head.p, right, sign * PACE)
            return goal
        }
        // Only the way to the side counts, as the picture shows it: a step forward does not help.
        val done = dot(sub(head.p, start), sub(end, start)) / PACE > PACE * .6
        if (done || step == Step.WALK && now - since > PATIENCE) {
            walked = true
            return null
        }
        return end
    }

    /**
     * Which way to the station that was not seen yet. Its direction follows from the list and from
     * the front of the one that was seen, which looks roughly at the user. It is only a guess.
     */
    private fun other(head: Move, seen: DoubleArray): Way {
        var x = 0.0
        var z = 0.0
        val toUser = atan2(head.p[0] - seen[0], head.p[2] - seen[2])
        val stations = layout?.stations ?: return Way.BEHIND
        for ((i, a) in stations.withIndex()) {
            val front = mv(a.r, vec(0.0, 0.0, -1.0))
            val yaw = toUser - atan2(front[0], front[2])
            for ((j, b) in stations.withIndex()) {
                if (i == j) continue
                val d = mv(rot(0.0, yaw, 0.0), sub(b.p, a.p))
                val v = sub(add(seen, d), head.p)
                val l = hypot(v[0], v[2]) + 1e-6
                x += v[0] / l
                z += v[2] / l
            }
        }
        if (hypot(x, z) < .3) return Way.BEHIND
        return way(head, vec(head.p[0] + 2 * x, head.p[1], head.p[2] + 2 * z)).let {
            if (it == Way.AHEAD) Way.BEHIND else it
        }
    }

    companion object {
        private const val MORE_WAIT = 12.0
        internal const val GAP = .8
        const val SEEN = .5
        const val FOUND = 1.2
        /** Points of a station that is measured well enough before its name is known. */
        const val ENOUGH = 4.0
        /** The same without a list: the pictures must be enough for the whole answer later. */
        const val ALONE = 6.0
        const val PICTURES = 10

        /** Leave room under 50 mm for a room match and tracking drift. */
        /** Movement across the line of sight that makes a step needless, m. */
        const val SIDE = .3
        /**
         * The same while the lens is not known. With pictures from 60 cm in place of 30, nine
         * recorded first visits in place of six had an answer at their end.
         */
        const val FIRST_SIDE = .6
        const val PACE = .5
        const val PATIENCE = 9.0
        /** The answer comes to rest in this time after the last picture that it needs. */
        const val SETTLES = 5.0
        /** A station that gives no picture while it is in view for this time is not there, s. */
        const val VAIN = 5.0
        const val SLOW = 15.0
        /** The first fit took up to 4.6 s on the headset, and its first check 5 s more. */
        const val BUSY = 12.0
        /** Time to give a specific instruction while a usable fit is still pending, s. */
        private const val CONFIRM = 2.5
        private const val STALLED = 20.0
        /** A busy four-station batch can take just over 20 seconds. */
        private const val NEXT_SOLVE = 22.0
        /** Part of the distance between two stations that points at the user: 45 deg. */
        private const val LINE = .7
        /** Nearer than this, the usual movement is enough, m. */
        private const val REMOTE = 3.3
        /** Two stations this close together, as seen by the user, ask for another place, deg. */
        private const val CLOSE = 30.0
        /** Enough at the other place, deg. */
        private const val APART = 50.0
        /** The angle grows by this when the user goes to a better place, deg. */
        private const val WIDER = 4.0
        // Known.initialVariance is as little as half of the variance that the solver checks.
        private const val ROUGH = Live.MAX_SD * Live.MAX_SD / 2
        private const val FINE = Live.MAX_SD * Live.MAX_SD / 6
        /** Time to start for the better place, and to arrive and look at each again, s. */
        private const val STARTS = 6.0
        private const val ARRIVES = 8.0
        /** Height of the end of the line of sight, 1 m away, that only a lying user keeps up. */
        private const val STEEP = .6
        private const val LYING = 4.0
        const val LATE = 25.0
    }
}

/** A place that turns its front (-z) to somebody. */
fun facing(at: DoubleArray, to: DoubleArray): Move {
    val v = sub(to, at)
    return Move(
        mm(
            rot(0.0, atan2(-v[0], -v[2]), 0.0),
            rot(asin((v[1] / max(1e-6, norm(v))).coerceIn(-1.0, 1.0)), 0.0, 0.0),
        ),
        at,
    )
}

/** Place in the axes of the head as two angles: to the right and up, rad. */
private fun angles(head: Move, at: DoubleArray): Pair<Double, Double> {
    val v = tv(head.r, sub(at, head.p))
    return atan2(v[0], -v[2]) to asin((v[1] / max(1e-6, norm(v))).coerceIn(-1.0, 1.0))
}

private fun turn(head: Move, at: DoubleArray): Double {
    val (x, y) = angles(head, at)
    return hypot(x, y)
}

/** Height of the end of a direction, 1 m away. */
private fun rise(v: DoubleArray) = v[1] / max(1e-6, norm(v))

/** The cameras of the headset see it well. */
fun inView(head: Move, at: DoubleArray): Boolean {
    val (x, y) = angles(head, at)
    return abs(x) < 28 * PI / 180 && y > -24 * PI / 180 && y < 24 * PI / 180
}

fun way(head: Move, at: DoubleArray): Way {
    val (x, y) = angles(head, at)
    return when {
        inView(head, at) -> Way.AHEAD
        // Within one degree of either pole, a small sway can reverse the azimuth.
        abs(y) >= 89 * PI / 180 -> if (y > 0) Way.UP else Way.DOWN
        abs(x) > 135 * PI / 180 -> Way.BEHIND
        abs(x) > 20 * PI / 180 -> if (x > 0) Way.RIGHT else Way.LEFT
        else -> if (y > 0) Way.UP else Way.DOWN
    }
}
