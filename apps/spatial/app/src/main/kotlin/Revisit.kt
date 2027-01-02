package io.github.haor.overlap

import io.github.haor.overlap.core.Backdrop
import io.github.haor.overlap.core.BackdropMemory
import io.github.haor.overlap.core.Kept
import io.github.haor.overlap.core.Known
import io.github.haor.overlap.core.Live
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Pose
import io.github.haor.overlap.core.Recall
import io.github.haor.overlap.core.RecallTrigger
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.settle
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.turnOf

/** One look at the surroundings is this good, m and deg. Below it the world has not moved. */
private const val SAME_PLACE = .035
private const val SAME_TURN = 1.0

/** A full survey survives a change of world. There are no pictures or camera handles here. */
internal class Survey(
    val fit: Found,
    val known: Known,
    val floor: Double,
    val headY: Double,
    /** What stood around each station. */
    val backdrops: List<List<Backdrop>>,
    /** From these survey coordinates to the stationary frame. Never a placement on its own. */
    val stationary: Move? = null,
    /** Backgrounds of measured mounts outside the PC's station order. */
    val rivals: List<BackdropMemory.Rival> = emptyList(),
) {
    /** A look can add surroundings. It never changes where the stations stand. */
    fun seeing(
        views: List<List<Backdrop>>,
        frame: Move? = stationary,
        rivals: List<BackdropMemory.Rival> = this.rivals,
    ) = Survey(fit, known, floor, headY, views, frame, rivals)

    /** Only an independent station fix can teach the survey about a new map. */
    fun updated(answer: Recall.Result, frame: Move?, views: List<List<Backdrop>>? = null): Survey? {
        if (!answer.exact || answer.byRoom) return null
        if (frame == null && views == null) return null
        return seeing(views ?: backdrops, frame?.times(answer.best.by) ?: stationary)
    }

    /** Keep the original list as a reference for the position that was disproved. */
    fun afterPush(k: Int?, live: List<Station>?): Survey? {
        if (k == null || live == null || fit.uncertain || fit.misplaced != null) return null
        val remaining = known.afterPush(k) ?: return null
        val id = fit.stations[k].id
        val stations = fit.stations.filterIndexed { i, _ -> i != k }
        val others = live.filterNot { it.id == id }
        if (remaining.seen.count { i -> others.any { it.id == stations[i].id } } < 2) return null
        if (!fit.fits(others, known.shape)) return null
        val reduced =
            Found(
                fit.room,
                stations,
                list = fit.list,
                sd = fit.sd,
                at = fit.at,
                hand = fit.hand,
                seasoned = fit.seasoned,
                misplaced = id,
                confirmed = fit.confirmed - id,
            )
        val views = backdrops.filterIndexed { i, _ -> i != k }
        return Survey(reduced, remaining, floor, headY, views, rivals = rivals)
    }

    /** SteamVR can correct the excluded place while the other mounts still agree. */
    fun matches(list: List<Station>): Boolean {
        val excluded = fit.misplaced ?: return fit.fits(list, known.shape)
        val others = list.filterNot { it.id == excluded }
        return others.size >= 2 && fit.fits(others, known.shape)
    }

    /** A new listing for the same ID can supply a prediction, never a sighting. */
    fun excluded(list: List<Station>): String? =
        fit.misplaced?.takeIf { id ->
            val old = fit.list.find { it.id == id }
            val next = list.find { it.id == id }
            old == null ||
                next == null ||
                old.kind != 0 && next.kind != 0 && old.kind != next.kind ||
                stillGood(fit.list, list)
        }

    /** The stations of [list] where those of the survey stand in [placed]. */
    private fun update(
        placed: List<Station>,
        list: List<Station>,
        previous: List<Station>?,
    ): List<Station> {
        if (previous == null && sameLayout(fit.list, list)) return placed
        // A late mount must not pull the hand away from the placement already used by the PC.
        val anchors = previous ?: placed
        val pairs = list.mapNotNull { n -> anchors.find { it.id == n.id }?.let { n.at to it.at } }
        // For an existing placement use the PC's lever arm (geo.FitPoses), also on a correction.
        val arm = if (previous == null) .5 else .3
        val by = settle(pairs.map { it.first }, pairs.map { it.second }, arm)
        return list.map { n ->
            Station(n.id, n.kind, by * n.at, placed.find { it.id == n.id }?.seen ?: 0)
        }
    }

    /** SteamVR can finish listing the room after recall has already placed the first pair. */
    fun grow(k: Kept<Found>, session: StationSession): Boolean {
        val listed = session.measurement ?: return false
        // The mount that was moved adds nothing while SteamVR still has its old place.
        val excluded = excluded(listed)
        val list = listed.filterNot { it.id == excluded }
        if (list.size <= k.first.list.size || k.first.surveyId !== fit.surveyId) return false
        return k.extend { old, answer ->
            if (
                old.list.any { s -> list.none { it.id == s.id } } ||
                    list.any { s ->
                        s.id != fit.misplaced && fit.stations.none { it.id == s.id }
                    } ||
                    !old.fits(list) ||
                    !matches(listed)
            )
                null
            else place(old.room, answer, listed, old)
        }
    }

    /** The physical turn is for finding outlines. Send the listed turn, as in a full survey. */
    fun place(
        world: String,
        answer: Recall.Result,
        list: List<Station>,
        previous: Found? = null,
        at: Double = previous?.at ?: bootTime(),
    ): Found? {
        if (fit.misplaced != null && !matches(list)) return null
        val excluded = excluded(list)
        val reliable = if (excluded == null) list else list.filterNot { it.id == excluded }
        val placements = ArrayList<List<Station>>()
        val orders = listOf(fit.stations) + if (fit.margin < Live.PLAIN) fit.others else emptyList()
        for (way in answer.ways) for (order in orders) {
            val placed =
                order.mapIndexed { i, s ->
                    val seen =
                        when {
                            order !== fit.stations -> 0
                            i in way.stations -> Recall.PICTURES
                            // The surroundings place every station that the survey has measured.
                            answer.exact -> s.seen
                            else -> 0
                        }
                    Station(s.id, s.kind, way.by * s.at, seen)
                }
            // Symmetric rooms can give the same permutation twice.
            if (
                placements.any { old ->
                    placed.all { s -> old.any { it.id == s.id && norm(sub(it.at.p, s.at.p)) < .1 } }
                }
            )
                continue
            placements += placed
            if (placements.size > 4) return null
        }
        val ways =
            placements.mapIndexed { i, placed ->
                val anchors = if (i == 0) previous?.stations else previous?.others?.get(i - 1)
                update(placed, reliable, anchors)
            }
        val shown =
            if (answer.exact) {
                val restored = ways.first().filter { it.seen > 0 || it.id in fit.confirmed }
                fit.stations.indices.filter { k -> restored.any { it.id == fit.stations[k].id } }
            } else answer.best.stations
        val bodies = shown.map { Target(answer.best.by * known.bodies[it], 1.0, true, known.shape) }
        return Found(
            world,
            ways.first(),
            ways.drop(1),
            if (ways.size > 1) .0 else answer.margin,
            reliable,
            // The PC checks station geometry here. Keep sends the hand error as trackingSD.
            fit.sd,
            at,
            bodies = bodies,
            hand = answer.sd.takeIf { answer.byRoom },
            misplaced = excluded,
            confirmed = if (answer.exact) fit.confirmed else emptyMap(),
            surveyId = fit.surveyId,
        )
    }
}

/** Display only. One recovery owns the evidence, including the pauses between finder bursts. */
internal class RecallSight {
    private var previous = Double.NEGATIVE_INFINITY
    private var positive = false
    private var seen = Double.NEGATIVE_INFINITY
    private var holdNone = Double.NEGATIVE_INFINITY
    private var verdict: String? = null

    fun clear() {
        previous = Double.NEGATIVE_INFINITY
        seen = Double.NEGATIVE_INFINITY
        holdNone = Double.NEGATIVE_INFINITY
        verdict = null
    }

    fun tried(now: Double, pictures: Int, sawBody: Boolean) {
        if (pictures == 0) return
        if (now - previous >= SILENT) clear()
        val repeated = previous.isFinite() && positive == sawBody
        previous = now
        positive = sawBody
        if (sawBody) {
            if (pictures == 1 && !repeated && verdict != "seen") return
            seen = now
            verdict = "seen"
        } else if (repeated && now - seen >= HOLD) {
            // Two separate misses. A whole burst can cover just one unhelpful direction.
            if (seen.isFinite()) {
                // "Not seen yet" would be wrong now. The general words ask for a station as well.
                verdict = null
            } else {
                if (verdict != "none") holdNone = now + RecallTrigger.OFTEN
                verdict = "none"
            }
        }
    }

    fun at(now: Double): String? =
        when {
            now - previous >= SILENT -> null
            now < holdNone -> "none"
            else -> verdict
        }

    private companion object {
        // Cover a missed look between two normal finder opportunities.
        const val HOLD = 12.0
        // A long search can leave a full slow finder interval between tries.
        const val SILENT = RecallTrigger.RARELY
    }
}

/** One short session at a time. Publish only if this search still owns the tracking frame. */
internal class Revisit(
    val survey: Survey,
    val pairOnly: Boolean,
    @Volatile
    var search: Recall =
        Recall(
            survey.known,
            survey.floor,
            survey.backdrops,
            allowPlaces =
                !pairOnly && (survey.fit.margin >= Live.PLAIN || survey.fit.others.isEmpty()),
            rivals = survey.rivals,
        ),
    onMap: ((Pose) -> Boolean?)? = null,
) {
    val byMap = onMap != null

    /** A published room answer can still improve at the next sight of a station. */
    val checkingRoom
        get() = search.result?.byRoom == true

    /** Short looks without a result. One that met a station counts for four empty ones. */
    @Volatile var misses = 0
    var met = false
    var firstAllowed = Double.NaN
    val sight = RecallSight()
    /** The cameras stay open for this search. Its pictures end with the tracking frame. */
    @Volatile var held = false
    /** So many looks at the walls were in vain. */
    @Volatile var walls = 0

    fun missed(now: Double, pictures: Int, station: Boolean, body: Boolean) {
        sight.tried(now, pictures, body)
        misses += if (station) 4 else 1
        if (station) met = true
    }

    val trigger = RecallTrigger(survey.known.bodies.map { it.p[1] - survey.headY }, onMap)
}

// Two shared stations suffice for a match. The first station can be absent from either list.
private fun change(from: List<Station>, to: List<Station>): Move {
    val anchor = from.first { old -> to.any { it.id == old.id } }
    return to.first { it.id == anchor.id }.at * anchor.at.back()
}

/** How far the user would be off with the old places, m. Null: the world has moved. */
internal fun Found.unmoved(previous: Found, head: DoubleArray): Double? {
    val by = change(previous.stations, stations)
    val off = norm(sub(by.at(head), head))
    return off.takeIf { it < SAME_PLACE && degrees(norm(turnOf(by.r))) < SAME_TURN }
}

/**
 * A small correction must not reset the PC's head match. Every plausible order must show a large
 * jump before we retire the old frame.
 */
internal fun Found.anotherWorld(previous: Found, head: DoubleArray, sd: Double): Boolean {
    val from =
        listOf(previous.stations) +
            if (previous.margin < Live.PLAIN) previous.others else emptyList()
    return from.all { old ->
        (listOf(stations) + others).all { placed ->
            val by = change(old, placed)
            norm(sub(by.at(head), head)) > maxOf(.25, 3 * sd) || degrees(norm(turnOf(by.r))) > 12
        }
    }
}
