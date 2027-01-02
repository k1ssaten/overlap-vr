package io.github.haor.overlap

import io.github.haor.overlap.core.Layout
import io.github.haor.overlap.core.Listed
import io.github.haor.overlap.core.Shape
import io.github.haor.overlap.core.miss
import io.github.haor.overlap.core.mm
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.sub
import kotlin.math.cos

/**
 * Only a list from this connection belongs to the current SteamVR session. A provisional list can
 * use retained crops, but cannot stop the guide or replace a remembered room.
 */
class StationSession(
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
fun Found.canCheck(now: List<Station>) =
    list.size == now.size && list.indices.all { list[it].id == now[it].id } && fits(now)

/** Crops do not depend on the housing size. SteamVR can report the stations one at a time. */
fun Found.canRefit(now: List<Station>) =
    now.isNotEmpty() && list.count { old -> now.any { it.id == old.id } } >= minOf(2, now.size)

/** Keep the accepted fit and its supporting views through smaller position corrections, m. */
const val CORRECTION_LIMIT = .005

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
fun sameSurvey(a: List<Station>, b: List<Station>, distance: Double = .003): Boolean {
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
fun correctionDeadline(now: Double, previous: Double, stations: Int) =
    minOf(previous, now + if (stations > 2) 120.0 else 60.0)

fun layoutOf(l: List<Station>) = Layout(l.map { Listed(it.id, it.at.r, it.at.p) })

/** The generation of all stations in a list; 0: not known. */
fun kindOf(l: List<Station>) = l.map { it.kind }.filter { it != 0 }.distinct().singleOrNull() ?: 0


enum class Rejection { LIST, ACCURACY }
