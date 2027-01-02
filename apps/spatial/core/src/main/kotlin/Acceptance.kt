package io.github.haor.overlap.core

import io.github.haor.overlap.core.Live.Companion.FIRM
import io.github.haor.overlap.core.Live.Companion.MAX_SD
import io.github.haor.overlap.core.Live.Companion.MIN_VIEWS
import io.github.haor.overlap.core.Live.Companion.PLAIN
import io.github.haor.overlap.core.Live.Companion.VAGUE
import io.github.haor.overlap.core.Live.Phase
import io.github.haor.overlap.core.Live.Result
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sign
import kotlin.math.sqrt

private const val DEG = PI / 180

/**
 * The fit keeps the listed distance exactly, even for a stale list. Check the two centres measured
 * separately before the fit. A common range bias changes their distance much more than the
 * inclination of the line between them.
 */
internal fun changedPair(
    listed: DoubleArray,
    fitted: DoubleArray,
    observed: DoubleArray,
    log: MutableList<String>? = null,
): Boolean {
    fun slope(v: DoubleArray) = atan2(v[1], hypot(v[0], v[2]))
    val difference = abs(norm(observed) - norm(listed))
    val expected = slope(listed)
    val change = slope(fitted) - expected
    // The finder need not have seen the stations in list order.
    val other = if (dot(fitted, observed) < 0) -slope(observed) else slope(observed)
    val independent = (other - expected) * sign(change)
    log?.add(
        "pair: distance error %.0f/100 mm, slope change %.2f/0.7 deg, same direction %.2f/0.5 deg"
            .format(difference * 1000, abs(change) / DEG, independent / DEG)
    )
    return difference >= .1 && abs(change) >= .7 * DEG && independent > .5 * DEG
}

/**
 * The PC's up and the listed directions cannot be this far off. A few pictures alone can be: such
 * an answer is not taken, but it still counts against the others with more slack.
 */
internal fun Live.odd(q: DoubleArray, slack: Double = 1.0) =
    hypot(q[1], q[2]) > 2 * DEG * slack ||
        (6 until 6 + 3 * layout.size).any { (it - 6) % 3 != 1 && abs(q[it]) > 2.6 * DEG * slack }

/**
 * Three non-collinear centres constrain even the turn about a pair. Check them without using the
 * listed orientations or the network's outlines.
 */
private fun Live.triangleAtHand(r: Result, head: DoubleArray): Double? {
    val q = r.solution.q
    val full = r.seen.indices.filter { r.seen[it] >= MIN_VIEWS }
    if (full.size < 3 || r.seen.indices.count { Solver.largest(q, 6 + 3 * it) > 2.6 } > 1)
        return null
    val fitted = full.map { stationPlace(q, layout, it) }
    val rays = sight.witnesses
    val measured = fitted.map { p -> rays.singleOrNull { it.confirms(p) }?.at ?: return null }
    if (measured.distinct().size != full.size) return null
    val first = fitted.first()
    val line = sub(fitted.maxBy { norm(sub(it, first)) }, first)
    if (fitted.none { norm(cross(line, sub(it, first))) > .5 * norm(line) }) return null
    fun points(p: List<DoubleArray>) = p.map { Move(Move.NONE.r, it) }
    val change = settle(points(fitted), points(measured), arm = .0)
    if (fitted.indices.any { norm(sub(change.at(fitted[it]), measured[it])) >= 2 * MAX_SD })
        return null
    return norm(sub(change.at(head), head)) + ARM * norm(turnOf(change.r))
}

private fun Live.bodyYaw(q: DoubleArray, k: Int): Double {
    val i = 6 + 3 * k
    return mv(layout.stations[k].r, vec(q[i], q[i + 1], q[i + 2]))[1]
}

/** A moved station can turn the whole fit. Then both bodies have to turn back. */
private fun Live.wrongTurns(q: DoubleArray, full: List<Int>, log: MutableList<String>?): Boolean {
    val turns = full.map { bodyYaw(q, it) }
    // Each yaw has a 3 degree prior. Allow three standard deviations of their difference and
    // of their mean. A correct answer in a real room has -4.5 and -1.8 degrees each time.
    val difference = 9 * sqrt(2.0) * DEG
    val mean = 9 / sqrt(turns.size.coerceAtLeast(1).toDouble()) * DEG
    log?.add(
        "body yaw: ${turns.joinToString("/") { "%.2f".format(it / DEG) }} deg, same way >2 and mean >%.2f, pair difference >%.2f"
            .format(mean / DEG, difference / DEG)
    )
    // No rotation of the room can account for opposite turns of the two bodies.
    if (layout.size == 2 && turns.size == 2 && abs(turns[0] - turns[1]) > difference) return true
    return abs(turns.average()) > mean &&
        (turns.all { it > 2 * DEG } || turns.all { it < -2 * DEG })
}

private fun Live.wrongSpacing(q: DoubleArray, log: MutableList<String>?): Boolean {
    if (layout.size != 2) return false
    val line = layout.stations[1].p
    val generation = shape?.generation ?: return false
    val centres =
        spotted.filter { it.body != null && it.worth > FIRM && it.shape?.generation == generation }
    if (centres.size != 2) {
        log?.add("pair: no independent check (${centres.size} centres)")
        return false
    }
    return changedPair(line, mv(worldTurn(q), line), sub(centres[1].at, centres[0].at), log)
}

/** A depth bias can rotate a close pair about its centre in every picture alike. */
private fun Live.wideEnough(
    r: Result,
    full: List<Int>,
    head: DoubleArray,
    log: MutableList<String>?,
): Boolean {
    val points = full.map { stationPlace(r.solution.q, layout, it) }
    for (i in points.indices) for (j in 0 until i) {
        val a = points[i]
        val b = points[j]
        val span = hypot(a[0] - b[0], a[2] - b[2])
        val needed = (norm(sub(a, head)) + norm(sub(b, head))) / 4
        log?.add(
            "width ${full[j]+1}/${full[i]+1}: %.2f m, need >0.5 and (>=%.2f or side >=%.2f m)"
                .format(span, needed, Guide.SIDE)
        )
        // Within the PC's same-place tolerance the two names are not reliable anchors.
        if (span <= .5) continue
        // Limit the leverage of a range error to two at the user's position.
        if (span >= needed || side(full[i]) >= Guide.SIDE || side(full[j]) >= Guide.SIDE)
            return true
    }
    return false
}

internal enum class Need(val label: String) {
    OUTLINES("outlines"),
    NEWEST("newest picture"),
    PICTURES("pictures"),
    HALVES("halves"),
    VARIANCE("variance"),
    WIDTH("width"),
    TILT("tilt"),
    TURNS("body turns"),
    SPACING("station spacing and height"),
    CLARITY("clear outlines"),
    EVIDENCE("own evidence"),
}

/** What the answer still lacks. The log tells it when a measurement does not end. */
internal fun Live.missing(
    r: Result,
    lost: Int,
    stable: Int,
    log: MutableList<String>? = null,
): List<Need> {
    // The published pose can be adjusted for gravity. Test and report the original fit.
    val q = r.solution.q
    // Two stations are enough; a third may be hidden or switched off.
    val full = r.seen.indices.filter { r.seen[it] >= 4 }
    val head = r.used.maxBy { it.second.pose.t }.second.pose.p
    val out = ArrayList<Need>()
    fun need(ok: Boolean, what: Need) {
        if (!ok) out += what
    }
    need(phase == Phase.ALIGNED, Need.OUTLINES)
    need(lost == 0, Need.NEWEST)
    need(full.count { r.seen[it] >= MIN_VIEWS } >= 2, Need.PICTURES)
    need(halves[0] < .3 && halves[1] < 20, Need.HALVES)
    // With nearby stations, a small turn at the pair can move the user a long way.
    val variance = r.solution.horizontalVariance(head)
    log?.add(
        "checks: $phase, lost $lost/0, seen ${r.seen.joinToString(" ") { "$it/${Guide.PICTURES}" }}, need $MIN_VIEWS each at two stations, stable $stable/5 (<4 mm), halves <0.3 deg and <20 mm, horizontal sd %.1f/<30 mm, blur <${VAGUE} px"
            .format(sqrt(variance) * 1000)
    )
    log?.add(
        "hand spread from fit only: %.1f mm"
            .format((r.solution.handSpread(head) ?: Double.NaN) * 1000)
    )
    log?.add(
        "raw tilt: world %.2f/2 deg, bodies %s/2.6 deg"
            .format(
                hypot(q[1], q[2]) / DEG,
                r.seen.indices.joinToString("/") { "%.2f".format(Solver.largest(q, 6 + it * 3)) },
            )
    )
    need(variance < MAX_SD * MAX_SD, Need.VARIANCE)
    need(wideEnough(r, full, head, log), Need.WIDTH)
    val tilted = odd(q)
    // A doubtful order cannot earn an exception. Check the slope of a pair or
    // the independent placement of a triangle against the same hand budget.
    val tiltError =
        if (tilted && margin >= PLAIN && !odd(q, 1.3)) {
            if (layout.size == 2) r.solution.tiltAtHand(layout, head) else triangleAtHand(r, head)
        } else null
    if (tilted)
        log?.add(
            "tilt at hand: ${tiltError?.let { "%.1f mm".format(1000 * it) } ?: "unconfirmed"}, need tilt + 2 sd <60 mm"
        )
    need(!tilted || tiltError != null && tiltError + 2 * sqrt(variance) < 2 * MAX_SD, Need.TILT)
    need(!wrongTurns(q, full, log), Need.TURNS)
    need(!wrongSpacing(q, log), Need.SPACING)
    need(full.all { r.blur[it] < VAGUE }, Need.CLARITY)
    // The listed distance can fit a station and any small thing behind or below it.
    val own = r.seen.indices.map { k -> if (k in full) evidence(q, k) ?: "none" else "-" }
    log?.add("own evidence: ${own.joinToString()}")
    need(own.count { it != "-" && it != "none" } >= 2, Need.EVIDENCE)
    return out
}

sealed interface LateAnswer {
    class Ready(val progress: Progress) : LateAnswer
    object Accuracy : LateAnswer
    object ListMismatch : LateAnswer
}

/** A rigid fit cannot test the listed spacing. Check it against the two separate outlines. */
internal fun Live.judgeLate(r: Result?, needs: List<Need>): LateAnswer {
    // Missing or blurred views alone say nothing about the station list.
    if (needs.any { it == Need.TILT || it == Need.TURNS || it == Need.SPACING || it == Need.EVIDENCE })
        return LateAnswer.ListMismatch
    if (layout.size != 2) return LateAnswer.Accuracy
    // The guide's last preview can predate the reread with the listed generation.
    val generation = shape?.generation
    val centres =
        sight.places.filter {
            it.sharp && !it.wrong && it.worth > FIRM &&
                (generation == null || it.shapes.last().generation == generation)
        }
    if (centres.size != 2) return LateAnswer.Accuracy
    val spacing = abs(norm(sub(centres[0].best, centres[1].best)) - norm(layout.stations[1].p))
    // Allow for range bias. Correct lists can differ by over 120 mm.
    if (spacing >= .15) return LateAnswer.ListMismatch
    if (
        r == null || needs.singleOrNull() != Need.HALVES || margin < PLAIN ||
            !(halves[0] < 1 && halves[1] < 20 && hypot(r.q[1], r.q[2]) < Live.LEVEL)
    )
        return LateAnswer.Accuracy
    val known = known() ?: return LateAnswer.Accuracy
    val variance = known.initialVariance ?: return LateAnswer.Accuracy
    val sd = known.handSpread ?: return LateAnswer.Accuracy
    if (!(variance < .020 * .020 && sd < .040)) return LateAnswer.Accuracy

    // A stale pair can also rotate about its midpoint. Both fitted bodies turn back together.
    // Charge half the spacing discrepancy and the shared turn at the user's hands.
    val q = r.solution.q
    val yaw = (bodyYaw(q, 0) + bodyYaw(q, 1)) / 2
    val middle = mul(add(stationPlace(q, layout, 0), stationPlace(q, layout, 1)), .5)
    val head = r.used.maxBy { it.second.pose.t }.second.pose.p
    val reach = hypot(norm(sub(head, middle)), HAND_DISTANCE)
    val risk = hypot(sd, hypot(spacing / 2, yaw * reach))
    if (!(risk < 2 * MAX_SD)) return LateAnswer.Accuracy
    val limited = known.limited(maxOf(LOST_SD, risk))
    return LateAnswer.Ready(
        surveyProgress(this, steady = true, surveyed = true, late = true, known = limited)
    )
}
