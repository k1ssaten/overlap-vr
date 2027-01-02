package io.github.haor.overlap

import io.github.haor.overlap.core.BackdropMemory
import io.github.haor.overlap.core.Cue
import io.github.haor.overlap.core.Gaze
import io.github.haor.overlap.core.Guide
import io.github.haor.overlap.core.Layout
import io.github.haor.overlap.core.Listed
import io.github.haor.overlap.core.Measured
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Progress
import io.github.haor.overlap.core.Shape
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.Spotted
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.miss
import io.github.haor.overlap.core.mm
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.sub
import kotlin.math.cos

/**
 * Only a list from this connection belongs to the current SteamVR session. A provisional list can
 * use retained crops, but cannot stop the guide or replace a remembered room.
 */
internal class StationSession(
    val live: List<Station> = emptyList(),
    val provisional: Boolean = false,
    private val source: String = "",
    private val arrived: Double = .0,
    private val reviewing: List<Station>? = null,
) {
    val guide
        get() = if (provisional) emptyList() else live

    // A single live station is a status for the window, not a limit on the measurement.
    val measurement
        get() = guide.takeIf { it.size >= 2 }

    fun forRecovery(remembered: List<Station>?) = live.ifEmpty { remembered.orEmpty() }

    /** Null pauses only the guide that was using these mounts. Its solver keeps the pictures. */
    fun forVisit(using: List<Station>?): List<Station>? =
        if (using != null && using === reviewing) null else guide

    // Raw SteamVR poses can temporarily replace a settled OpenHouse list. Always compare them
    // with the original mounts, so a series of small changes cannot hide a move.
    fun received(
        list: List<Station>,
        pending: Boolean = false,
        from: String = "",
        now: Double = .0,
    ): StationSession {
        val keep =
            if (pending)
                (reviewing ?: measurement)?.takeIf { sameSurvey(it, list, CORRECTION_LIMIT) }
            else null
        if (pending == provisional && keep === reviewing && sameSurvey(live, list)) return this
        // Only a fresh confirmation with the usual survey tolerance can reuse the solver.
        val confirmed = if (pending) null else reviewing?.takeIf { sameSurvey(it, list) }
        return StationSession(confirmed ?: list, pending, from, now, keep)
    }

    /** The same list can be recognized in a later log without exporting names or coordinates. */
    fun summary(now: Double): String {
        if (live.isEmpty()) return "source=none confirmed=false count=0 used=0 hash=- age=-"
        val from = if (source == "steamvr" || source == "openhouse") source else "unknown"
        val hash =
            live
                .fold(1) { h, s ->
                    val id = (h * 31 + s.id.hashCode()) * 31 + s.kind
                    (id * 31 + s.at.p.contentHashCode()) * 31 + s.at.r.contentHashCode()
                }
                .toUInt()
                .toString(16)
                .padStart(8, '0')
        val age = ((now - arrived) * 1000).toLong().coerceAtLeast(0)
        return "source=$from confirmed=${!provisional} count=${live.size} " +
            "used=${measurement?.size ?: 0} hash=$hash age=${age}ms"
    }

    fun ended() = if (live.isEmpty()) this else StationSession()

    fun status(word: String): String =
        if (guide.size < 2 && word in listOf("moved", "rough", "remeasure"))
            if (provisional) "early" else "no_steamvr"
        else word

    fun needsSolve(tried: List<Station>?) = live.size >= 2 && tried !== live

    // A missing third or fourth station gets the same time as a late correction.
    fun settledFor(count: Int, now: Double) =
        guide.size >= count || now >= deadline(arrived, Double.POSITIVE_INFINITY, count)

    fun deadline(now: Double, previous: Double, groups: Int) =
        if (measurement == null) Double.POSITIVE_INFINITY
        else correctionDeadline(now, previous, maxOf(groups, guide.size))
}

/** Only a new completed sweep distinguishes the second failure from the first one. */
internal fun stationCheck(
    checking: Boolean,
    failed: Boolean,
    measuredAgain: Boolean,
    rejection: Rejection? = null,
) =
    when {
        failed && rejection == Rejection.ACCURACY -> if (measuredAgain) "accuracy_again" else "accuracy"
        failed && measuredAgain -> "again"
        failed -> "failed"
        checking -> "busy"
        else -> ""
    }

/** A closed sweep. A null placement leaves the guide's refusal in force. */
class Final(val progress: Progress?, val sight: Sightings?)

/** Finds the stations in the world of the head poses. */
interface Measure : AutoCloseable {
    /** What is known now. */
    fun progress(): Progress

    /** Removed places can earn a new look, but cannot participate in the fit. */
    fun excluded(): List<Spotted> = emptyList()

    /** The first solve on the replacement starts from its retained views alone. */
    fun replace(next: Sightings): Unit = error("This measurement has no camera pictures")

    /** The PC has told the stations, or others than before. Null: go on without a list. */
    fun learn(list: List<Station>?)

    /**
     * [p] is the answer that qualified, or null before a refusal. Ask again while the headset
     * fits a first lens to all the pictures.
     */
    fun complete(p: Progress?): Final? = Final(p, null)

    /** What stands around the stations, as far as the pictures have shown it. */
    fun surroundings(): BackdropMemory? = null

    /** The numbers behind the answer, for the log. */
    fun report(): List<String>

    /** Pictures come and the networks are loaded. Before that nothing can be found. */
    val ready: Boolean
        get() = true

    /** A sleep can end either worker between two checks by the guide. */
    val ended: Boolean
        get() = false

    /** A lasting problem, or null. */
    val problem: String?
}

/**
 * The most that a station may stand beside its old place, m, see [miss]. The PC has the same limit.
 */
private const val MOVED = .03

/**
 * What was measured with the list [old] is still good now. SteamVR corrects its stations by some
 * millimetres while the user plays, and after a start it finds them one after another.
 */
fun stillGood(old: List<Station>, now: List<Station>): Boolean {
    val pairs = old.mapNotNull { o -> now.find { it.id == o.id }?.let { o to it } }
    if (pairs.any { (o, n) -> o.kind != n.kind && o.kind != 0 && n.kind != 0 }) return false
    if (pairs.size < 2) return now.size < 2
    return miss(pairs.map { it.first.at }, pairs.map { it.second.at }) < MOVED
}

/** When the PC had no generation, the fit still used one particular size for all bodies. */
fun Found.fits(now: List<Station>, shape: Shape? = bodies.firstOrNull()?.shape): Boolean {
    if (!stillGood(list, now)) return false
    val fitted = shape?.generation?.toIntOrNull() ?: return true
    // A new station can identify the whole system once two IDs tie the lists together.
    val generation = kindOf(now)
    if (now.size >= 2 && generation != 0) return generation == fitted
    return list.none { old ->
        old.kind == 0 && now.any { it.id == old.id && it.kind != 0 && it.kind != fitted }
    }
}

/** Compare the same physical stations, in the same order, even after a small list correction. */
internal fun Found.canCheck(now: List<Station>) =
    list.size == now.size && list.indices.all { list[it].id == now[it].id } && fits(now)

/** Crops do not depend on the housing size. SteamVR can report the stations one at a time. */
fun Found.canRefit(now: List<Station>) =
    now.isNotEmpty() && list.count { old -> now.any { it.id == old.id } } >= minOf(2, now.size)

/** Keep the accepted fit and its supporting views through smaller position corrections, m. */
internal const val CORRECTION_LIMIT = .005

/** The same stations, and they stand in the same way to each other. */
fun sameLayout(a: List<Station>, b: List<Station>) = sameLayout(a, b, .003)

private fun sameLayout(a: List<Station>, b: List<Station>, distance: Double): Boolean {
    if (a === b) return true
    if (a.size != b.size || a.indices.any { a[it].id != b[it].id || a[it].kind != b[it].kind })
        return false
    fun way(l: List<Station>, i: Int, k: Int) = l[i].at.back() * l[k].at
    return a.indices.all { i ->
        (0 until i).all { k ->
            val u = way(a, i, k)
            val v = way(b, i, k)
            // Equal distances alone miss moves around a station. Compare in its own axes.
            val r = mm(u.back().r, v.r)
            norm(sub(u.p, v.p)) < distance && r[0] + r[4] + r[8] > 1 + 2 * cos(.004)
        }
    }
}

/**
 * The solver uses gravity. Levelling the whole list can unblock a failed survey even when every
 * relative pose stayed the same. Translation and yaw do not matter.
 */
internal fun sameSurvey(a: List<Station>, b: List<Station>, distance: Double = .003): Boolean {
    if (a === b) return true
    if (!sameLayout(a, b, distance)) return false
    if (a.isEmpty()) return true
    val x = a.first().at.r
    val y = b.first().at.r
    return (3..5).sumOf { x[it] * y[it] } > cos(.004)
}

/**
 * A larger list can still change a minute after the first pair has matched.
 * The first answer sets the deadline. A stream of corrections cannot extend it.
 */
internal fun correctionDeadline(now: Double, previous: Double, stations: Int) =
    minOf(previous, now + if (stations > 2) 120.0 else 60.0)

fun layoutOf(l: List<Station>) = Layout(l.map { Listed(it.id, it.at.r, it.at.p) })

/** The generation of all stations in a list; 0: not known. */
fun kindOf(l: List<Station>) = l.map { it.kind }.filter { it != 0 }.distinct().singleOrNull() ?: 0

/** The guide puts the current target first. Only a fit ties a bar to a station name. */
internal fun partsOf(cue: Cue, list: List<Station>?, p: Progress): List<Pair<String, Double>> =
    if (list == null || p.stations.isEmpty())
        cue.targets.sortedByDescending { it.part }.mapIndexed { k, t -> "$k" to t.part }
    else
        list.zip(p.stations) { station, measured ->
            station.id to (cue.targets.firstOrNull { near(it.at, measured.body) }?.part ?: 0.0)
        }

/** Two places nearer than this belong to one station, m. */
private const val SAME = .5

internal fun near(a: Move, b: Move) = norm(sub(a.p, b.p)) < SAME

/**
 * Only stations with pictures have an outline. All use the shape chosen by the joint fit. A part
 * below 1 belongs to a station that was seen, but whose look was not completed. [looks] has the
 * looks that the guide has counted. When the answer comes after the guide, [done] has the places
 * that it has called measured, and the pictures tell about the others. An answer always has two
 * complete looks.
 */
fun bodiesOf(
    p: Progress,
    looks: List<Target>? = null,
    done: List<Station>? = null,
): List<Target> {
    val seen = p.stations.filter { it.seen > 0 }
    val pair = seen.sortedByDescending { it.seen }.take(2)
    val told by lazy { done ?: Hub.places }
    fun whole(s: Measured) =
        s in pair || s.seen >= Guide.PICTURES || told.any { near(it.at, s.at) }
    return seen.map { s ->
        val part =
            if (looks != null) looks.find { near(it.at, s.body) }?.part ?: .0
            else if (whole(s)) 1.0 else .5
        Target(s.body, part.coerceAtLeast(.01), true, p.shape)
    }
}

/**
 * How many stations are measured, and how many are known. Only the SteamVR that runs now can tell
 * how many there are ([listed]). Without it one is known when it has been seen, and nobody says
 * how many are left.
 */
data class Count(val done: Int, val all: Int, val listed: Boolean = false)

internal fun countOf(targets: List<Target>, listed: Int?): Count {
    val full = targets.count { it.part >= 1 }
    val seen = targets.count { it.outlined || it.part >= 1 }
    return Count(full, maxOf(listed ?: 0, seen), listed != null)
}

/**
 * The count that the user sees. A station that is done shows at once. That one has to be measured
 * again, or is gone, shows only when it lasts: a picture that fails must not make the marks blink.
 */
internal class SteadyCount {
    private var shown = Count(0, 0)
    private var less = Double.NaN

    fun at(time: Double, now: Count): Count {
        if (now.done >= shown.done && now.all >= shown.all) less = Double.NaN
        else {
            if (less.isNaN()) less = time
            if (time - less < LASTS)
                return shown.copy(done = maxOf(shown.done, now.done), all = maxOf(shown.all, now.all)).also { shown = it }
            less = Double.NaN
        }
        shown = now
        return now
    }

    private companion object {
        const val LASTS = 1.0
    }
}

/**
 * The stations for the picture and the number in the window. An incomplete look helps the fit, but
 * the user has not been told that this station is measured.
 */
internal val Found.shown
    get() =
        stations.map { s ->
            val open = bodies.any { it.part < 1 && near(it.at, s.at) }
            val views = confirmed[s.id]
            when {
                open -> Station(s.id, s.kind, s.at)
                s.seen == 0 && views != null -> Station(s.id, s.kind, s.at, views)
                else -> s
            }
        }

internal val Found.count
    get() = Count(shown.count { it.seen > 0 }, list.size, true)

/** The answer in the form of the link: the places of all listed stations. */
fun answerOf(layout: List<Station>, p: Progress) =
    layout.zip(p.stations) { s, m -> Station(s.id, s.kind, Move(m.at.r, m.at.p), m.seen) }

/** The same for the other orders of the stations that fit nearly as well. */
fun othersOf(layout: List<Station>, p: Progress) =
    p.others.take(3).map { o -> layout.zip(o) { s, m -> Station(s.id, s.kind, m) } }
