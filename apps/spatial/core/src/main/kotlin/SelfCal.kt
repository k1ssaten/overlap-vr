package io.github.haor.overlap.core

import java.util.concurrent.CompletableFuture
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.math.tan

/** Calibrate the cameras from fixed room points, without a known distance to any of them. */
object SelfCal {
    enum class Decision {
        /** No clear improvement over the current model. */
        KEEP,
        /** Valid angular observations but insufficient metric parallax. Never persist these. */
        LOCAL,
        /** The current model disagrees with the room. Wait for more views before confirming. */
        WAIT,
        /** The measured projection is better supported than the starting camera. */
        REFIT,
    }

    /** The first 33 entries use Rig units. Entry 33 is the right minus left exposure time (s). */
    class Estimate
    internal constructor(
        val rig: Rig,
        val skew: Double,
        internal val covariance: Array<DoubleArray>,
        /** Joint RMS displacement of the centre ray at 2.5 metres. */
        val spread: Double,
        internal val originSD: Double,
        internal val directionSD: Double,
        val before: Double,
        val after: Double,
        val used: Int,
        val held: Int,
        val decision: Decision,
        /** A plausible estimate can bound risk without being safe to adopt. */
        internal val supported: Boolean = decision != Decision.WAIT,
        internal val translated: Boolean = true,
        /** The saved projection is contradicted, even if no replacement can be certified. */
        internal val contradicted: Boolean = false,
        /** Only for detecting an identical online prefix within this visit. */
        internal val frames: Int = 0,
        /** Random per measurement, shared by its prefix and its full survey. */
        internal val visitId: Long = java.util.concurrent.ThreadLocalRandom.current().nextLong(),
    ) {
        val sd = DoubleArray(N) { sqrt(covariance[it][it]) }

        /** An independent visit can reduce uncertainty even when its mean hardly changes. */
        val verified
            get() = decision == Decision.KEEP || decision == Decision.REFIT

        // The same mount error moves the ray origin and rotates its direction. Recover
        // their cross term from the joint displacement at the reference range.
        internal fun atRange(metres: Double): Double {
            val origin = originSD * originSD
            val direction = directionSD * directionSD
            val cross = (spread * spread - origin) / 2.5 - 2.5 * direction
            return sqrt(max(.0, origin + metres * (cross + metres * direction)))
        }

        // A turn of the mount can cancel a shift of the principal point. Propagate
        // the full joint covariance to the horizontal location of the central ray.
        val horizontalSD by lazy { horizontal(rig, covariance, 2.2) }

        internal fun information(): Array<DoubleArray> {
            // The optical centres, magnification and installation belong to the device.
            // Keep their joint precision. Strap load and exposure timing can change each
            // visit, so add process variance only along the corresponding physical axes.
            val c = DoubleArray(N * N) { covariance[it / N][it % N] }
            val angle = .04 * PI / 180
            for (i in 24..26) c[i * N + i] += angle * angle
            for (i in 30..33) c[i * N + i] += .001 * .001
            val l = checkNotNull(cholesky(c, N))
            return Array(N) { i -> back(l, N, DoubleArray(N).also { it[i] = 1.0 }) }
        }
    }

    internal class Point(
        val frame: Int,
        val eye: Int,
        val u: Double,
        val v: Double,
        val scale: Double = 1.0,
    )

    /** Cameras known less well than this are no better than the design values, m at 2.5 m. */
    internal const val SPREAD = .02
    private const val N = 34
    private const val NOISE = .65
    private const val CUT = 2.0
    private val poseSD = doubleArrayOf(.0005, .0005, .0005, .001, .001, .001)
    private const val BASE = .0636
    private const val HEIGHT = PH * STRETCH

    // PIE rectification uses the rendered field of view, not the sensor query.
    internal fun nominal(): DoubleArray {
        val n = DoubleArray(N)
        val half = 35.2 * PI / 180
        val turn = 5 * PI / 180
        for (i in listOf(0, 9)) {
            n[i] = PW / (tan(half - turn) + tan(half + turn))
            n[i + 1] = HEIGHT / (2 * tan(half))
            n[i + 2] = PW * .5
            n[i + 3] = HEIGHT * .5
        }
        n[21] = -BASE * .5
        n[23] = -.05
        n[27] = BASE
        return n
    }

    // Keep a weakly observed parameter near its design value. Each head pose has one error,
    // shared by both eyes and all the points in the frame.
    private val lens = doubleArrayOf(18.0, 18.0, 12.0, 12.0, .025, .05, .035, .002, .002)
    private val prior =
        lens +
            lens +
            doubleArrayOf(
                .012,
                .012,
                .012,
                .004,
                .004,
                .01,
                .009,
                .009,
                .009,
                .0004,
                .0004,
                .0004,
                .003,
                .008,
                .008,
                .003,
            )

    // With no validating observations, the unknown centre and mounting angles retain
    // their design uncertainty. A small outline residual cannot reduce this term.
    internal fun designSpread(metres: Double, f: Double = nominal()[0]): Double {
        return sqrt(
            2 * prior[21] * prior[21] +
                prior[23] * prior[23] +
                2 * metres * metres * (prior[18] * prior[18] + prior[2] * prior[2] / (f * f))
        )
    }

    /**
     * Run on a worker with stereo views from one tracking origin. Only selected frames are read. A
     * null result means too few reliable observations to compare the cameras.
     */
    fun estimate(frames: List<Pair<Pose, Cutter>>, current: Rig? = null): Estimate? {
        val picked = choose(frames.map { it.first }).map { frames[it] }
        val reader = Backdrops(current?.reference() ?: Rig.design())
        val scenes = picked.map { (p, cut) -> reader.read(p, cut) }
        return fit(scenes.map { it.pose }, tracks(scenes), current)
    }

    private fun match(a: Scene.Points, b: Scene.Points, stereo: Boolean): IntArray {
        if (a.o.isEmpty() || b.o.isEmpty()) return IntArray(0)
        val base = sub(b.o.first(), a.o.first())
        val across = if (stereo) .07 else .025
        val reach = norm(base) / .5 + across
        val own = IntArray(b.ray.size) { -1 }
        val low = IntArray(b.ray.size) { Int.MAX_VALUE }
        val found = IntArray(a.ray.size) { -1 }
        for ((p, x) in a.ray.withIndex()) {
            val plane = cross(x, base)
            val limit = across * norm(plane)
            var best = Int.MAX_VALUE
            var next = Int.MAX_VALUE
            var match = -1
            for ((q, y) in b.ray.withIndex()) {
                if (dot(x, y) < 1 - .5 * reach * reach || abs(dot(plane, y)) > limit) continue
                var d = 0
                // The distance can only grow. Stop once neither the reverse
                // match nor either of the two forward choices can change.
                val stop = maxOf(low[q], next)
                for (k in 0 until MARK) {
                    val delta = a.marks[p * MARK + k] - b.marks[q * MARK + k]
                    d += delta * delta
                    if (d >= stop) break
                }
                if (d < low[q]) {
                    own[q] = p
                    low[q] = d
                }
                if (d < best) {
                    next = best
                    best = d
                    match = q
                } else if (d < next) next = d
            }
            // The descriptors have length 250. Reject both weak and ambiguous matches.
            if (best < 250 * 250 / 2 && best < .7 * next) found[p] = match
        }
        for ((p, q) in found.withIndex()) if (q >= 0 && own[q] != p) found[p] = -1
        return found
    }

    private fun neighbours(views: List<Scene>, i: Int) =
        (0 until i).sortedBy { norm(sub(views[i].pose.r, views[it].pose.r)) }.take(3)

    /**
     * A view only looks back. Its stereo pair and its three neighbours in the full sweep are
     * known as soon as it arrives. A shorter online selection can have different neighbours.
     * Key by the actual projected eyes, never their indices in a selection.
     */
    internal class Matches {
        private val projected = LinkedHashMap<Scene, Scene>()
        private val pairs = HashMap<Pair<Scene.Points, Scene.Points>, IntArray>()

        fun add(source: Scene, view: Scene) {
            projected[source] = view
            val views = projected.values.toList()
            val left = view.eyes[0]
            val right = view.eyes[1]
            pairs[left to right] = match(left, right, true)
            for (i in neighbours(views, views.lastIndex)) {
                val other = views[i].eyes[0]
                pairs[left to other] = match(left, other, false)
            }
        }

        operator fun get(source: Scene) = projected[source]

        operator fun get(a: Scene.Points, b: Scene.Points) = pairs[a to b]
    }

    // Stereo alone cannot observe the mounting angle. Join the same marks across head poses.
    // Do not use Backdrops.remember: it already assumes the two eyes are aligned.
    internal fun tracks(
        views: List<Scene>,
        matches: Matches? = null,
        active: () -> Boolean = { true },
        stereo: (DoubleArray) -> Unit = {},
    ): List<List<Point>> {
        val eyes = views.flatMap { it.eyes }
        val start = eyes.runningFold(0) { s, b -> s + b.places.size }
        val parent = IntArray(start.last()) { it }
        fun root(i: Int): Int {
            var a = i
            while (parent[a] != a) {
                parent[a] = parent[parent[a]]
                a = parent[a]
            }
            return a
        }
        fun connect(i: Int, j: Int) {
            val a = eyes[i]
            val b = eyes[j]
            if (a.o.isEmpty() || b.o.isEmpty()) return
            val pair = i / 2 == j / 2
            val found = matches?.get(a, b) ?: match(a, b, pair)
            val shifts = if (pair) ArrayList<Double>() else null
            for ((p, q) in found.withIndex()) if (q >= 0) {
                parent[root(start[i] + p)] = root(start[j] + q)
                shifts?.add(a.places[p][0] - b.places[q][0])
            }
            if (shifts != null) stereo(shifts.toDoubleArray())
        }
        for (i in views.indices) {
            if (!active()) return emptyList()
            connect(2 * i, 2 * i + 1)
            for (j in neighbours(views, i)) connect(2 * i, 2 * j)
        }
        val groups = HashMap<Int, MutableList<Point>>()
        for ((i, eye) in eyes.withIndex()) for ((j, p) in eye.places.withIndex()) {
            val k = root(start[i] + j)
            groups.getOrPut(k) { ArrayList() } += Point(i / 2, i % 2, p[0], p[1], p[2])
        }
        return groups.values.filter { t ->
            t.size >= 3 && t.distinctBy { 2 * it.frame + it.eye }.size == t.size
        }
    }

    // A turn about the vertical cannot measure the installation yaw. The vertical
    // in head coordinates changes with pitch and roll. Only the horizontal part of
    // the translation rotates under a yaw error. Compare both at the spread range.
    internal fun choose(poses: List<Pose>, limit: Int = 24): List<Int> {
        if (poses.size <= limit) return poses.indices.toList()
        val dist = DoubleArray(poses.size) { Double.POSITIVE_INFINITY }
        val slow = DoubleArray(poses.size) { 1 / (1 + dot(poses[it].w, poses[it].w)) }
        val chosen = ArrayList<Int>()
        var next = poses.indices.maxBy { slow[it] }
        repeat(limit) {
            val p = poses[next]
            chosen += next
            for ((i, a) in poses.withIndex()) {
                if (dist[i] < .0) continue
                val d = sub(a.p, p.p)
                val r = sub(a.r, p.r)
                val tip = r[3] * r[3] + r[4] * r[4] + r[5] * r[5]
                val lateral = (d[0] * d[0] + d[2] * d[2]) / (2.5 * 2.5)
                val gap = lateral + tip + dot(r, r) * .05
                dist[i] = minOf(dist[i], gap * slow[i])
            }
            dist[next] = -1.0
            next = dist.indices.maxBy { dist[it] }
        }
        return chosen.sorted()
    }

    internal fun fit(
        poses: List<Pose>,
        tracks: List<List<Point>>,
        current: Rig? = null,
        skew: Double = current?.skew ?: .0,
        previous: Estimate? = null,
        visitId: Long = java.util.concurrent.ThreadLocalRandom.current().nextLong(),
        active: () -> Boolean = { true },
    ): Estimate? {
        if (previous?.visitId == visitId) return previous
        if (poses.size < 3 || tracks.size < 30) return null
        val test = tracks.filterIndexed { i, _ -> i % 5 == 0 }
        val train = tracks.filterIndexed { i, _ -> i % 5 != 0 }.map { Track(it) }
        val size = N + 6 * poses.size
        val design = current?.reference() ?: Rig.design()
        val image = design.image
        val q = design.n.copyOf(size)
        q[33] = design.skew
        val information = previous?.information()
        if (previous != null) {
            previous.rig.n.copyInto(q)
            q[33] = previous.skew
        }
        val origin = q.copyOf()
        val bias = current?.sizeBias ?: 1.0
        // Use the idle crop workers for the full sweep. Fixed partitions and a fixed
        // reduction order keep the answer independent of scheduling and processor count.
        val blocks = if (poses.size > LensSurvey.ONLINE && previous == null) 3 else 1
        val parts = Array(blocks) { Equations(size) }
        val eq = parts[0]
        var count = 0
        var lower = DoubleArray(0)
        for (pass in 0..7) {
            if (!active()) return null
            val rig = Rig(q, bias, image = image)
            val cutoff = max(CUT, 16.0 / (1 shl pass))
            fun accumulate(part: Int): Int {
                val block = parts[part]
                block.clear()
                var kept = 0
                for (i in part until train.size step parts.size) {
                    if (train[i].add(poses, rig, q, block, cutoff).isFinite()) kept++
                }
                return kept
            }
            if (blocks == 1) count = accumulate(0)
            else {
                val jobs =
                    Array(blocks - 1) { i ->
                        CompletableFuture.supplyAsync({ accumulate(i + 1) }, Outlines.workers)
                    }
                try {
                    count = accumulate(0)
                } finally {
                    CompletableFuture.allOf(*jobs).join()
                }
                for (i in jobs.indices) {
                    count += jobs[i].join()
                    eq.merge(parts[i + 1])
                }
            }
            if (!eq.valid || count < 24) return null
            for (i in q.indices) {
                if (i < N && information != null) {
                    for (j in 0 until N) {
                        val w = information[i][j]
                        if (j <= i) eq.h[i * size + j] += w
                        eq.g[i] += w * (q[j] - origin[j])
                    }
                    continue
                }
                val sd = if (i < N) prior[i] else poseSD[(i - N) % 6]
                eq.h[i * size + i] += 1 / (sd * sd)
                eq.g[i] += (q[i] - origin[i]) / (sd * sd)
            }
            lower = cholesky(eq.h, size) ?: return null
            if (pass == 7) break
            val step = back(lower, size, eq.g)
            for (i in q.indices) q[i] -= step[i]
            if (!q.all(Double::isFinite)) return null
        }
        val covariance =
            Array(N) { i -> back(lower, size, DoubleArray(size).also { it[i] = 1.0 }).copyOf(N) }
        val full = q.copyOf(N)
        if (previous == null) simplify(q, origin, covariance)
        // Keep the uncertainty of the full model, including the cost of using the simpler one.
        for (i in 0 until N) for (j in 0 until N) covariance[i][j] +=
            (q[i] - full[i]) * (q[j] - full[j])
        val (position, direction, spread) = spread(q, covariance, image)
        val rig = Rig(q.copyOf(33), bias, q[33], image)
        val original = ArrayList<Int>()
        val fitted = ArrayList<Int>()
        val before =
            errors(
                    poses,
                    test,
                    current ?: Rig(origin, bias, image = image),
                    if (current == null) .0 else skew,
                    original,
                )
                .first
        val (after, still) = errors(poses, test, rig, q[33], fitted)
        val old = median(before)
        val now = median(after)
        // Require a gain above one feature's localisation noise as well as a three-sigma
        // majority of independent tracks. Small differences can reverse in the next recording.
        fun beats(pixels: DoubleArray, score: Double = median(pixels)) =
            score * score > now * now + NOISE * NOISE &&
                after.indices.count { after[it] < pixels[it] } >
                    (test.size + 3 * sqrt(test.size.toDouble())) * .5
        // Live can correct a small horizontal offset each time. Give the old cameras
        // that correction on the test tracks, using only the training fit to predict it.
        fun shiftSuffices(previous: Rig): Boolean {
            val shift = EyeShift(rightX(rig) - rightX(previous), .0, .0)
            return !shift.disagrees(null) &&
                !beats(errors(poses, test, shift.applyTo(previous), skew).first)
        }
        // A false link can dominate the median for both cameras. Compare the same
        // held-out tracks in both directions. Ties and links far from both projections
        // cannot vote. A repeat can resolve a coherent change below one pixel.
        val n = test.size.toDouble()
        val quarter = n * .25 + 3 * sqrt(n * .25 * .75)
        val half = (n + 3 * sqrt(n)) * .5
        fun spans(indices: List<Int>): Boolean {
            val frames = indices.flatMap { test[it] }.map { it.frame }.distinct()
            return frames.size >= 3 &&
                frames.any { i ->
                    frames.any { j -> norm(sub(poses[i].p, poses[j].p)) >= Guide.SIDE }
                }
        }
        fun wins(a: DoubleArray, b: DoubleArray, margin: Double) =
            a.indices.filter { a[it] < CUT && a[it] + margin < b[it] }
        val margin = if (previous == null) NOISE else .0
        val better = wins(after, before, margin)
        val worse = wins(before, after, margin)
        val decisive = 3 * sqrt((better.size + worse.size).toDouble())
        val gain = better.size - worse.size
        // A small change in convergence can move depth before it dominates the
        // per-track vote. Test that one physical direction in the joint covariance.
        // The independent tracks must also prefer the change.
        val changed =
            previous != null &&
                gain > 0 &&
                (gain > decisive || disparityChanged(previous, rig, covariance))
        val improved = if (previous == null) beats(before, old) else changed
        val majority = still > half
        val supported = still > n / 3 + sqrt(2 * n) && improved
        // For a first profile require independent gains across a full sweep. For a
        // repeat, require the same static population and motion for either winning lens.
        val recovered =
            previous == null &&
                !majority &&
                !supported &&
                still > quarter &&
                better.size >= N &&
                gain > decisive &&
                spans(better)
        val chosen = if (changed) fitted else original
        val stable =
            if (previous == null) majority || supported || recovered
            else chosen.size > half || chosen.size > quarter && chosen.size >= N && spans(chosen)
        // Without a metric translation, a biased baseline can scale an entire room.
        val translated =
            poses.indices.any { i ->
                (0 until i).any { j -> norm(sub(poses[i].p, poses[j].p)) >= norm(design.offset) }
            }
        val physical =
            listOf(0, 1, 9, 10).all { q[it] / design.n[it] in .75..1.25 } &&
                q[27] in 0.05..0.08 &&
                abs(q[25]) < .08
        val decision =
            when {
                !physical ||
                    !stable ||
                    !now.isFinite() ||
                    (improved || recovered) && !improves(before, after) ||
                    previous == null && !recovered && now * now > old * old + NOISE * NOISE ->
                    Decision.WAIT
                // Rotation and stereo can identify relative magnification much better than
                // the design even when the absolute installation is ambiguous. Rebuild the
                // rays for this visit only. Keep the weak directions in the covariance.
                (!translated || spread >= SPREAD) &&
                    spread < designSpread(2.5, design.n[0]) &&
                    (improved || recovered) -> Decision.LOCAL
                !translated || !(spread < SPREAD) -> Decision.WAIT
                changed || recovered -> Decision.REFIT
                !improved -> Decision.KEEP
                current != null && shiftSuffices(current) -> Decision.KEEP
                else -> Decision.REFIT
            }
        // A minority can confirm the existing projection without justifying an
        // update to the mean or precision of the device's static components.
        if (
            previous != null &&
                decision == Decision.KEEP &&
                (!majority || original.size <= half || -gain > decisive)
        )
            return Estimate(
                previous.rig,
                previous.skew,
                previous.covariance,
                previous.spread,
                previous.originSD,
                previous.directionSD,
                old,
                old,
                count,
                test.size,
                decision,
                frames = poses.size,
                visitId = visitId,
            )
        return Estimate(
            rig,
            q[33],
            covariance,
            spread,
            position,
            direction,
            old,
            now,
            count,
            test.size,
            decision,
            physical && now.isFinite() && (stable || now < CUT && still > n / 4),
            translated,
            changed,
            poses.size,
            visitId,
        )
    }

    // Correspondence at the centre of the left picture, at the same range as spread.
    private fun rightX(rig: Rig): Double {
        val p = rig.ray(rig.image.width * .5, rig.image.rows * .5, 0)
        val q = tv(rig.between, sub(mul(p, 2.5), rig.offset))
        val uv = DoubleArray(2)
        rig.project(q[0], q[1], q[2], 1, uv, 0)
        return uv[0]
    }

    // Convergence, focal length and principal point are strongly correlated.
    // Compare the resulting disparity, not any one camera parameter. Under the
    // unchanged-lens hypothesis, using the sum of variances is conservative:
    // the repeat already shares some information with the saved profile.
    private fun disparityChanged(
        previous: Estimate,
        rig: Rig,
        covariance: Array<DoubleArray>,
    ): Boolean {
        fun variance(lens: Rig, cov: Array<DoubleArray>): Double {
            val x = rightX(lens)
            val g = DoubleArray(N)
            for (i in lens.n.indices) {
                val step = prior[i] * 1e-4
                val n = lens.n.copyOf().also { it[i] += step }
                g[i] = (rightX(Rig(n, lens.sizeBias, image = lens.image)) - x) / step
            }
            return g.indices.sumOf { g[it] * dot(cov[it], g) }
        }
        val dx = rightX(rig) - rightX(previous.rig)
        return dx * dx >
            9 * (variance(previous.rig, previous.covariance) + variance(rig, covariance))
    }

    // Hold optional lens terms at design values unless the full fit needs them jointly.
    // Correlated terms such as principal point and mounting angle must move together.
    private fun simplify(q: DoubleArray, mean: DoubleArray, covariance: Array<DoubleArray>) {
        val c = Array(N) { covariance[it].copyOf(N) }
        fun test(indices: List<Int>) {
            val m = indices.size
            val h = DoubleArray(m * m) { c[indices[it / m]][indices[it % m]] }
            val l = cholesky(h, m) ?: return
            val delta = DoubleArray(m) { q[indices[it]] - mean[indices[it]] }
            val v = back(l, m, delta)
            if (dot(v, delta) > m + 3 * sqrt(2.0 * m)) return
            val b = Array(N) { i -> DoubleArray(m) { c[i][indices[it]] } }
            for (i in 0 until N) {
                q[i] -= dot(v, b[i])
                val row = back(l, m, b[i])
                for (j in 0 until N) c[i][j] -= dot(row, b[j])
            }
        }
        test((4..8) + (13..17))
        test((27..29).toList())
        test((0..3) + (9..12))
    }

    private fun centre(n: DoubleArray, image: ImageSize): DoubleArray {
        val r = Rig(n, 1.0, image = image)
        val left = r.ray(image.width * .5, image.rows * .5, 0)
        val right = mv(r.between, r.ray(image.width * .5, image.rows * .5, 1))
        val position = add(r.place, mv(r.mount, r.offset), .5)
        val direction = mul(mv(r.mount, add(left, right)), .5)
        return position + direction + add(position, direction, 2.5)
    }

    private fun horizontal(lens: Rig, cov: Array<DoubleArray>, range: Double): Double {
        fun x(n: DoubleArray) = centre(n, lens.image).let { it[0] + range * it[3] }
        val at = x(lens.n)
        val g = DoubleArray(N)
        for (i in lens.n.indices) {
            val step = prior[i] * 1e-4
            g[i] = (x(lens.n.copyOf().also { it[i] += step }) - at) / step
        }
        return sqrt(max(.0, g.indices.sumOf { g[it] * dot(cov[it], g) }))
    }

    // The trace includes horizontal variance. The UI must not add the same yaw twice.
    private fun spread(q: DoubleArray, cov: Array<DoubleArray>, image: ImageSize): DoubleArray {
        val at = centre(q, image)
        val j = Array(9) { DoubleArray(N) }
        for (k in 0 until N) {
            val step = prior[k] * 1e-4
            val delta = sub(centre(q.copyOf().also { it[k] += step }, image), at)
            for (i in j.indices) j[i][k] = delta[i] / step
        }
        return DoubleArray(3) { k ->
            sqrt(
                (0..2).sumOf { axis ->
                    val a = j[k * 3 + axis]
                    a.indices.sumOf { i -> a[i] * dot(cov[i], a) }
                }
            )
        }
    }

    // A majority counts signs, not the cost of a wrong change. Both lenses must
    // face the same tracks, including those which only one of them explains.
    internal fun improves(before: DoubleArray, after: DoubleArray): Boolean {
        if (median(after) > median(before)) return false
        fun loss(e: Double) = minOf(CUT * CUT, e * e)
        return before.indices.sumOf { loss(before[it]) - loss(after[it]) } > 0
    }

    // Never use the pose corrections from the fit to score held-out points.
    internal fun errors(
        poses: List<Pose>,
        tracks: List<List<Point>>,
        rig: Rig,
        skew: Double,
        fixed: MutableList<Int>? = null,
    ): Pair<DoubleArray, Int> {
        val q = DoubleArray(N + 6 * poses.size)
        q[33] = skew
        var still = 0
        val pixels =
            DoubleArray(tracks.size) {
                val t = Track(tracks[it])
                val e = t.add(poses, rig, q, null, CUT)
                if (t.still) {
                    still++
                    fixed?.add(it)
                }
                e
            }
        return pixels to still
    }

    private class Ray(val p: Point, val pose: Pose, val rig: Rig, q: DoubleArray) {
        private val delay = rig.late(p.u, p.v) + (p.eye - .5) * q[33]
        private val at = N + 6 * p.frame
        val head = add(add(pose.p, pose.v, delay), q.copyOfRange(at + 3, at + 6))
        val left = rig.camera(pose, 0, q, at, delay)
        val camera =
            if (p.eye == 0) left
            else Camera(mm(left.r, rig.between), add(left.o, mv(left.r, rig.offset)))
        private val d = rig.ray(p.u, p.v, p.eye)
        private val x = d[0] / d[2]
        private val y = d[1] / d[2]
        private val index = 9 * p.eye
        private val headAxes = mm(left.r, transpose(rig.mount))
        val planes =
            arrayOf(
                mul(mv(camera.r, vec(1.0, .0, -x)), rig.n[index]),
                mul(mv(camera.r, vec(.0, 1.0, -y)), rig.n[index + 1]),
            )

        // The pose was not adjusted on a held-out track. Propagate its error into the pixel.
        fun variance(j: DoubleArray): Double {
            var sum = NOISE * NOISE * p.scale
            for (k in poseSD.indices) {
                val u = j[at + k] * poseSD[k]
                sum += u * u
            }
            return sum
        }

        // Differentiate at the prediction. Using the noisy observation here systematically
        // moves the inferred focal lengths and camera centre towards the measurement errors.
        fun row(
            j: DoubleArray,
            axis: Int,
            ray: DoubleArray,
            rho: Double,
            projected: DoubleArray,
        ): DoubleArray {
            val x = projected[0] / projected[2]
            val y = projected[1] / projected[2]
            val xx = x * x
            val yy = y * y
            val r2 = xx + yy
            val n = rig.n
            val f = n[index + axis]
            val u = if (axis == 0) x else y
            val k = n[index + 4]
            val b = n[index + 5]
            val c = n[index + 6]
            val p1 = n[index + 7]
            val p2 = n[index + 8]
            val gain = 1 + r2 * (k + r2 * (b + r2 * c))
            val slope = 2 * k + r2 * (4 * b + 6 * r2 * c)
            val xy = slope * x * y + 2 * (p1 * x + p2 * y)
            val dx = if (axis == 0) gain + slope * xx + 2 * p1 * y + 6 * p2 * x else xy
            val dy = if (axis == 1) gain + slope * yy + 6 * p1 * y + 2 * p2 * x else xy
            val a = mul(mv(camera.r, vec(dx, dy, -dx * x - dy * y)), f / projected[2])
            val t = if (axis == 0) 2 * x * y else r2 + 2 * yy
            val w = if (axis == 0) r2 + 2 * xx else 2 * x * y
            j[index + axis] = u * gain + p1 * t + p2 * w
            j[index + 2 + axis] = 1.0
            j[index + 4] = f * u * r2
            j[index + 5] = j[index + 4] * r2
            j[index + 6] = j[index + 5] * r2
            j[index + 7] = f * t
            j[index + 8] = f * w
            // The head, left eye and right eye turn about different points.
            val move = mul(a, -rho)
            val turn = cross(a, add(ray, sub(camera.o, head), rho))
            turn.copyInto(j, at)
            move.copyInto(j, at + 3)
            tv(left.r, cross(a, add(ray, sub(camera.o, left.o), rho))).copyInto(j, 18)
            tv(headAxes, move).copyInto(j, 21)
            if (p.eye == 1) {
                tv(camera.r, cross(a, ray)).copyInto(j, 24)
                tv(left.r, move).copyInto(j, 27)
            }
            val time = dot(pose.w, turn) + dot(pose.v, move)
            j[30] = time
            j[31] = time * (p.u / rig.image.width - .5)
            j[32] = time * (p.v / rig.image.rows - .5)
            j[33] = time * (p.eye - .5)
            return a
        }
    }

    // Represent a point by two image coordinates in the first camera and inverse depth.
    // A distant wall still constrains the angles, even when its distance is very uncertain.
    private class Track(private val points: List<Point>) {
        var still = false
            private set

        private val weights = DoubleArray(points.size) { 1.0 / points[it].scale }

        fun add(
            poses: List<Pose>,
            rig: Rig,
            q: DoubleArray,
            eq: Equations?,
            cutoff: Double,
        ): Double {
            val rays = points.map { Ray(it, poses[it.frame], rig, q) }
            val ref = rays.first().camera
            val h = DoubleArray(9)
            val g = DoubleArray(3)
            val offset = rays.map { sub(ref.o, it.camera.o) }
            fun jac(a: DoubleArray, i: Int) = tv(ref.r, a).also { it[2] = dot(a, offset[i]) }
            for ((i, r) in rays.withIndex()) for (a in r.planes) {
                val j = tv(ref.r, a)
                val z = j[2]
                j[2] = dot(a, offset[i])
                for (k in 0..2) {
                    val w = weights[i] * j[k]
                    g[k] -= w * z
                    for (l in 0..k) h[3 * k + l] += w * j[l]
                }
            }
            val x = back(cholesky(h, 3) ?: return Double.POSITIVE_INFINITY, 3, g)
            val rho = x[2]
            x[2] = 1.0
            val direction = mv(ref.r, x)
            val dirs = rays.indices.map { add(direction, offset[it], rho) }
            val projected = rays.indices.map { tv(rays[it].camera.r, dirs[it]) }
            if (projected.any { !(it[2] > .1) } || !(rho in -.5..3.0))
                return Double.POSITIVE_INFINITY
            if (eq == null && rho <= 0.0) return Double.POSITIVE_INFINITY
            var sum = .0
            var scaled = .0
            val row = eq?.j ?: DoubleArray(q.size)
            val uv = DoubleArray(2)
            eq?.start()
            for ((i, r) in rays.withIndex()) {
                val a = projected[i]
                rig.project(a[0], a[1], a[2], r.p.eye, uv, 0)
                val u = uv[0] - r.p.u
                val v = uv[1] - r.p.v
                val s = u * u + v * v
                sum += s
                val weight = 1 / (NOISE * NOISE * r.p.scale + s / (cutoff * cutoff))
                weights[i] = weight / (a[2] * a[2])
                for (axis in 0..1) {
                    // Both pose derivatives overwrite all six entries for this frame.
                    row.fill(.0, 0, N)
                    val grad = r.row(row, axis, dirs[i], rho, a)
                    val residual = if (axis == 0) u else v
                    if (eq == null) scaled += residual * residual / r.variance(row)
                    else eq.add(jac(grad, i), weight, residual, r.p.frame)
                }
            }
            eq?.finish()
            val degrees = 2 * points.size - 3
            if (eq == null) still = scaled < cutoff * cutoff * degrees
            return sqrt(sum / degrees)
        }
    }

    // Eliminate each 3D point immediately. A row touches one pose, a track only a few.
    private class Equations(private val n: Int) {
        val h = DoubleArray(n * n)
        val g = DoubleArray(n)
        val j = DoubleArray(n)
        private val b = DoubleArray(9)
        private val d = DoubleArray(3)
        private val e = Array(n) { DoubleArray(3) }
        private val columns = IntArray(n)
        private val used = IntArray(n)
        private var live = 0
        var valid = true

        fun clear() {
            h.fill(.0)
            g.fill(.0)
        }

        fun merge(other: Equations) {
            valid = valid && other.valid
            for (i in g.indices) {
                g[i] += other.g[i]
                for (k in i * n..i * n + i) h[k] += other.h[k]
            }
        }

        fun start() {
            b.fill(.0)
            d.fill(.0)
            // A track touches very few poses. Clear only its nonzero columns.
            for (i in 0 until live) e[used[i]].fill(.0)
            live = 0
        }

        fun add(x: DoubleArray, w: Double, r: Double, frame: Int) {
            for (i in 0..2) {
                d[i] += w * x[i] * r
                for (k in 0..i) b[3 * i + k] += w * x[i] * x[k]
            }
            var nc = 0
            // Other frames have zero derivative. Keep the order of the nonzero columns.
            for (column in 0 until N + 6) {
                val i = if (column < N) column else column + 6 * frame
                if (j[i] == .0) continue
                columns[nc++] = i
                val v = w * j[i]
                g[i] += v * r
                for (k in 0..2) e[i][k] += v * x[k]
                for (a in 0 until nc) {
                    val k = columns[a]
                    h[i * n + k] += v * j[k]
                }
            }
        }

        fun finish() {
            val l =
                cholesky(b, 3)
                    ?: run {
                        valid = false
                        return
                    }
            var count = 0
            for (i in j.indices) {
                val a = e[i]
                if (a[0] == .0 && a[1] == .0 && a[2] == .0) continue
                used[count++] = i
                live = count
                // Solve the three coordinates in place in registers, in back() order.
                val u = a[0] / l[0]
                val w = (a[1] - l[3] * u) / l[4]
                val z = (a[2] - l[6] * u - l[7] * w) / l[8] / l[8]
                val y = (w - l[7] * z) / l[4]
                val x = (u - l[3] * y - l[6] * z) / l[0]
                g[i] -= x * d[0] + y * d[1] + z * d[2]
                val row = i * n
                for (k in 0 until count) {
                    val b = used[k]
                    val other = e[b]
                    h[row + b] -= x * other[0] + y * other[1] + z * other[2]
                }
            }
        }
    }
}
