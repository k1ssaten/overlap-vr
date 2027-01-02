package io.github.haor.overlap.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln

/** Use the same angular and depth tolerances as a sweep, measured from the current head. */
fun samePlace(eye: DoubleArray, at: DoubleArray, other: DoubleArray): Boolean {
    val a = sub(at, eye)
    val b = sub(other, eye)
    return angle(a, b) < 3.5 && abs(ln(norm(a) / norm(b))) < .3
}

/** A drawing hint, never a second decision or a solver observation. */
class Pull internal constructor(val at: DoubleArray, val belief: Double)

/** One ring. The centre and the head must be in the same frame. */
class Aim
internal constructor(
    val state: State,
    val at: DoubleArray? = null,
    val part: Double = .0,
    /** Unit vector to the subject, never a raw gaze direction. */
    val direction: DoubleArray? = null,
    /** At most three places in descending order of belief. Only state selects the subject. */
    val pulls: List<Pull> = emptyList(),
    val care: Double = .0,
    /** Why the subject has changed just now. */
    val reason: Reason = Reason.NONE,
) {
    enum class State {
        FREE,
        WAIT,
        FOLLOW,
        READ,
        TIP,
        HOLDING,
        CHECKING,
        ACCEPTED,
        LET_GO,
    }

    enum class Reason {
        NONE,
        FINDER,
        EYES,
        HEAD,
        RETRY,
        REFUSED,
        DONE,
        LOST,
    }

    fun inStage(stage: Move) =
        if (at == null && direction == null && pulls.isEmpty()) this
        else
            Aim(
                state,
                at?.let(stage::at),
                part,
                direction?.let { mv(stage.r, it) },
                pulls.map { Pull(stage.at(it.at), it.belief) },
                care,
                reason,
            )

    companion object {
        val FREE = Aim(State.FREE)
        val WAIT = Aim(State.WAIT)
        val READ = Aim(State.READ)

        fun accepted(at: DoubleArray) = Aim(State.ACCEPTED, at, 1.0)

        const val RISE = 7.0
        const val RADIUS = 15.0

        /** Same horizon as the card. Near either pole there is no useful horizon. */
        fun axis(head: Move): DoubleArray {
            val r = head.r
            val roll = atan2(r[3], r[4]) * (4 * hypot(r[3], r[4]) - 1).coerceIn(.0, 1.0)
            return mv(
                mm(r, rot(.0, .0, -roll)),
                mv(rot(RISE * PI / 180, .0, .0), vec(.0, .0, -1.0)),
            )
        }
    }
}

/** Only the display waits for a deliberate look. The solver still gets every picture. */
class Glimpses(private val note: (String) -> Unit = {}) {
    private class PastLook(
        val at: DoubleArray,
        val neighbours: List<DoubleArray>,
        val checked: Double? = null,
        /** The user has taken it out, perhaps to measure it again. The ring never returns by itself. */
        val removed: Boolean = false,
    ) {
        // Only a timeout or manual removal needs a retry.
        val refused = checked == null
    }

    private class Released(val at: DoubleArray, eye: DoubleArray) {
        private val before = sub(at, eye)

        fun newView(eye: DoubleArray): Boolean {
            val after = sub(at, eye)
            return norm(before) - norm(after) >= .4 || angle(before, after) >= 15
        }
    }

    private class Look(val first: Spotted, var prior: PastLook?) {
        val retry
            get() = prior?.refused == true

        var neighbours = emptyList<DoubleArray>()
        var latest = first
        val at
            get() = latest.body?.p ?: first.at

        var checked = Double.NaN
        var accepted = false
        var invited = false
        val unfinished
            get() = checked.isFinite() && !accepted

        var pictures = 0
        var visible = false
        var since = Double.NaN
        var lastVote = Double.NEGATIVE_INFINITY
        var network = .0
        var bonus = .0
        var near = false
        var pointed = false
        /** The user looks at this very place, and not only near it. */
        var meant = false
        var chosen = Double.NaN
        var peripheral: DoubleArray? = null

        val score
            get() = network + bonus

        // A steady return can override a refusal. Finder confidence alone cannot.
        fun ready(rest: Double): Boolean {
            if (prior == null) return true
            if (!visible) return false
            val held = latest.last - since
            if (retry)
                return near &&
                    (held >= 3 - 1e-6 ||
                        prior?.removed == true && meant && minOf(held, rest) >= 1 - 1e-6)
            return latest.body != null ||
                pointed ||
                held >= 3 - 1e-6 ||
                minOf(held, rest) >= 1 - 1e-6
        }

        fun vote(now: Double, dt: Double, evidence: Double) {
            if (!visible) {
                since = Double.NaN
                network *= exp(-dt / .12)
                return
            }
            if (retry && !near) since = Double.NaN
            // Repeated reads cannot add evidence. Sparse flashes and alternating
            // detections lose support between pictures.
            if (latest.last <= lastVote) {
                if (now - lastVote >= .19) network *= exp(-dt / .12)
                return
            }
            if (since.isNaN() && (!retry || near)) since = now
            val interval = if (pictures == 0) .05 else minOf(.18, latest.last - lastVote)
            lastVote = latest.last
            pictures++
            network += (evidence - network) * (1 - exp(-interval / RISE_TIME))
        }
    }

    private val attention = Attention()
    private var previous = Double.NaN
    private var care = .0
    var remembered = emptyList<DoubleArray>()
    private val candidates = ArrayList<Look>()
    private var look: Look? = null
    private var checking: Look? = null
    private val history = ArrayList<PastLook>()
    private var released: Released? = null

    /** Aim.reason lasts one update. A deliberate look counts for the rest of this check. */
    internal val checkingAlone
        get() = look?.let { it.unfinished && !it.invited } == true

    fun pause() {
        candidates.clear()
        look = null
        checking = null
        attention.clear()
    }

    private fun interrupt(old: Look?) {
        if (old?.unfinished == true) {
            history += PastLook(old.at, old.neighbours, old.checked)
            candidates.remove(old)
        }
    }

    private fun abandon(which: Look, eye: DoubleArray): Aim {
        val at = which.at
        history += PastLook(at, which.neighbours)
        released = Released(at, eye)
        care = (care + .35).coerceAtMost(1.0)
        candidates.remove(which)
        look = null
        checking = null
        note("aim let go")
        return draw(
            Aim(Aim.State.LET_GO, at, direction = unit(sub(at, eye)), reason = Aim.Reason.REFUSED)
        )
    }

    internal fun without(at: DoubleArray, neighbours: List<DoubleArray> = emptyList()) =
        Glimpses(note).also {
            it.remembered = remembered
            history.filterTo(it.history) { past -> past.refused }
            it.history.add(PastLook(at, neighbours, removed = true))
            it.care = (care + .35).coerceAtMost(1.0)
        }

    /** The capture filter can admit pictures of this place again after a deliberate second look. */
    var retried: DoubleArray? = null
        private set

    private fun draw(aim: Aim): Aim {
        val top =
            candidates
                .filter { !it.retry && it.visible && it.score > 0 }
                .sortedByDescending { it.score }
                .take(3)
        val scale = maxOf(1.0, top.firstOrNull()?.score ?: .0)
        val pulls = top.map { Pull(it.at, it.score / scale) }
        if (pulls.isEmpty() && care == .0) return aim
        return Aim(aim.state, aim.at, aim.part, aim.direction, pulls, care, aim.reason)
    }

    fun next(
        now: Double,
        head: Move,
        seen: List<Spotted>,
        excluded: List<Spotted> = emptyList(),
        gaze: Gaze? = null,
        layout: Layout? = null,
        completed: List<Spotted> = emptyList(),
        rejected: List<DoubleArray> = emptyList(),
    ): Aim {
        for (s in excluded) if (history.none { it.at === s.at })
            history += PastLook(s.at, emptyList(), removed = true)
        val spots = if (excluded.isEmpty()) seen else seen + excluded
        retried = null
        val dt = if (previous.isNaN()) .0 else now - previous
        previous = now
        val previousCheck = checking
        checking = null
        care = (care - .08 * dt).coerceIn(.0, 1.0)
        val eyes = gaze != null
        val axis = gaze?.ray ?: Aim.axis(head)
        val radius = if (eyes) 11.0 else Aim.RADIUS
        val rest = attention.rest(now, axis, eyes)
        val old = look
        val reads = gaze?.card?.covers(head.p, axis) == true
        fun read(): Aim {
            interrupt(old)
            look = null
            candidates.clear()
            released = null
            return Aim.READ
        }
        // The card tells how to go on with an accepted station. To read that must not end the look,
        // or the outline goes away and the card asks for the station again.
        if (reads && old?.accepted != true) return read()
        fun distance(at: DoubleArray) = angle(axis, sub(at, head.p))
        fun same(a: DoubleArray, b: DoubleArray) = samePlace(head.p, a, b)
        released?.let {
            // Missing detections do not mean the wearer looked away.
            if (distance(it.at) > radius) released = null
            else if (it.newView(head.p)) {
                history.removeAll { prior -> prior.at === it.at }
                released = null
            }
        }
        candidates.removeAll { now - it.latest.last > Guide.GAP }
        for (c in candidates) {
            c.visible = false
            c.bonus = .0
            c.pointed = false
        }
        var done = false
        for (s in spots) {
            // A wide match tolerates a noisy range. Two detections in this picture still need
            // separate votes. Reserve each earlier look for the closest detection, in either order.
            fun gap(at: DoubleArray) = norm(sub(s.at, at))
            fun matches(at: DoubleArray) =
                same(at, s.at) &&
                    spots.none { other -> other !== s && norm(sub(other.at, at)) < gap(at) }
            if (s in completed) {
                if (old != null && matches(old.at)) done = true
                candidates.removeAll { matches(it.at) }
                continue
            }
            val at = s.body?.p ?: s.at
            val d = distance(at)
            // The eye can confirm a finder box beyond the central camera area. Losing the
            // eye tracker alone must not drop it before the wearer turns the head.
            val peripheral = !inView(head, at)
            if (
                peripheral &&
                    !(eyes && d <= 3) &&
                    !(old?.peripheral?.let { angle(it, Aim.axis(head)) <= 4 } == true &&
                        matches(old.at))
            )
                continue
            val prior =
                history
                    .filter { it ->
                        matches(it.at) && it.neighbours.none { other -> gap(other) < gap(it.at) }
                    }
                    .minByOrNull { gap(it.at) }
            if (prior != null && released?.at === prior.at) continue
            val existing =
                candidates
                    .filter { !it.visible && it.prior === prior && matches(it.first.at) }
                    .minByOrNull { gap(it.first.at) }
            if (now - s.last > (if (existing == null) FRESH else Guide.GAP)) continue
            val c = existing ?: Look(s, prior).also { candidates += it }
            if (s.last < c.latest.last) continue
            val others = spots.filter { it !== s && same(it.at, s.at) }
            if (others.isNotEmpty()) c.neighbours = others.map { it.at }
            c.latest = s
            c.peripheral = if (peripheral) c.peripheral ?: Aim.axis(head) else null
            c.visible = true
            c.near = d <= radius
            // Somebody who reads the card does not point at what is behind it.
            c.pointed = eyes && !reads && d <= 3 && rest >= .2 && s.score >= .4
            c.meant = if (eyes) c.pointed else c.near && !reads
            c.bonus = if (reads) .0 else attention.bonus(d, eyes, rest)
        }
        // A preview can omit the last outline or repeat it. Keep its existing vote
        // while the sweep can still resume. Stale candidates expire at Guide.GAP above.
        val bridging =
            old != null &&
                old in candidates &&
                old.accepted &&
                old.latest.body != null &&
                old.latest.last <= old.lastVote &&
                inView(head, old.at)
        for (c in candidates) {
            if (bridging && c === old) continue
            // Looking at a neighbour must not readmit a removed place.
            if (c.retry && candidates.any { it.visible && it.bonus > c.bonus }) c.near = false
            c.vote(now, dt, if (c.visible) c.latest.support(seen, layout, remembered) else .0)
        }
        if (
            old != null &&
                !done &&
                (!old.visible || bridging) &&
                rejected.any { place ->
                    same(old.at, place) &&
                        old.neighbours.none { norm(sub(it, place)) < norm(sub(old.at, place)) }
                }
        )
            return abandon(old, head.p)
        val threshold = NEAR + .05 * care
        val eligible =
            candidates.filter { c ->
                c.visible &&
                    c.ready(rest) &&
                    now - c.latest.last <= FRESH &&
                    c.pictures >= (if (c.pointed) 2 else 3) &&
                    (c.retry || c.pointed || c.score >= threshold)
            }
        // An unambiguous fixation beats a stronger detector box. If several boxes
        // fall under it, their scores and the distance to the eye ray still decide.
        val best =
            eligible.maxWithOrNull(
                compareBy<Look> { it.retry }.thenBy { it.pointed }.thenBy { it.score }
            )
        val current =
            old?.takeIf {
                it in candidates &&
                    (it.visible || inView(head, it.at)) &&
                    (bridging || now - it.latest.last <= FRESH || now - it.chosen < VISIT)
            }
        if (reads && current == null) return read()
        val winner =
            when {
                reads || current == null -> current ?: best
                best == null || best === current -> current
                best.retry || best.pointed && !current.pointed -> best
                bridging ->
                    if (
                        !eyes && rest >= .2 && best.near && distance(best.at) < distance(current.at)
                    )
                        best
                    else current
                // Give the ring time to arrive before another finder score can redirect it.
                best.bonus <= current.bonus && now - current.chosen < VISIT -> current
                best.score > current.score + LEAD -> best
                else -> current
            }
        val reason =
            when {
                winner === old -> Aim.Reason.NONE
                winner == null -> if (done) Aim.Reason.DONE else Aim.Reason.LOST
                winner.retry -> Aim.Reason.RETRY
                winner.bonus > 0 &&
                    (winner.network < threshold ||
                        current != null && winner.network <= current.score + LEAD ||
                        eligible.any { it.network > winner.network }) ->
                    if (eyes) Aim.Reason.EYES else Aim.Reason.HEAD
                else -> Aim.Reason.FINDER
            }
        if (winner !== old) {
            if (!done) interrupt(old)
            look = winner
            winner?.chosen = now
            winner?.invited = reason != Aim.Reason.FINDER
        }
        if (winner == null) return draw(Aim(Aim.State.FREE, reason = reason))
        if (winner.visible && (winner.pointed || !eyes && winner.near && rest >= .2))
            winner.invited = true
        if (!winner.checked.isFinite()) {
            val next =
                candidates
                    .filter { it !== winner && it.visible && !it.retry }
                    .maxOfOrNull { it.score } ?: .0
            val lead = ((winner.score - next) / .3).coerceIn(.0, 1.0)
            if (
                winner.prior == null &&
                    (now - winner.chosen < .18 ||
                        !winner.visible ||
                        now - winner.latest.last > FRESH)
            )
                return draw(
                    Aim(
                        Aim.State.HOLDING,
                        winner.at,
                        lead,
                        unit(sub(winner.at, head.p)),
                        reason = reason,
                    )
                )
            val prior = winner.prior
            winner.checked = prior?.checked ?: .0
            if (prior != null) {
                if (prior.refused) retried = prior.at
                history.remove(prior)
                winner.prior = null
            }
            note("aim held")
        }
        if (winner.latest.body != null && !winner.accepted) {
            winner.accepted = true
            note("aim accepted")
        }
        val direction = unit(sub(winner.at, head.p))
        if (winner.accepted && winner.latest.body != null)
            return draw(Aim(Aim.State.ACCEPTED, winner.at, 1.0, direction, reason = reason))
        // The ring now chooses its own subject. Only time actually bound to a fresh
        // detection counts, including when the wearer looks at empty space.
        if (winner.visible && !winner.accepted && now - winner.latest.last <= FRESH) {
            checking = winner
            if (winner === previousCheck && dt in .0..FRESH) winner.checked += dt
            if (winner.checked >= Guide.VAIN) return abandon(winner, head.p)
        }
        return draw(Aim(Aim.State.CHECKING, winner.at, .9, direction, reason = reason))
    }

    private companion object {
        const val FRESH = .32
        const val VISIT = .4
        const val NEAR = .60
        const val RISE_TIME = .35
        const val LEAD = .10
    }
}
