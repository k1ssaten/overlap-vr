package io.github.haor.overlap.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

private const val DEG = PI / 180
/** Usual error of a direction, deg, and of the finder's distance, as a part of it. */
private const val AIM = .6
private const val RANGE = .25

/**
 * Where the rays from several head places meet, without the size of the outline. sd: relative error
 * of the distance. size: ln of the finder's distance, which comes from the size, over this one.
 */
internal class Crossing(
    val at: DoubleArray,
    val sd: Double,
    val size: Double,
    val previewSD: Double,
) {
    /** A small object moves across the view faster than a station of the same apparent size. */
    fun matches(s: Spot): Boolean {
        val ray = sub(at, s.o)
        return angle(ray, s.r) < AIM && abs(ln(s.z / norm(ray)) - size) < RANGE
    }
}

/**
 * Everything seen in one direction of the room: some of the pictures, far apart from each other.
 */
internal class Place(first: Spot) {
    val spots = arrayListOf(first)
    var at = add(first.o, first.r, first.z)
    var last = first.sight.pose.t
    var since = last
        private set
    private var watched = .0

    private var intersection: Crossing? = null
    val crossing
        get() = intersection?.takeIf { it.sd < .15 }

    /** Range uncertainty in metres for a sweep with enough parallax to check the PC list. */
    val rangeSD
        get() =
            crossing
                ?.takeIf { spots.size >= Live.MIN_VIEWS }
                ?.let { it.sd * norm(sub(it.at, spots.last().o)) }

    /** How often the precise network saw a clear outline of a station here, and how often not. */
    var clear = 0
    var vague = 0
    var judged = Double.NEGATIVE_INFINITY

    /** A correction invalidated an outline. Keep the request through a join or interruption. */
    var recheck = false

    /** What the precise network has found here; much better than the finder's place. */
    private val exact = ArrayList<Move>()

    /** The shapes that fitted best in those looks. */
    val shapes = ArrayList<Shape>()

    /** Only this much parallax can distinguish the two sizes. */
    private val sizeCrossing
        get() = intersection?.takeIf { it.sd < SURE_SIZE }

    fun away(eye: DoubleArray) = sizeCrossing?.let { norm(sub(it.at, eye)) }

    /** Reconsider the measurements once. Later looks may still correct the drawing. */
    fun misjudged(): Boolean {
        if (sizeChecked || !sharp) return false
        val eye = spots.last().o
        val away = away(eye) ?: return false
        sizeChecked = true
        return !Judge.sameSize(norm(sub(best, eye)), away)
    }

    private var sizeChecked = false

    /**
     * Reads this place again for its size. It stays with the first reading if the second one does
     * not fit the distance better. Reading again is no further vote for a station.
     */
    fun again(read: () -> Unit) {
        val old = reading
        val eye = spots.last().o
        fun error() = away(eye)?.let { abs(ln(norm(sub(best, eye)) / it)) } ?: .0
        val first = error()
        forgetLens()
        shells.putAll(old.shells)
        read()
        if (sharp && error() < first) vague = old.vague else restore(old)
    }

    // Is there already a reading at this range, or do we need another picture?
    private fun matchingLook(): Int? {
        if (shapes.size < 2 || shapes.all { it.generation == shapes.last().generation }) return null
        val eye = spots.last().o
        val away = away(eye) ?: return null
        return exact.indices.lastOrNull { Judge.sameSize(norm(sub(exact[it].p, eye)), away) }
    }

    private var revision: Judge.Seen? = null

    /** A longer sweep can disprove an early reading. Use a fresh picture for the drawing alone. */
    fun redraw(read: () -> Judge.Seen?) {
        if (!sharp || wrong) return
        val eye = spots.last().o
        val away = away(eye) ?: return
        fun fits(at: DoubleArray) = Judge.sameSize(norm(sub(at, eye)), away)
        if (revision?.let { fits(it.at.p) } == true) return
        revision = null
        if (fits(best) || matchingLook() != null) return
        revision = read()?.takeIf { it.blur < Judge.CLEAR && fits(it.at.p) }
        revision?.let { remember(it, spots.last()) }
    }

    // One vote per picture, including a new reading of a stored picture. Keep no image here.
    class Shell(val at: Move, val shape: Shape, val weight: Double)

    private val shells = linkedMapOf<Int, Shell>()

    private fun remember(seen: Judge.Seen, shot: Spot) {
        // Give more weight to a sharp outline and to a larger image of the station.
        // Stepping back cannot improve an earlier picture.
        val uncertainty = shot.z * seen.blur
        shells[shot.sight.id] = Shell(seen.at, seen.shape, 1 / (uncertainty * uncertainty))
    }

    private fun drawnShell(): Shell? {
        if (shells.size < 2 || shells.values.all { it.shape.name == shapes.last().name }) return null
        val centre = sizeCrossing
        val sd = centre?.let { it.sd * norm(sub(it.at, spots.last().o)) }
        fun support(s: Shell): Double {
            if (centre == null || sd == null) return s.weight
            // Compare the fitted centres in room metres. A fixed depth error used to
            // pass the relative size check whenever the user moved far enough away.
            val d = sub(s.at.p, centre.at)
            return s.weight / (sd * sd + dot(d, d))
        }
        // The two shells of a 2.0 support the same size. Only the pictures can tell
        // those shells apart, so another distance estimate cannot change that choice.
        val sizes = shells.values.groupBy { it.shape.generation }
        val size = sizes.values.maxBy { it.sumOf(::support) }
        val variants = size.groupBy { it.shape.name }
        return variants.values.maxBy { it.sumOf(Shell::weight) }.maxBy(Shell::weight)
    }

    /** What the precise network has read here, for a copy of this place. */
    class Reading(
        val exact: List<Move>,
        val shapes: List<Shape>,
        val vague: Int,
        val shells: Map<Int, Shell> = emptyMap(),
    )

    val reading
        get() = Reading(exact.toList(), shapes.toList(), vague, shells.toMap())

    fun restore(r: Reading) {
        replace(r.exact, r.shapes)
        shells.putAll(r.shells)
        vague = r.vague
    }

    fun measured(s: Judge.Seen, shot: Spot? = spots.last()) {
        if (shot != null) remember(s, shot)
        revision = null
        exact += s.at
        shapes += s.shape
    }

    val sharp
        get() = exact.isNotEmpty()

    /** The best place that is known. */
    val best
        get() =
            if (exact.isEmpty()) at
            else DoubleArray(3) { j -> median(DoubleArray(exact.size) { exact[it].p[j] }) }

    /**
     * Much too small or too large for a station at its real distance: a box on the wall or a lamp.
     * Such a thing can lie on the ray at which a listed distance fits.
     */
    val strange
        get() =
            crossing?.let { abs(it.size) > max(OTHER_SIZE, 4 * it.sd) } == true || misfit()

    /**
     * How far the outline of a station is from fitting the distance that the movement shows, as a
     * logarithm. The network only knows the form, and the back of a chair can have it.
     */
    private val sizeError
        get() =
            if (!sharp) null
            else
                crossing?.let {
                    val eye = spots.last().o
                    abs(ln(norm(sub(best, eye)) / norm(sub(it.at, eye))))
                }

    private fun misfit() = sizeError?.let { it > OTHER_KIND + 4 * checkNotNull(crossing).sd } == true

    /** Form, distance and size agree: nothing of half or twice the size can stand there. */
    val confirmed
        get() = sizeError?.let { it + 3 * checkNotNull(crossing).sd < HALF_SIZE } == true

    // Blur can cast doubt on a lone outline. Once two clear readings agree with the
    // distance measured by parallax, only contrary geometry can disprove the station.
    val outlineBalance
        get() = if (clear >= 2 && confirmed) clear else clear - vague

    val wrong
        get() = strange || outlineBalance <= -2

    /** The dots are provisional. Never discard a measured outline or a solver observation. */
    val tooSmall
        get() =
            !sharp &&
                intersection?.let {
                    // Parallax measures inverse distance. Even its lower bound must imply a smaller
                    // object than either generation of station.
                    it.previewSD < .15 && it.size + ln(1 - 4 * it.previewSD) > OTHER_SIZE
                } == true

    /** Keeps what was read as one of these shapes. */
    fun narrow(allowed: Set<String>) {
        revision = null
        shells.clear()
        val good = shapes.indices.filter { shapes[it].name in allowed }
        if (good.size == shapes.size) return
        replace(good.map { exact[it] }, good.map { shapes[it] })
    }

    fun forgetLens() {
        revision = null
        shells.clear()
        exact.clear()
        shapes.clear()
        clear = 0
        vague = 0
        judged = Double.NEGATIVE_INFINITY
    }

    fun take(s: Spot) {
        val dt = s.sight.pose.t - last
        if (dt > 0 && dt <= Guide.GAP) watched += dt
        last = s.sight.pose.t
        keep(s)
        at = meet(spots)
        intersection = cross()
    }

    /** Pictures from the same station that had begun a place of their own. */
    fun take(other: Place) {
        // The precise network starts from the finder's distance and can stay near a wrong one.
        // What it found from one side must also lie where the looks from the other side point.
        recheck = recheck || other.recheck
        val mine = agreed(other.spots)
        val others = other.agreed(spots)
        val drawn =
            shells.filterValues { agrees(it.at, other.spots) } +
                other.shells.filterValues { agrees(it.at, spots) }
        val firm = mine.map { exact[it] } + others.map { other.exact[it] }
        val names = mine.map { shapes[it] } + others.map { other.shapes[it] }
        val whole = firm.size == exact.size + other.exact.size
        val all = (spots + other.spots).sortedBy { it.sight.pose.t }
        spots.clear()
        for (s in all) keep(s)
        at = meet(spots)
        intersection = cross()
        last = max(last, other.last)
        since = min(since, other.since)
        // The two groups can overlap in time.
        watched = max(watched, other.watched)
        val sharp = clear + other.clear
        val blurred = vague + other.vague
        val looked = max(judged, other.judged)
        replace(firm, names)
        shells.putAll(drawn)
        if (whole) {
            clear = sharp
            vague = blurred
            judged = looked
        }
    }

    private fun agreed(looks: List<Spot>) = exact.indices.filter { agrees(exact[it], looks) }

    private fun agrees(at: Move, looks: List<Spot>) =
        looks.sumOf { s -> angle(sub(at.p, s.o), s.r).let { it * it } } < 4 * AIM * AIM * looks.size

    private fun replace(places: List<Move>, names: List<Shape>) {
        forgetLens()
        exact += places
        shapes += names
        clear = places.size
    }

    fun sharesPicture(other: Place): Boolean {
        val ids = spots.map { it.sight.id }.toSet()
        return other.spots.any { it.sight.id in ids }
    }

    /**
     * The finder's distance is rough. From another side the same station can then seem to be
     * another one, until one point explains the looks at both.
     */
    fun same(other: Place): Boolean {
        if (sharesPicture(other)) return false
        val x = meet(spots + other.spots)
        return listOf(spots, other.spots).all { l ->
            l.sumOf { s ->
                val v = sub(x, s.o)
                val aim = angle(v, s.r) / AIM
                val range = ln(norm(v) / s.z) / RANGE
                aim * aim + range * range
            } < 2 * l.size
        }
    }

    /** Where the looks meet. A direction tells much more than the finder's distance. */
    private fun meet(looks: List<Spot>): DoubleArray {
        val m = DoubleArray(9)
        val v = DoubleArray(3)
        for (s in looks) {
            val across = s.score / (AIM * DEG * s.z).let { it * it }
            val along = s.score / (RANGE * s.z).let { it * it }
            for (i in 0..2) for (j in 0..2) {
                val a = (along - across) * s.r[i] * s.r[j] + if (i == j) across else 0.0
                m[3 * i + j] += a
                v[i] += a * (s.o[j] + s.r[j] * s.z)
            }
        }
        return back(cholesky(m, 3)!!, 3, v)
    }

    private fun cross(): Crossing? {
        if (spots.size < 4) return null
        var x = at
        var root = DoubleArray(0)
        repeat(3) {
            val m = DoubleArray(9)
            val v = DoubleArray(3)
            for (s in spots) {
                val w = 1 / (RAY * DEG * max(.3, norm(sub(x, s.o)))).let { it * it }
                for (i in 0..2) for (j in 0..2) {
                    val a = w * ((if (i == j) 1.0 else .0) - s.r[i] * s.r[j])
                    m[3 * i + j] += a
                    v[i] += a * s.o[j]
                }
            }
            for (i in 0..2) m[4 * i] += 1e-3
            root = cholesky(m, 3) ?: return null
            x = back(root, 3, v)
        }
        if (spots.any { dot(sub(x, it.o), it.r) < .3 }) return null
        val aim = sqrt(spots.sumOf { s -> angle(sub(x, s.o), s.r).let { it * it } } / spots.size)
        val line = sub(x, spots.last().o)
        val far = norm(line)
        val along = mul(line, 1 / far)
        val scale = sqrt(dot(along, back(root, 3, along)))
        val sd = scale * max(1.0, aim / RAY) / far
        // The guide can use the measured repeatability of a ray. The solver keeps its
        // larger allowance for systematic errors.
        val preview = scale * (max(.06, aim) / RAY) / far
        return Crossing(x, sd, spots.sumOf { ln(it.z / norm(sub(x, it.o))) } / spots.size, preview)
    }

    private fun keep(s: Spot) {
        if (spots.isEmpty()) spots += s
        else if (s.sight.pose.t - spots.last().sight.pose.t < .15) {
            if (s.score > spots.last().score) spots[spots.size - 1] = s
        } else spots += s
        if (spots.size > KEEP) {
            var drop = 0
            var least = 1e9
            for (i in 0 until spots.size - 2) {
                val first = spots[i]
                val next = spots[i + 1]
                val distance = norm(sub(first.o, next.o))
                // Compare sharpness only for nearby views. Keep the width of the sweep.
                val close = distance < Guide.SIDE / 3
                val a = if (close) first.quality else first.score
                val b = if (close) next.quality else next.score
                val m =
                    distance +
                        .02 * min(1.0, next.sight.pose.t - first.sight.pose.t) +
                        .05 * min(a, b)
                if (m < least) {
                    least = m
                    drop = if (a < b) i else i + 1
                }
            }
            spots.removeAt(drop)
        }
    }

    /** Points for being a station: good scores count, weak ones hardly. */
    val worth
        get() = spots.sumOf { max(0.0, it.score - .3) }

    fun spotted(): Spotted {
        val measured = best
        val match = matchingLook()
        val revised = revision?.takeUnless { it.shape.name == shapes.last().name }
        val outline = revised?.at ?: match?.let { exact[it] }
        val shape = revised?.shape ?: shapes.getOrNull(match ?: shapes.lastIndex)
        // Keep the guide's centre. Only a change of shell calls for a different turn.
        val shell = if (sharp) drawnShell()?.takeUnless { it.shape.name == shape?.name } else null
        val across = side(at, spots.map { it.o })
        // Two clear looks stop the judge, and they can have a wrong distance, most of all before
        // the lens is known. That outline slides off the station with every step. For the preview
        // alone, follow the directions of all pictures. One stray direction cannot win a majority.
        val crossed =
            sharp &&
                spots.size >= 4 &&
                2 * spots.count {
                    angle(sub(at, it.o), it.r) < angle(sub(measured, it.o), it.r)
                } >= spots.size
        return Spotted(
            measured,
            worth,
            across,
            last,
            if (sharp)
                Move(
                    shell?.at?.r ?: outline?.r ?: exact.last().r,
                    if (crossed) at else outline?.p ?: measured,
                )
            else null,
            shell?.shape ?: shape,
            spots.size == KEEP,
            needsStill = spots.count { it.calm } < Live.MIN_VIEWS / 2,
            heads = if (sharp) spots.map { it.sight.pose.p } else emptyList(),
            watched = watched,
            confirmed = confirmed,
        )
    }

    private companion object {
        const val KEEP = 14
        /** The same point seen from two places of the head, deg. Measured: .06. */
        const val RAY = .25
        /** Relative error of a distance that can tell the two sizes of stations apart. */
        const val SURE_SIZE = .03
        /**
         * The kinds of stations and an oblique view explain less than .45. Keep a margin: after 8 cm
         * of movement a real station had .50. What is left between them, [confirmed] decides.
         */
        const val OTHER_SIZE = .6
        /** A 2.0 that is read as a 1.0 seems up to .13 farther away. */
        const val OTHER_KIND = .25
        /** Well below ln 2. A side step of 30 cm can show this up to 7 m from the station. */
        const val HALF_SIZE = .45
    }
}
