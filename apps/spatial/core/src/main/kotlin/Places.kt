package io.github.haor.overlap.core

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A busy poster must not crowd out the few points on the wall around it. Take the strongest from
 * every occupied cell before the next in any cell.
 */
internal fun Backdrop.limit(n: Int): Backdrop {
    if (size <= n) return this
    val cells = IntArray(12 * 9)
    val ranks =
        IntArray(size) { i ->
            val x = (12 * places[i][0] / image.width).toInt().coerceIn(0, 11)
            val y = (9 * places[i][1] / image.rows).toInt().coerceIn(0, 8)
            cells[12 * y + x]++
        }
    val keep = places.indices.sortedBy { ranks[it] }.take(n)
    val descriptions = ByteArray(MARK * n)
    keep.forEachIndexed { k, i -> marks.copyInto(descriptions, k * MARK, i * MARK, (i + 1) * MARK) }
    return Backdrop(pose, keep.map { places[it] }, descriptions, image)
}

internal fun Backdrop.moved(by: Move) =
    Backdrop(
        Pose(pose.t, mm(by.r, pose.r), by.at(pose.p), mv(by.r, pose.w), mv(by.r, pose.v)),
        places,
        marks,
        image,
    )

/**
 * Original station views precede unanchored looks. Older surveys contain only the first kind. Keep
 * the distinction across the unchanged survey interface.
 */
internal class ViewSet(val direct: Int, views: List<Backdrop>) : List<Backdrop> by views

val List<Backdrop>.directCount
    get() = (this as? ViewSet)?.direct ?: size

/** A measured view must not promote earlier room-only views to station evidence. */
internal fun List<Backdrop>.withStation(view: Backdrop): List<Backdrop> {
    val n = directCount
    return ViewSet(n + 1, take(n) + view + drop(n))
}

/** The extra directions share the lock and the byte budget of BackdropMemory. */
internal class WallViews {
    /** Counts only. No pose or description leaves the room. */
    data class Learning(
        var offered: Int = 0,
        var few: Int = 0,
        var near: Int = 0,
        var station: Int = 0,
        var moved: Int = 0,
        var late: Int = 0,
    ) {
        fun line(kept: Int): String {
            // Include views displaced by better ones in either bank.
            val limit = offered - kept - few - near - station - moved - late
            return "learn: offered=$offered kept=$kept station=$station near=$near " +
                "moved=$moved late=$late few=$few limit=$limit"
        }
    }

    private val walls = ArrayList<Backdrop>()

    val views
        get() = walls.toList()

    fun clear() = walls.clear()

    fun copyFrom(other: WallViews) {
        walls.clear()
        walls.addAll(other.walls)
    }

    fun remove(pose: Pose) = walls.removeAll { it.pose === pose }

    private fun neighbour(b: Backdrop) = nearest(b, walls)

    fun wants(pose: Pose, log: Learning? = null): Boolean {
        val distance = walls.minOfOrNull { gap(it.pose, pose) } ?: return true
        if (!(distance > .30)) {
            if (log != null) log.near++
            return false
        }
        return walls.size < MOST_VIEWS || distance > walls.minOf(::neighbour)
    }

    fun add(back: Backdrop, log: Learning? = null) {
        if (!wants(back.pose, log)) return
        if (walls.size >= MOST_VIEWS) walls -= walls.minWith(compareBy(::neighbour, { it.size }))
        walls += back.limit(WALL_POINTS)
    }

    /** A group covers the direction of a station, including what lies beside it. */
    fun combine(
        bodies: List<Move>,
        shifts: List<Leap.Jump>,
        groups: List<MutableList<Backdrop>>,
    ): List<List<Backdrop>> {
        if (groups.isEmpty()) return groups
        val direct = groups.map { it.size }
        for (b in walls) {
            val forward = mv(b.pose.r, FORWARD)
            val k = bodies.indices.minBy { angle(forward, sub(bodies[it].p, b.pose.p)) }
            groups[k] += b
        }
        return groups.mapIndexed { k, group ->
            var count = 0
            val views =
                group.mapIndexedNotNull { i, b ->
                    var v = b
                    for (s in shifts) {
                        if (b.pose.t <= s.from) v = v.moved(s.by ?: return@mapIndexedNotNull null)
                    }
                    if (i < direct[k]) count++
                    v
                }
            ViewSet(count, views)
        }
    }

    companion object {
        /** Compare gaze a metre ahead as well as position. Rolling the head adds no coverage. */
        private fun gap(a: Pose, b: Pose) =
            hypot(norm(sub(a.p, b.p)), norm(sub(mv(a.r, FORWARD), mv(b.r, FORWARD))))

        private fun nearest(b: Backdrop, views: List<Backdrop>) =
            views.minOf { if (it === b) Double.POSITIVE_INFINITY else gap(b.pose, it.pose) }

        /**
         * Later looks can extend the map only off the station axes. They can never serve as the
         * station evidence that anchors another extension.
         */
        internal fun extend(
            groups: List<List<Backdrop>>,
            bodies: List<Move>,
            fresh: Backdrop,
            log: Learning? = null,
        ): List<List<Backdrop>>? {
            val forward = mv(fresh.pose.r, FORWARD)
            val k = bodies.indices.minBy { angle(forward, sub(bodies[it].p, fresh.pose.p)) }
            if (angle(forward, sub(bodies[k].p, fresh.pose.p)) < STATION_CONE) {
                if (log != null) log.station++
                return null
            }
            val views = groups.flatten()
            val distance = nearest(fresh, views)
            if (distance <= .30) {
                if (log != null) log.near++
                return null
            }
            val group = groups[k]
            val walls = groups.flatMap { it.drop(it.directCount) }
            val full = group.size >= 2 * MOST_VIEWS
            val excess = views.sumOf { it.size } + fresh.size - Stored.MAX_POINTS
            // Preserve every station view. A dense cluster, even around a station, can spare
            // its least distinct wall for a direction that the survey does not cover.
            val remove =
                if (full || walls.size >= MOST_VIEWS || excess > 0) {
                    // Older rooms can already have more than one bank of unanchored views.
                    val candidates = if (full) group.drop(group.directCount) else walls
                    val closest =
                        candidates
                            .filter { it.size >= excess }
                            .minWithOrNull(compareBy({ nearest(it, views) }, { it.size }))
                            ?: return null
                    if (distance <= nearest(closest, views)) return null
                    closest
                } else null
            return groups.mapIndexed { i, g ->
                val kept = if (remove == null || remove !in g) g else g - remove
                when {
                    i == k -> ViewSet(g.directCount, kept + fresh)
                    kept !== g -> ViewSet(g.directCount, kept)
                    else -> g
                }
            }
        }

        const val STATION_CONE = 50
        private const val MOST_VIEWS = 16
        const val WALL_POINTS = 225
        const val RESERVED = WALL_POINTS * MOST_VIEWS
        private val FORWARD = vec(.0, .0, -1.0)
    }
}

/**
 * A visit without an outline. Gravity fixes two angles. Independent structures or viewpoints must
 * explain the remaining angle and translation, with evidence outside a single plane.
 */
class Places internal constructor(private val rig: Rig) {
    private val finder = Backdrops(rig)
    private val base = norm(rig.offset)

    internal class Look(
        val pose: Pose,
        val by: Move,
        val turn: Double,
        val shift: Double,
        val eye: DoubleArray,
    ) {
        var independent = false
        /** A small cluster or a single plane can identify a map but cannot place the room. */
        var needsMap = false
        var reach = .0
        var mirrors = BooleanArray(0)
        val needsTurn
            get() = mirrors.any { it }

        fun mightShareGlass(other: Look) = mirrors.indices.any { mirrors[it] && other.mirrors[it] }
    }

    internal class Point(
        val at: DoubleArray,
        val ray: DoubleArray,
        val noise: Double,
        val span: Double = .0,
    ) {
        val range = norm(ray)
    }

    private fun Solid.point(i: Int): Point {
        val ray = sub(at[i], center)
        return Point(at[i], ray, .001 * sqrt(large[i]) * norm(ray))
    }

    internal class Pairing(val a: Point, val b: Point, val score: Double)

    /**
     * Both stereo readings must have a unique partner. A second copy in another view is tested
     * separately, even if it looks less like the new picture.
     */
    private fun matches(a: Solid, b: Solid): List<Pairing> {
        val owner = IntArray(b.at.size)
        val top = IntArray(b.at.size)
        val choices = IntArray(a.at.size) { -1 }
        val quality = DoubleArray(a.at.size)
        for (i in a.at.indices) {
            var best = 0
            var next = 0
            var jBest = -1
            for (j in b.at.indices) {
                var s = 0
                for (k in 0 until MARK) s += a.marks[i * MARK + k] * b.marks[j * MARK + k]
                if (s > top[j]) {
                    top[j] = s
                    owner[j] = i
                }
                if (s > best) {
                    next = best
                    best = s
                    jBest = j
                } else if (s > next) next = s
            }
            val ratio = (62500.0 - best) / max(1.0, 62500.0 - next)
            if (best > .82 * 62500 && ratio < .72) {
                choices[i] = jBest
                quality[i] = ratio
            }
        }
        return choices.indices
            .mapNotNull { i ->
                val j = choices[i]
                if (j < 0 || owner[j] != i) null else Pairing(a.point(i), b.point(j), quality[i])
            }
            .sortedBy { it.score }
    }

    /**
     * Two horizontal chords give a seed. Score it across the lines of sight: the range from a
     * stereo pair is much less certain than the direction.
     */
    private fun seed(pairs: List<Pairing>, pivot: DoubleArray): DoubleArray? {
        var best = 0
        var q: DoubleArray? = null
        val n = min(24, pairs.size)
        for (i in 0 until n) for (j in 0 until i) {
            val a = sub(pairs[i].a.at, pairs[j].a.at)
            val b = sub(pairs[i].b.at, pairs[j].b.at)
            val span = hypot(a[0], a[2])
            if (span < .4 || abs(hypot(b[0], b[2]) - span) > .25) continue
            val turn = atan2(a[2] * b[0] - a[0] * b[2], a[0] * b[0] + a[2] * b[2])
            val c = cos(turn)
            val s = sin(turn)
            val p = sub(pairs[i].a.at, pivot)
            val y = pairs[i].b.at
            val x0 = y[0] - c * p[0] - s * p[2]
            val y0 = y[1] - p[1]
            val z0 = y[2] + s * p[0] - c * p[2]
            var votes = 0
            for (m in pairs) {
                val u = m.a.at[0] - pivot[0]
                val v = m.a.at[2] - pivot[2]
                val dx = c * u + s * v + x0 - m.b.at[0]
                val dy = m.a.at[1] - pivot[1] + y0 - m.b.at[1]
                val dz = -s * u + c * v + z0 - m.b.at[2]
                val d = m.b.ray
                val along = (dx * d[0] + dy * d[1] + dz * d[2]) / m.b.range
                val across = dx * dx + dy * dy + dz * dz - along * along
                if (
                    abs(along) < .12 * m.b.range * m.b.range &&
                        across < .0016 * m.b.range * m.b.range
                )
                    votes++
            }
            if (votes > best) {
                q = doubleArrayOf(turn, x0, y0, z0)
                best = votes
            }
        }
        return q.takeIf { best >= Backdrops.LEAST }
    }

    internal class Reference(val pairs: List<Pairing>, val station: DoubleArray?)

    /**
     * Different memories of the same new corner give a longer baseline. Match.refine checks both
     * old disparities before it uses the intersection of the sight lines.
     */
    private fun refine(views: Sequence<Reference>): List<Reference> {
        val groups = HashMap<DoubleArray, Backdrops.Match>()
        val rows =
            views
                .map { view ->
                    val rays =
                        view.pairs.map { pair ->
                            val a = pair.a
                            val b = pair.b
                            // The current cloud shares the same position object across all views.
                            val previous = groups[b.at]
                            val m =
                                Backdrops.Match(
                                    a.at.copyOf(),
                                    a.ray,
                                    sub(a.at, a.ray),
                                    sub(b.at, b.ray),
                                    unit(b.ray),
                                    a.noise * a.noise / (a.range * a.range),
                                    previous,
                                    previous?.point ?: groups.size,
                                )
                            groups[b.at] = m
                            m
                        }
                    view to rays
                }
                .toList()
        return rows.map { (view, rays) ->
            val pairs =
                view.pairs.mapIndexed { i, pair ->
                    val hit = rays[i]
                    val first = groups.getValue(pair.b.at)
                    if (first.previous == null) return@mapIndexed pair
                    hit.refine(first, base)
                    if (!hit.wideBaseline) return@mapIndexed pair
                    val ray = sub(hit.x, hit.center)
                    val a = Point(hit.x, ray, pair.a.noise * norm(ray) / pair.a.range, hit.span)
                    Pairing(a, pair.b, pair.score)
                }
            Reference(pairs, view.station)
        }
    }

    private class Fit(
        val look: Look,
        val inliers: List<Pairing>,
        val station: DoubleArray?,
        val pairs: List<Pairing>,
    )

    private fun fit(pairs: List<Pairing>, pose: Pose, station: DoubleArray?): Fit? {
        if (pairs.size < Backdrops.LEAST) return null
        val pivot = sub(pairs.first().a.at, pairs.first().a.ray)
        val q = seed(pairs, pivot) ?: return null
        val h = DoubleArray(16)
        val g = DoubleArray(4)
        val good = ArrayList<Pairing>()
        val axes = Array(4) { i -> DoubleArray(3) { if (it + 1 == i) 1.0 else .0 } }
        var root: DoubleArray
        for (step in 0..9) {
            val r = rot(.0, q[0], .0)
            h.fill(.0)
            g.fill(.0)
            good.clear()
            for (m in pairs) {
                val a = mv(r, m.a.ray)
                val b = m.b.ray
                val e = DoubleArray(3) { a[it] + q[it + 1] - m.b.at[it] }
                // Invert the isotropic angular noise plus one depth variance along each
                // ray with two rank-one updates. Disparity noise comes from both eyes.
                val va = m.a.noise * m.a.noise
                val vb = m.b.noise * m.b.noise
                val v = va + vb
                val baseline = max(base * base, m.a.span * dot(a, a))
                val u = mul(a, 1 / sqrt(dot(a, a) + v * baseline / (2 * va)))
                val l = add(b, u, -dot(b, u))
                val w = mul(l, 1 / sqrt(dot(l, b) + v * base * base / (2 * vb)))
                fun metric(x: DoubleArray, y: DoubleArray) =
                    (dot(x, y) - dot(x, u) * dot(y, u) - dot(x, w) * dot(y, w)) / v
                val z = metric(e, e)
                if (z < 12) good += m
                val scale = if (step < 3) 100.0 else 4.0
                if (z > 25 * scale) continue
                val weight = 1 / (1 + z / scale)
                axes[0][0] = a[2]
                axes[0][2] = -a[0]
                for (i in 0..3) {
                    g[i] += weight * metric(axes[i], e)
                    for (j in 0..3) h[4 * i + j] += weight * metric(axes[i], axes[j])
                }
            }
            root = cholesky(h, 4) ?: return null
            val d = back(root, 4, g)
            for (i in 0..3) q[i] -= d[i]
        }
        if (good.size < Backdrops.LEAST) return null
        val r = rot(.0, q[0], .0)
        val by = Move(r, sub(q.copyOfRange(1, 4), mv(r, pivot)))
        val at = sub(pose.p, by.at(pivot))
        // Evaluate the covariance at the new head, not at the origin of either map.
        val l = cholesky(h, 4) ?: return null
        val shared = max(1.0, good.size / 16.0)
        fun variance(vararg axis: Double) = shared * dot(axis, back(l, 4, axis))
        val turn = sqrt(variance(1.0, .0, .0, .0))
        val shift =
            sqrt(
                variance(at[2], 1.0, .0, .0) +
                    variance(.0, .0, 1.0, .0) +
                    variance(-at[0], .0, .0, 1.0)
            )
        return Fit(Look(pose, by, turn, shift, pivot), good, station, pairs)
    }

    /**
     * A turn around the mount can leave its matches in place but move the hands. Split the
     * original matches before the fit selects its inliers. Alternating by match quality gives
     * both halves strong seeds. A lone reference must agree as well as two separate looks.
     */
    private fun consistentHalves(f: Fit): Boolean {
        val old = f.look.by.back().at(f.look.pose.p)
        val (a, b) =
            List(2) { half ->
                val pairs = f.pairs.filterIndexed { i, _ -> i % 2 == half }
                fit(pairs, f.look.pose, null)?.look?.by ?: return false
            }
        return Recall.agree(norm(sub(a.at(old), b.at(old))), turnAbout(a.r, b.r))
    }

    /**
     * One poster can explain any number of good matches. Combine stereo disparity with parallax
     * between visits to test whether the room has depth beyond a single plane.
     */
    private fun depth(fit: Fit): Boolean {
        val by = fit.look.by
        val rows =
            fit.inliers.map { m ->
                val r = unit(m.b.ray)
                val u = mv(by.r, unit(m.a.ray))
                val eyes = sub(by.at(sub(m.a.at, m.a.ray)), sub(m.b.at, m.b.ray))
                val parallax = cross(u, eyes)
                val span = base * base + dot(parallax, parallax)
                val inverse = (base * base / m.b.range + dot(parallax, cross(u, r))) / span
                val sd = hypot(m.a.noise / m.a.range, m.b.noise / m.b.range) / sqrt(span)
                doubleArrayOf(r[0], r[1], r[2], inverse, sd)
            }
        var normal = DoubleArray(3)
        var outside = 0
        repeat(5) { step ->
            val h = DoubleArray(9)
            val g = DoubleArray(3)
            outside = 0
            for (d in rows) {
                val error = (dot(normal, d) - d[3]) / d[4]
                if (abs(error) > 3) outside++
                val weight = 1 / (d[4] * d[4] * (if (step == 0) 1.0 else 1 + error * error))
                for (i in 0..2) {
                    g[i] += weight * d[i] * d[3]
                    for (j in 0..2) h[3 * i + j] += weight * d[i] * d[j]
                }
            }
            normal = back(cholesky(h, 3) ?: return false, 3, g)
        }
        return outside >= max(5, rows.size / 10)
    }

    /**
     * Two points give the hypothesis. For a random permutation of the rest, the expected number of
     * correctly assigned sets of k further points is 1/k!. Allow for every trial, and count
     * overlapping bearings only once.
     */
    private fun convincing(f: Fit, trials: Int): Boolean {
        val kept = ArrayList<Pairing>()
        var chance = trials.toDouble()
        for (p in f.inliers) {
            fun close(a: Point, b: Point): Boolean {
                val angle = 3 * (a.noise / a.range + b.noise / b.range)
                return dot(a.ray, b.ray) > a.range * b.range * (1 - angle * angle / 2)
            }
            if (kept.any { close(it.a, p.a) || close(it.b, p.b) }) continue
            kept += p
            if (kept.size > 2) chance /= kept.size - 2
            if (chance < .001) return true
        }
        return false
    }

    /**
     * Check the spread in metres in the scene itself. An empty ceiling or the cropped edge of a
     * wall says nothing against the rest of the view.
     */
    private fun spread(f: Fit): Boolean {
        val points = f.inliers
        val direction = points.map { unit(it.a.ray) }.reduce { a, b -> add(a, b) }
        val across = unit(vec(direction[2], .0, -direction[0]))
        fun span(axis: DoubleArray): Double {
            val p = points.map { dot(axis, it.a.ray) }.sorted()
            val n = max(2, p.size / 10)
            return p[p.size - n] - p[n - 1]
        }
        val height = span(vec(.0, 1.0, .0))
        val width = span(across)
        return max(height, width) > 2 * ARM && min(height, width) > ARM / 2
    }

    /**
     * The photograph can include a stationary mount next to moving glass or furniture. Also require
     * matches on the housing or its immediate support in both views.
     */
    private fun atMount(f: Fit, probe: Probe): Boolean {
        val station = f.station ?: return false
        val target = f.look.by.at(station)
        fun near(p: Point, body: DoubleArray): Boolean {
            val delta = sub(body, p.at)
            val along = dot(delta, p.ray) / p.range
            val across = dot(delta, delta) - along * along
            val radius = .20
            return across < radius * radius && abs(along) < radius + 2 * p.noise * p.range / base
        }
        val support = f.inliers.count { near(it.a, station) && near(it.b, target) }
        probe.mount = max(probe.mount, support)
        return support >= 3
    }

    private fun anchored(f: Fit, probe: Probe): Boolean {
        if (!atMount(f, probe)) return false
        // Check the separation between the two structures, independent of head height.
        val y = f.inliers.map { it.a.at[1] }.sorted()
        val enough = max(Backdrops.LEAST, y.size / 6)
        val split = (enough..y.size - enough).maxBy { y[it] - y[it - 1] }
        return y[split] - y[split - 1] > ARM / 2 &&
            y[(split + y.size) / 2] - y[split / 2] > 1.5 * ARM
    }

    /**
     * A moving vertical mirror carries a whole virtual room, including the floor. Test which planes
     * could separate all marks from real camera positions. A mount beyond the glass need not be
     * visible. Two looks can rule out a common pane.
     */
    private fun mirrors(anchors: List<DoubleArray>, fits: List<Fit>): BooleanArray {
        val marks = fits.flatMap { it.inliers }.distinctBy { it.b.at }.map { it.a }
        val needed = max(3, marks.size / 20)
        return BooleanArray(180) { i ->
            val x = sin(i * PI / 90)
            val z = cos(i * PI / 90)
            fun along(v: DoubleArray) = x * v[0] + z * v[2]
            val edge = anchors.maxOf(::along)
            var inside = 0
            for (p in marks) {
                val margin = .02 * p.range + 2 * p.noise * abs(along(p.ray)) / base
                if (along(p.at) + margin < edge && ++inside >= needed) break
            }
            inside < needed
        }
    }

    /** One probe, including early exits before the first usable picture. No image or pose. */
    class Probe {
        var reason = "camera"
        var light: Int? = null
        var left = 0
            internal set

        var right = 0
            internal set

        var points = 0
            internal set

        var matches = 0
            internal set

        var support = 0
            internal set

        var mount = 0
            internal set

        var rival = 0
            internal set

        var sd: Double? = null
            internal set

        /** Only for a look that waits for the map: how far the map would put the head elsewhere. */
        var map = "-"
            internal set

        fun stop(why: String): Nothing? {
            reason = why
            return null
        }

        fun line(seconds: Double): String {
            val elapsed = "%.3f".format(Locale.ROOT, seconds)
            val error = sd?.let { "%.1fmm".format(Locale.ROOT, it * 1000) } ?: "-"
            return "recall view: station=false room=$reason points=$points eyes=$left/$right " +
                "matches=$matches support=$support rival=$rival mount=$mount light=${light ?: "-"} sd=$error map=$map after=${elapsed}s"
        }
    }

    internal fun see(
        memory: List<List<Backdrop>>,
        scene: Backdrop,
        probe: Probe,
        known: Known,
        rivals: List<BackdropMemory.Rival>,
    ): List<Look> {
        val current = finder.solid(scene)
        val anchors = memory.flatten().map { it.pose.p }
        val views =
            memory.indices.asSequence().flatMap { k ->
                val old = memory[k]
                old.asSequence().mapIndexed { i, b ->
                    val body =
                        if (i < old.directCount && k in known.seen) known.bodies[k].p else null
                    Reference(matches(finder.solid(b), current), body)
                }
            }
        val unlisted =
            rivals.asSequence().flatMap { group ->
                group.views.asSequence().map { Reference(matches(finder.solid(it), current), null) }
            }
        return locate(scene.pose, views, probe, anchors, unlisted)
    }

    /** The same solver can replay matched rays without either picture. */
    internal fun locate(
        pose: Pose,
        views: Sequence<Reference>,
        probe: Probe,
        anchors: List<DoubleArray>,
        unlisted: Sequence<Reference> = emptySequence(),
    ): List<Look> {
        var trials = 0
        val fits =
            refine(views)
                .mapNotNull { ref ->
                    val pairs = ref.pairs
                    probe.matches = max(probe.matches, pairs.size)
                    val n = min(24, pairs.size)
                    trials += n * (n - 1) / 2
                    fit(pairs, pose, ref.station)
                }
                .sortedByDescending { it.inliers.size }
                .toList()
        probe.support = fits.firstOrNull()?.inliers?.size ?: 0
        probe.reason = if (probe.matches < MIN) "matches" else "support"
        val plausible = fits.filter { convincing(it, trials) }
        val best = plausible.firstOrNull { it.inliers.size >= MIN } ?: return emptyList()
        val head = pose.p
        val old = best.look.by.back().at(head)
        fun competes(f: Fit): Boolean {
            val off = norm(sub(f.look.by.at(old), head))
            val yaw = abs(turnAbout(best.look.by.r, f.look.by.r))
            val other = off + ARM * yaw > .05 || yaw > .02
            if (other) probe.rival = max(probe.rival, f.inliers.size)
            return other
        }
        for (f in fits) {
            if (competes(f)) {
                // A narrow view cannot identify the room on its own. It can still
                // contradict a second view of the same physical mount and its surroundings.
                if (f !in plausible) {
                    if (
                        f.inliers.size < MIN ||
                            f.station == null ||
                            !f.station.contentEquals(best.station)
                    )
                        continue
                    if (!atMount(f, probe) || !depth(f)) continue
                }
                probe.reason = "rival"
                return emptyList()
            }
        }
        val witnesses = ArrayList<Fit>()
        var direct = false
        fun atHeight(f: Fit) = abs(f.look.eye[1] - old[1]) <= .8
        probe.reason = "height"
        for (f in plausible) {
            if (f.inliers.size < MIN || !atHeight(f)) continue
            probe.reason = "coverage"
            if (!spread(f)) continue
            probe.reason = "plane"
            if (!depth(f)) continue
            val look = f.look
            // The strongest fit may be narrow. A wider but weaker one must not
            // place the room outside the agreement expected of two measurements.
            val off = norm(sub(look.by.at(old), head))
            val turn = abs(turnAbout(best.look.by.r, look.by.r))
            if (!Recall.agree(off, turn)) {
                probe.reason = "disagree"
                return emptyList()
            }
            // A nearby view can show the mount without providing another viewpoint.
            if (!direct) direct = anchored(f, probe)
            if (witnesses.size < 2 && witnesses.none { norm(sub(look.eye, it.look.eye)) < .2 }) {
                look.reach = median(DoubleArray(f.inliers.size) { f.inliers[it].b.range })
                witnesses += f
            }
            if (witnesses.size == 2 && direct) break
        }
        if (witnesses.isEmpty()) {
            // Only the winner of the full search may corroborate the map. A lower-ranked
            // reference cannot rescue a winner that failed the height check.
            if (!atHeight(best)) return emptyList()
            // A missing mount may show a second copy of the same detail. It can
            // veto this match, never contribute a correspondence to its fit.
            for (ref in refine(unlisted)) {
                val other = fit(ref.pairs, pose, null) ?: continue
                if (competes(other) && convincing(other, trials)) {
                    probe.reason = "rival"
                    return emptyList()
                }
            }
            return listOf(best.look.apply { needsMap = true })
        }
        val looks = witnesses.map { it.look }
        looks.first().independent = direct && (looks.size == 2 || consistentHalves(witnesses.single()))
        if (!looks.first().independent) {
            val planes = mirrors(anchors, plausible.filter { it.inliers.size >= MIN })
            looks.forEach { it.mirrors = planes }
        }
        return looks
    }

    /** A lazy stereo pair. The caller supplies only poses for which the camera is allowed. */
    class Frame(
        val pose: Pose,
        val floor: Double = Double.NaN,
        val station: Int? = null,
        val cutter: () -> Cutter?,
    )

    class Answer(val pose: Pose, val result: Recall.Result, val pictures: Int, val seconds: Double)

    companion object {
        private const val MIN = 16

        /**
         * Replay independent visits in their own tracking frames. No detections or models are
         * required. A null answer means the room could not be verified.
         */
        @JvmOverloads
        fun replay(
            known: Known,
            survey: List<Frame>,
            visits: List<List<Frame>>,
            onProbe: ((Pose, String) -> Unit)? = null,
        ): List<Answer?> {
            val saved = BackdropMemory()
            val reader = Backdrops(Recall(known).rig)
            for (frame in survey) {
                val pose = frame.pose
                val station = frame.station?.let { known.bodies[it].p }
                if (norm(pose.w) > .5) continue
                if (station == null && !saved.wants(pose)) continue
                if (station != null && !saved.wants(station, pose.p)) continue
                val view =
                    reader.remember(reader.read(pose, frame.cutter() ?: continue)) ?: continue
                if (station == null) saved.add(view) else saved.add(station, view)
            }
            val views = saved.around(known.bodies)
            val floor = survey.lastOrNull { it.floor.isFinite() }?.floor ?: Double.NaN
            return visits.map { frames ->
                val trigger = RecallTrigger(emptyList())
                var search = Recall(known, floor, views)
                var pictures = 0
                for (frame in frames) {
                    if (!search.canPlace || !trigger.due(frame.pose, false, search) { true })
                        continue
                    val cut = frame.cutter() ?: continue
                    trigger.attempted(frame.pose)
                    pictures++
                    search = search.resume()
                    val probe = Probe()
                    val start = System.nanoTime()
                    val result = search.room(reader.read(frame.pose, cut), frame.floor, probe)
                    onProbe?.invoke(frame.pose, probe.line((System.nanoTime() - start) * 1e-9))
                    if (result == null) {
                        trigger.missed()
                        continue
                    }
                    return@map Answer(
                        frame.pose,
                        result,
                        pictures,
                        frame.pose.t - frames.first().pose.t,
                    )
                }
                null
            }
        }
    }
}
