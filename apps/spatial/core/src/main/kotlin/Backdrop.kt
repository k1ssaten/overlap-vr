package io.github.haor.overlap.core

import kotlin.math.IEEErem
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Numbers that describe what is around one point of a picture. */
internal const val MARK = 128
/** Best points for each cell of the picture and each size. */
private const val CELLS_X = 12
private const val CELLS_Y = 9
/** The points of one eye. The descriptions are made upright, so a tilted head changes nothing. */
private const val MOST = 700

/**
 * What stands around a station: points in the room, and how the picture looks around each. A body
 * alone tells the turn of the room to about three degrees. The walls and the furniture behind it
 * tell it to a quarter of a degree. No picture is kept.
 */
class Backdrop internal constructor(
    internal val pose: Pose,
    /**
     * Picture places in the left and in the right eye, and the size of the thing in the picture.
     * The lens numbers can still improve.
     */
    internal val places: List<DoubleArray>,
    internal val marks: ByteArray,
    internal val image: ImageSize = ImageSize.PICO,
) {
    val size
        get() = places.size
}

/** The points of a [Backdrop] in the room, m. */
internal class Solid(
    val eye: DoubleArray,
    val at: List<DoubleArray>,
    val large: DoubleArray,
    val marks: ByteArray,
    /** Midpoint of the old stereo pair, for a wider baseline across views. */
    val center: DoubleArray = eye,
)

/** Keep the station views and a separate set for the directions between them. */
class BackdropMemory {
    private class One(val station: DoubleArray, val back: Backdrop)

    private val all = ArrayList<One>()
    private val walls = WallViews()

    private fun same(a: DoubleArray, b: DoubleArray) = norm(sub(a, b)) < .4

    private fun near(station: DoubleArray) = all.filter { same(it.station, station) }

    @Synchronized
    internal fun remove(station: DoubleArray) {
        all.removeAll(near(station).toSet())
    }

    @Synchronized internal fun count(station: DoubleArray) = near(station).size

    @Synchronized
    fun wants(station: DoubleArray, eye: DoubleArray): Boolean {
        val views = near(station).map { it.back.pose.p }
        val gap = views.minOfOrNull { norm(sub(it, eye)) } ?: return true
        return gap > if (views.size < MOST_VIEWS) .15 else closest(views).second
    }

    @Synchronized
    fun add(station: DoubleArray, back: Backdrop) {
        if (!wants(station, back.pose.p)) return
        val old = near(station)
        if (old.size >= MOST_VIEWS) all -= old[closest(old.map { it.back.pose.p }).first]
        all += One(station, back)
        // Prefer a new station to yet another view of the most familiar one.
        while (all.sumOf { it.back.size } > BODY_POINTS) {
            val group = all.map { near(it.station) }.maxBy { it.size }
            all -= group[closest(group.map { it.back.pose.p }).first]
        }
    }

    @Synchronized fun wants(pose: Pose) = walls.wants(pose)

    /** Views of the same visit through other cameras. A place that has one already keeps it. */
    fun keep(other: BackdropMemory) {
        // Never hold both locks.
        val (views, looks) = synchronized(other) { other.all.toList() to other.walls.views }
        for (v in views) add(v.station, v.back)
        for (b in looks) add(b)
    }

    @Synchronized fun add(back: Backdrop) = walls.add(back)

    /** A pending measurement has no list yet. Keep room-only observations separate. */
    @Synchronized
    internal fun saved(): List<Pair<DoubleArray?, Backdrop>> =
        all.map { it.station to it.back } + walls.views.map { null to it }

    @Synchronized
    fun around(bodies: List<Move>, shifts: List<Leap.Jump> = emptyList()) =
        walls.combine(bodies, shifts, bodies.map { b -> near(b.p).mapTo(ArrayList()) { it.back } })

    /** The sweep has seen this mount, but the PC has no pose for it. */
    class Rival internal constructor(internal val at: DoubleArray, internal val views: List<Backdrop>)

    /** During a listed visit the finder also captures guesses. Only a completed
     * independent outline can identify a missing mount for the next visit. */
    fun unlisted(bodies: List<Move>, spotted: List<Spotted>, shifts: List<Leap.Jump>): List<Rival> {
        val extra =
            spotted.filter { it.enoughAlone }.mapNotNull { it.body }
                .filter { b -> bodies.none { same(it.p, b.p) } }
                .take(PendingSweep.MAX_STATIONS)
        if (extra.isEmpty()) return emptyList()
        return around(extra, shifts).mapIndexedNotNull { i, group ->
            if (group.directCount == 0) null else Rival(extra[i].p, group.take(group.directCount))
        }
    }

    /** A pending sweep already has a count of the completed mounts, even before
     * the precise network has reread their outlines. */
    @Synchronized
    fun unlisted(bodies: List<Move>): List<Rival> {
        val left = all.filter { v -> bodies.none { same(it.p, v.station) } }.toMutableList()
        return buildList {
            while (left.isNotEmpty()) {
                val first = left.removeAt(0)
                val group = left.filter { same(first.station, it.station) }
                left.removeAll(group)
                add(Rival(first.station, listOf(first.back) + group.map { it.back }))
            }
        }
    }

    @Synchronized
    fun clear() {
        all.clear()
        walls.clear()
    }

    private fun closest(eyes: List<DoubleArray>): Pair<Int, Double> =
        eyes.indices
            .map { i ->
                i to eyes.indices.minOf { if (it == i) 99.0 else norm(sub(eyes[it], eyes[i])) }
            }
            .minBy { it.second }

    private companion object {
        const val MOST_VIEWS = 16
        const val BODY_POINTS = Stored.MAX_POINTS - WallViews.RESERVED
    }
}

/** Small grey pictures of both eyes. Do not keep one longer than its reading takes. */
class View internal constructor(val pose: Pose, internal val eyes: List<Plane>)

/** The points of both pictures of one moment. */
class Scene internal constructor(val pose: Pose, internal val eyes: List<Points>) {
    internal class Points(
        val o: Array<DoubleArray>,
        val ray: Array<DoubleArray>,
        val places: List<DoubleArray>,
        val marks: ByteArray,
    )
}

/** Where the old world lies in the new one: a turn about the vertical and the place of a station. */
class Backing(
    val yaw: Double,
    /** Where the background puts the station of the memory. */
    val place: DoubleArray,
    /** Current image points that agree, irrespective of the number of old views. */
    val support: Int,
    /**
     * Spread of the turn, rad, and of the place, m, as if each match were independent. Only to
     * compare this fit with another one.
     */
    val turnSD: Double,
    val placeSD: Double,
    /** Expected error of both. Each thing counts once, however many matches show it. */
    val turnError: Double = turnSD,
    val placeError: Double = placeSD,
)

/** Finds the points, remembers them with their distance, and recognizes them in another world. */
class Backdrops(private val rig: Rig) {
    /** Both pictures, small and grey. This is quick, so the full pictures are free again. */
    fun view(pose: Pose, cut: Cutter) = View(pose, List(2) { gray(cut, it, rig.image) })

    /** The caller can return both RGB buffers before the background thread reads this view. */
    fun view(pose: Pose, left: ByteArray, right: ByteArray) =
        View(
            pose,
            listOf(left, right).map { gray(it, Plane(rig.image.width / 2, rig.image.height / 2)) },
        )

    fun read(pose: Pose, cut: Cutter) = read(view(pose, cut))

    fun read(view: View) = readEyes(view.pose) { view.eyes[it] }

    /** Synchronous look. Reuse the difference buffer for the input to the first blur. */
    fun read(pose: Pose, left: ByteArray, right: ByteArray) =
        readEyes(pose) { eye -> gray(if (eye == 0) left else right, points.input) }

    private val points by lazy { Points(rig.image) }

    @Synchronized
    private fun readEyes(pose: Pose, picture: (Int) -> Plane): Scene {
        try {
            return Scene(
                pose,
                List(2) { eye ->
                    val camera = rig.camera(pose, eye, null, 0)
                    val found = points
                    found.read(picture(eye)) { u, v -> upright(camera.r, eye, u, v) }
                    val o = Array(found.count) { camera.o }
                    val places = ArrayList<DoubleArray>(found.count)
                    val fixed =
                        (rig.n[31] == .0 && rig.n[32] == .0 && rig.skew == .0) ||
                            (norm(pose.w) == .0 && norm(pose.v) == .0)
                    val rays =
                        Array(found.count) { i ->
                            val u = found.u[i]
                            val v = found.v[i] * rig.image.stretch
                            places += doubleArrayOf(u, v, found.large[i])
                            val c =
                                if (fixed) camera
                                else rig.camera(pose, eye, null, 0, rig.late(u, v, eye))
                            o[i] = c.o
                            mv(c.r, rig.ray(u, v, eye))
                        }
                    Scene.Points(o, rays, places, found.marks.copyOf(MARK * found.count))
                },
            )
        } finally {
            points.clear()
        }
    }

    /** The line of sight through a place of the picture, in the room. */
    private fun line(pose: Pose, eye: Int, u: Double, v: Double): Pair<DoubleArray, DoubleArray> {
        val c = rig.camera(pose, eye, null, 0, rig.late(u, v, eye))
        return c.o to mv(c.r, rig.ray(u, v, eye))
    }

    /**
     * Where two lines of sight meet. Null: too near, or nowhere. In a hall the walls are too far
     * for a distance, but they tell the turn best of all. The error of 1 / distance is the same for
     * all points, so a far one only needs to be far.
     */
    private fun meet(o: DoubleArray, a: DoubleArray, p: DoubleArray, c: DoubleArray): DoubleArray? {
        val b = sub(p, o)
        val g = dot(a, c)
        val det = 1 - g * g
        val za = dot(a, b) - g * dot(c, b)
        val zb = g * dot(a, b) - dot(c, b)
        if (za < .5 * det || zb < .5 * det || za > FAR * det || zb > FAR * det) {
            val same = angle(a, c) * PI / 180
            // Lines that part by more than the noise do not show the same thing.
            val apart = dot(sub(c, a), unit(b))
            return if (same < 2 * norm(b) / FAR || apart in 0.0..0.002) add(o, unit(add(a, c)), FAR)
            else null
        }
        return mul(add(add(o, a, za / det), add(p, c, zb / det)), .5)
    }

    /** Put the points of a memory into the room, with the lens numbers of this finder. */
    internal fun solid(b: Backdrop): Solid {
        val at = ArrayList<DoubleArray>()
        val rows = ArrayList<Int>()
        for ((i, p) in b.places.withIndex()) {
            val (o, a) = line(b.pose, 0, p[0], p[1])
            val (q, c) = line(b.pose, 1, p[3], p[4])
            at += meet(o, a, q, c) ?: continue
            rows += i
        }
        return Solid(
            b.pose.p,
            at,
            DoubleArray(rows.size) { max(b.places[rows[it]][2], b.places[rows[it]][5]) },
            pick(b.marks, rows),
            mul(add(rig.camera(b.pose, 0, null, 0).o, rig.camera(b.pose, 1, null, 0).o), .5),
        )
    }

    private fun pick(marks: ByteArray, rows: List<Int>) =
        ByteArray(MARK * rows.size).also {
            for ((n, i) in rows.withIndex()) marks.copyInto(it, MARK * n, MARK * i, MARK * (i + 1))
        }

    /** How far "up" is turned in the picture at this place, rad. */
    private fun upright(r: DoubleArray, eye: Int, u: Double, v: Double): Double {
        val d = rig.ray(u, v * rig.image.stretch, eye)
        // Only the part across the line of sight shows in the picture.
        val along = r[3] * d[0] + r[4] * d[1] + r[5] * d[2]
        val x = r[3] - along * d[0]
        val y = r[4] - along * d[1]
        return if (hypot(x, y) < .2) .0 else atan2(x, -y)
    }

    /** Only points that both eyes see have a distance. Null: too few for a memory. */
    fun remember(s: Scene): Backdrop? {
        val (l, r) = s.eyes
        val places = ArrayList<DoubleArray>()
        val rows = ArrayList<Int>()
        val used = HashSet<Int>()
        for (i in l.ray.indices) {
            val a = l.ray[i]
            var best = 0
            var k = -1
            for (j in r.ray.indices) {
                val dx = r.o[j][0] - l.o[i][0]
                val dy = r.o[j][1] - l.o[i][1]
                val dz = r.o[j][2] - l.o[i][2]
                val x = a[1] * dz - a[2] * dy
                val y = a[2] * dx - a[0] * dz
                val z = a[0] * dy - a[1] * dx
                val b = r.ray[j]
                val side = x * b[0] + y * b[1] + z * b[2]
                if (side * side > .006 * .006 * (x * x + y * y + z * z)) continue
                val m = alike(l.marks, i, r.marks, j)
                if (m > best) {
                    best = m
                    k = j
                }
            }
            if (k < 0 || best < SAME_EYES || !used.add(k)) continue
            if (meet(l.o[i], a, r.o[k], r.ray[k]) == null) continue
            places += l.places[i] + r.places[k]
            rows += i
        }
        return if (rows.size < 25) null
        else Backdrop(s.pose, places, pick(l.marks, rows), rig.image)
    }

    // One new point may join several old looks. Their longer baseline measures its depth
    // better than the two eyes alone. Only use rays that agree in both old stereo views.
    internal class Match(
        val x: DoubleArray,
        val ray: DoubleArray,
        val center: DoubleArray,
        val o: DoubleArray,
        val w: DoubleArray,
        val noise: Double,
        val previous: Match?,
        /** Index of the first match for this ray in the new image. */
        val point: Int,
        /** Index of the old point among those of all views. */
        val old: Int = 0,
    ) {
        // Squared baseline divided by squared range (squared sine of parallax).
        var span = .0
        var wideBaseline = false

        fun refine(first: Match, base: Double) {
            val dd = dot(ray, ray)
            var best = base * base
            var scale = 1.0
            var m: Match? = first
            while (m != null) {
                val b = m
                m = m.previous
                if (b === this) continue
                val t = b.ray
                val tt = dot(t, t)
                val along = dot(ray, t) / tt
                val across = dd - along * along * tt
                if (across <= best) continue
                val cx = center[0] - b.center[0]
                val cy = center[1] - b.center[1]
                val cz = center[2] - b.center[2]
                val shift = (cx * t[0] + cy * t[1] + cz * t[2]) / tt
                // The closest points are center + a * ray and b.center + r * t.
                val a = -(cx * ray[0] + cy * ray[1] + cz * ray[2] - along * shift * tt) / across
                val r = shift + a * along
                if (
                    a <= 0 ||
                        r <= 0 ||
                        abs(1 / a - 1) * base > .006 * sqrt(dd) ||
                        abs(1 / r - 1) * base > .006 * sqrt(tt)
                )
                    continue
                val dx = cx + a * ray[0] - r * t[0]
                val dy = cy + a * ray[1] - r * t[1]
                val dz = cz + a * ray[2] - r * t[2]
                if (dx * dx + dy * dy + dz * dz > .006 * .006 * r * r * tt) continue
                best = across
                scale = a
            }
            wideBaseline = best > base * base
            span = best / dd
            for (i in 0..2) x[i] += (scale - 1) * ray[i]
        }
    }

    internal fun matches(memory: List<Solid>, now: List<Scene>, from: DoubleArray): List<Match> {
        val matches = ArrayList<Match>()
        val base = norm(rig.offset)
        val first = memory.runningFold(0) { n, m -> n + m.at.size }
        for (s in now) for (p in s.eyes) {
            val groups = arrayOfNulls<Match>(p.ray.size)
            val bits = LongArray(2 * p.ray.size)
            for (j in p.ray.indices) {
                bits[2 * j] = sketch(p.marks, MARK * j)
                bits[2 * j + 1] = sketch(p.marks, MARK * j + 64)
            }
            val distance = IntArray(p.ray.size)
            for ((view, m) in memory.withIndex()) {
                // Both must be the best for each other. That takes most chance matches away.
                val chosen = IntArray(m.at.size) { -1 }
                val top = IntArray(p.ray.size)
                val owner = IntArray(p.ray.size) { -1 }
                for (i in m.at.indices) {
                    var best = 0
                    var next = 0
                    var k = -1
                    val lo = sketch(m.marks, MARK * i)
                    val hi = sketch(m.marks, MARK * i + 64)
                    var first = MARK
                    var second = MARK
                    for (j in distance.indices) {
                        val d =
                            (lo xor bits[2 * j]).countOneBits() +
                                (hi xor bits[2 * j + 1]).countOneBits()
                        distance[j] = d
                        if (d < second) {
                            second = max(d, first)
                            first = min(d, first)
                        }
                    }
                    // Keep both neighbours and a margin of one standard deviation for random bits.
                    for (j in distance.indices) {
                        if (distance[j] > second + MARGIN) continue
                        val a = alike(m.marks, i, p.marks, j)
                        if (a > top[j]) {
                            top[j] = a
                            owner[j] = i
                        }
                        if (a > best) {
                            next = best
                            best = a
                            k = j
                        } else if (a > next) next = a
                    }
                    if (k >= 0 && clearly(best, next)) chosen[i] = k
                }
                for ((i, k) in chosen.withIndex()) {
                    if (k < 0 || owner[k] != i) continue
                    val match =
                        Match(
                            sub(m.at[i], from),
                            sub(m.at[i], m.center),
                            m.center,
                            p.o[k],
                            p.ray[k],
                            NOISE * max(m.large[i], p.places[k][2]),
                            groups[k],
                            groups[k]?.point ?: matches.size,
                            first[view] + i,
                        )
                    groups[k] = match
                    matches += match
                }
            }
            for (first in groups) {
                if (first == null) continue
                var m: Match? = first
                while (m != null) {
                    m.refine(first, base)
                    m = m.previous
                }
            }
        }
        return matches
    }

    /**
     * from: the place of a station in the world of the memory. to: where one is seen now. Any turn
     * is possible, so no compass and no body is needed. Null: this is not what stood around it.
     */
    internal fun find(
        memory: List<Solid>,
        now: List<Scene>,
        from: DoubleArray,
        to: DoubleArray,
    ): Backing? = align(matches(memory, now, from), to)

    /** Align one station candidate. Recall checks the body and the other candidates. */
    internal fun align(matches: List<Match>, to: DoubleArray): Backing? {
        if (matches.size < LEAST) return null

        val votes = IntArray(TURNS)
        for (m in matches) {
            val a = m.x
            val b = m.w
            val dx = to[0] - m.o[0]
            val dy = to[1] - m.o[1] + a[1]
            val dz = to[2] - m.o[2]
            // A positive dot and a chord shorter than .02 on the unit sphere.
            for (step in votes.indices) {
                val u = dx + COS[step] * a[0] + SIN[step] * a[2]
                val v = dz + COS[step] * a[2] - SIN[step] * a[0]
                val t = u * b[0] + dy * b[1] + v * b[2]
                if (t > 0 && t * t > COSINE_SQ * (u * u + dy * dy + v * v)) votes[step]++
            }
        }
        // Broad peaks can hide two plausible turns. Fit the strongest separated starts.
        val modes = ArrayList<Mode>(STARTS)
        val peak = votes.max()
        val gap = (2 * VOTE * TURNS / (2 * PI)).roundToInt()
        for (start in 0 until STARTS) {
            val k = votes.indices.maxBy { votes[it] }
            if (votes[k] < LEAST || 2 * votes[k] < peak) break
            val q = doubleArrayOf(k * (2 * PI / TURNS), to[0], to[1], to[2])
            fit(matches, q, to)?.let { modes += it }
            for (i in k - gap..k + gap) votes[(i + TURNS) % TURNS] = 0
        }
        val best = modes.maxByOrNull { it.strength } ?: return null
        for (other in modes) if (other !== best && best.ambiguous(other)) return null
        return best.answer
    }

    private class Mode(val answer: Backing, val gain: DoubleArray) {
        val strength = gain.sum()

        // A rival must land outside the uncertainty of the first fit. Compare the improvement
        // on each match so that observations shared between the two modes cancel out.
        fun ambiguous(other: Mode): Boolean {
            val a = answer
            val b = other.answer
            val turn = abs((a.yaw - b.yaw).IEEErem(2 * PI))
            if (
                turn <= 3 * hypot(a.turnSD, b.turnSD) &&
                    norm(sub(a.place, b.place)) <= 3 * hypot(a.placeSD, b.placeSD)
            )
                return false
            var variance = .0
            for (i in gain.indices) {
                val d = gain[i] - other.gain[i]
                variance += d * d
            }
            return strength - other.strength <= 2 * sqrt(variance)
        }
    }

    private fun fit(matches: List<Match>, q: DoubleArray, to: DoubleArray): Mode? {
        // Eliminate the uncertain stereo depth from each match. Moving the head sideways
        // stretches the error along the old sight line projected into the new picture.
        val h = DoubleArray(16)
        val g = DoubleArray(4)
        val j = DoubleArray(12)
        val depth = DoubleArray(4)
        val gain = DoubleArray(matches.size)
        val evidence = BooleanArray(matches.size)
        val scatter = DoubleArray(16)
        val gradient = DoubleArray(4)
        // For each match its part of the gradient and its weight.
        val parts = DoubleArray(5 * matches.size)
        var agree = 0
        var converged = false
        for (iteration in 0..ITERATIONS) {
            val c = cos(q[0])
            val s = sin(q[0])
            val last = converged || iteration == ITERATIONS
            h.fill(.0)
            g.fill(.0)
            var sum = .0
            var squares = .0
            for ((i, m) in matches.withIndex()) {
                val a = m.x
                val b = m.w
                val rx = c * a[0] + s * a[2]
                val rz = c * a[2] - s * a[0]
                val dx = rx + q[1] - m.o[0]
                val dy = a[1] + q[2] - m.o[1]
                val dz = rz + q[3] - m.o[2]
                val far = sqrt(dx * dx + dy * dy + dz * dz)
                if (far <= 0) continue
                val u = dx / far
                val v = dy / far
                val t = dz / far
                val ex = u - b[0]
                val ey = v - b[1]
                val ez = t - b[2]
                val error = ex * ex + ey * ey + ez * ez
                if (error > .1 * .1) continue

                val old = m.ray
                val ox = c * old[0] + s * old[2]
                val oy = old[1]
                val oz = c * old[2] - s * old[0]
                val along = ox * u + oy * v + oz * t
                val tx = ox - along * u
                val ty = oy - along * v
                val tz = oz - along * t
                val base = m.span * far * far
                val inv = 1 / (tx * tx + ty * ty + tz * tz + base)
                val de = tx * ex + ty * ey + tz * ez
                val variance = m.noise * m.noise
                val residual = max(.0, error - de * de * inv)
                val z = residual / variance
                if (z > 400) continue
                // Geman-McClure bounds the cost. A large correction along the epipolar
                // line is also a poor witness, even with little error across the line.
                val robust = 1 / (1 + z / 2.25)
                // A longer baseline has independently checked the old range.
                val rangeWeight = if (m.wideBaseline) 1.0 else 1 / (1 + error / (DIRECT * DIRECT))
                if (last) {
                    // When comparing modes, a long error ellipse is more likely to contain
                    // chance matches. Discount its gain by the inverse area ratio.
                    gain[i] = sqrt(base * inv) * robust * rangeWeight
                    // Several old views can refine the depth of one new ray. It still votes once.
                    val fits = error < DIRECT * DIRECT || error < VOTE * VOTE && z < 4
                    if (fits && !evidence[m.point]) {
                        evidence[m.point] = true
                        agree++
                    }
                }
                val fraction = robust * robust * rangeWeight
                sum += fraction
                squares += fraction * fraction
                val weight = fraction / variance
                for (k in 0..3) {
                    val ax = if (k == 0) rz else if (k == 1) 1.0 else .0
                    val ay = if (k == 2) 1.0 else .0
                    val az = if (k == 0) -rx else if (k == 3) 1.0 else .0
                    val d = ax * u + ay * v + az * t
                    val jx = (ax - d * u) / far
                    val jy = (ay - d * v) / far
                    val jz = (az - d * t) / far
                    j[3 * k] = jx
                    j[3 * k + 1] = jy
                    j[3 * k + 2] = jz
                    depth[k] = jx * tx + jy * ty + jz * tz
                    gradient[k] = weight * (jx * ex + jy * ey + jz * ez - depth[k] * de * inv)
                    g[k] += gradient[k]
                    for (l in 0..k) {
                        val dot = jx * j[3 * l] + jy * j[3 * l + 1] + jz * j[3 * l + 2]
                        h[4 * k + l] += weight * (dot - depth[k] * depth[l] * inv)
                        if (last) scatter[4 * k + l] += gradient[k] * gradient[l]
                    }
                }
                if (last) {
                    gradient.copyInto(parts, 5 * i)
                    parts[5 * i + 4] = fraction
                }
            }
            if (squares <= 0) return null
            // A common change in weights is not a change in sample count. Normalize the
            // information to the effective number of observations, (sum w)^2 / sum(w^2).
            val scale = sum / squares
            for (i in h.indices) h[i] *= scale
            for (i in g.indices) g[i] *= scale
            for (k in 1..3) {
                for (l in 0 until k) h[4 * l + k] = h[4 * k + l]
                h[5 * k] += 1 / (HINT * HINT)
                g[k] += (q[k] - to[k - 1]) / (HINT * HINT)
            }
            if (last) {
                val effective = sum * scale
                if (agree < LEAST || effective <= 4) return null
                // Sandwich covariance propagates the observed scatter of the weighted
                // gradients. Four parameters have been fitted from these observations.
                val correction = scale * scale * effective / (effective - 4)
                for (i in scatter.indices) scatter[i] *= correction
                for (k in 1..3) {
                    for (l in 0 until k) scatter[4 * l + k] = scatter[4 * k + l]
                    scatter[5 * k] += 1 / (HINT * HINT)
                }
                break
            }
            val d = solve4(h, g) ?: return null
            for (k in 0..3) q[k] -= d[k]
            converged = dot(d, d) < 1e-12
        }
        val c = inverse4(h) ?: return null
        fun variance(k: Int, scatter: DoubleArray): Double {
            var v = .0
            for (i in 0..3) for (j in 0..3) v += c[4 * k + i] * scatter[4 * i + j] * c[4 * k + j]
            return v
        }
        fun place(scatter: DoubleArray) = sqrt((1..3).sumOf { variance(it, scatter) })
        val turnSD = sqrt(variance(0, scatter))
        val placeSD = place(scatter)
        if (!turnSD.isFinite() || !placeSD.isFinite()) return null
        val things = byThing(matches, parts)
        return Mode(
            Backing(
                q[0].IEEErem(2 * PI),
                q.copyOfRange(1, 4),
                agree,
                turnSD,
                placeSD,
                max(turnSD, sqrt(variance(0, things))),
                max(placeSD, place(things)),
            ),
            gain,
        )
    }

    /**
     * The scatter of the gradients with one vote for each thing. Both eyes, several new pictures
     * and several old views match the same thing again and again, each time with the same error of
     * the old place or of the new ray. All matches that share one of these are one thing.
     *
     * This can be wrong in two ways. A false match that still has weight joins two things: the
     * told error gets too large. One thing that no match connects, with other rays and other old
     * points, stays two: the error gets a little too small.
     */
    private fun byThing(matches: List<Match>, parts: DoubleArray): DoubleArray {
        val parent = IntArray(matches.size) { it }
        fun root(i: Int): Int {
            var r = i
            while (parent[r] != r) {
                parent[r] = parent[parent[r]]
                r = parent[r]
            }
            return r
        }
        val rays = IntArray(matches.size) { -1 }
        val points = IntArray(matches.maxOf { it.old } + 1) { -1 }
        var weight = .0
        var squares = .0
        for ((i, m) in matches.withIndex()) {
            val w = parts[5 * i + 4]
            weight += w
            squares += w * w
            if (w < NO_WEIGHT) continue
            if (rays[m.point] < 0) rays[m.point] = i else parent[root(i)] = root(rays[m.point])
            if (points[m.old] < 0) points[m.old] = i else parent[root(i)] = root(points[m.old])
        }
        val sums = DoubleArray(parts.size)
        for (i in matches.indices) {
            val r = root(i)
            for (k in 0..4) sums[5 * r + k] += parts[5 * i + k]
        }
        val scatter = DoubleArray(16)
        var shared = .0
        for (n in matches.indices) {
            val w = sums[5 * n + 4]
            shared += w * w
            for (k in 0..3) for (l in 0..3) scatter[4 * k + l] += sums[5 * n + k] * sums[5 * n + l]
        }
        // As in the fit, but with the effective number of things.
        val scale = weight / squares
        val effective = weight * weight / shared
        val correction = scale * scale * effective / max(1.0, effective - 4)
        for (i in scatter.indices) scatter[i] *= correction
        for (k in 1..3) scatter[5 * k] += 1 / (HINT * HINT)
        return scatter
    }

    companion object {
        /** Fewer say nothing at all. The caller asks for many more. */
        const val LEAST = 6
        /** For the smallest things, rad. A thing twice as large has a place half as good. */
        private const val NOISE = .0015
        private const val HINT = .025
        /** A match with less weight has no part in the fit and does not join two things. */
        private const val NO_WEIGHT = .001
        private const val STARTS = 3
        private const val VOTE = .02
        private const val DIRECT = .008
        private const val COSINE_SQ = (1 - VOTE * VOTE / 2) * (1 - VOTE * VOTE / 2)
        private const val ITERATIONS = 12
        private const val TURNS = 1440
        private val COS = DoubleArray(TURNS) { cos(it * (2 * PI / TURNS)) }
        private val SIN = DoubleArray(TURNS) { sin(it * (2 * PI / TURNS)) }
        private const val FAR = 60.0
        /** Cosine of 28 degrees, for the same point in both eyes, in units of [alike]. */
        private val SAME_EYES = (.88 * UNIT * UNIT).roundToInt()
        private const val UNIT = 250.0
        private val MARGIN = (sqrt(MARK.toDouble()) / 2).roundToInt()
        private val BIN = (UNIT * sqrt(2 / (PI * MARK))).roundToInt()

        /** The best one must stand out from the second. */
        private fun clearly(best: Int, next: Int): Boolean {
            val a = (best / (UNIT * UNIT)).coerceIn(.0, 1.0)
            val b = (next / (UNIT * UNIT)).coerceIn(.0, 1.0)
            return kotlin.math.acos(a) < .86 * kotlin.math.acos(b)
        }

        internal fun pack(v: FloatArray, out: ByteArray, at: Int) {
            var sum = 0f
            for (x in v) sum += x
            for (i in v.indices) out[at + i] =
                min(127.0, sqrt((v[i] / max(sum, 1e-6f)).toDouble()) * UNIT).roundToInt().toByte()
        }

        // One bit per bin. Recheck close sketches with the full, stored descriptor.
        private fun sketch(a: ByteArray, at: Int): Long {
            var bits = 0L
            for (k in 0 until 64) bits =
                (bits shl 1) or ((a[at + k].toInt() - BIN) ushr 31).toLong()
            return bits
        }

        private fun alike(a: ByteArray, i: Int, b: ByteArray, j: Int): Int {
            var s = 0
            val p = MARK * i
            val q = MARK * j
            for (k in 0 until MARK) s += a[p + k] * b[q + k]
            return s
        }

        /** Average 2 x 2 RGB pixels, 0 to 255. The cutter supplies one strip at a time. */
        private fun gray(cut: Cutter, eye: Int, image: ImageSize): Plane {
            val g = Plane(image.width / 2, image.height / 2)
            for (top in 0 until image.height step 56) {
                val rows = min(56, image.height - top)
                val p = cut.cut(eye, 0, top, image.width, rows)
                gray(p.rgb, g, top, rows)
            }
            return g
        }

        private fun gray(rgb: ByteArray, g: Plane, top: Int = 0, rows: Int = g.h * 2): Plane {
            var dst = top / 2 * g.w
            pixels(rgb, g.w * 2, rows) { g.v[dst++] = it / 1024f }
            return g
        }

        /** Save just one byte for each 2 by 2 block until the cameras close. */
        internal fun small(
            rgb: ByteArray,
            out: ByteArray,
            at: Int,
            rows: Int = PH,
            width: Int = PW,
        ) {
            var dst = at
            pixels(rgb, width, rows) { out[dst++] = ((it + 512) shr 10).toByte() }
        }

        private inline fun pixels(rgb: ByteArray, width: Int, rows: Int, write: (Int) -> Unit) {
            require(rgb.size >= 3 * width * rows)
            for (y in 0 until rows step 2) {
                var i = 3 * y * width
                for (x in 0 until width / 2) {
                    val j = i + 3 * width
                    write(luma(rgb, i) + luma(rgb, i + 3) + luma(rgb, j) + luma(rgb, j + 3))
                    i += 6
                }
            }
        }

        private fun luma(rgb: ByteArray, i: Int) =
            77 * (rgb[i].toInt() and 255) +
                150 * (rgb[i + 1].toInt() and 255) +
                29 * (rgb[i + 2].toInt() and 255)
    }
}

internal class Plane(val w: Int, val h: Int, val v: FloatArray = FloatArray(w * h))

/** Reuse the pyramid and the two filter buffers for both eyes and later views. */
private class Points(image: ImageSize) {
    val u = DoubleArray(MOST)
    val v = DoubleArray(MOST)
    val large = DoubleArray(MOST)
    val marks = ByteArray(MARK * MOST)
    var count = 0
        private set

    private class Peak(
        var level: Int = 0,
        var x: Double = .0,
        var y: Double = .0,
        var strong: Float = 0f,
    )

    private val levels = buildList {
        var w = image.width / 2
        var h = image.height / 2
        repeat(PER_CELL.size) {
            add(Plane(w, h))
            w = (w / STEP).toInt()
            h = (h / STEP).toInt()
        }
    }
    private val tmp = FloatArray(levels.first().v.size)
    val input = Plane(image.width / 2, image.height / 2)
    private val d = input.v
    private val histogram = FloatArray(MARK)
    private var noise = 0f

    // The median of a 2x2 diagonal difference ignores ramps, isolated edges and highlights.
    private fun floorOfNoise(p: Plane): Float {
        val bins = IntArray(256)
        var count = 0
        for (y in 0 until p.h - 1 step 5) for (x in 0 until p.w - 1 step 5) {
            val i = y * p.w + x
            val d = p.v[i] + p.v[i + p.w + 1] - p.v[i + 1] - p.v[i + p.w]
            bins[min(255, abs(d).roundToInt())]++
            count++
        }
        // For four independent samples the median absolute difference is 2 * 0.6745 sigma.
        var middle = (count + 1) / 2
        val bin =
            bins.indices.first {
                middle -= bins[it]
                middle <= 0
            }
        return bin / 1.349f
    }

    private val peaks = Array(CELLS_X * CELLS_Y * PER_CELL.sum()) { Peak() }

    fun clear() {
        for (p in levels) p.v.fill(0f)
        tmp.fill(0f)
        d.fill(0f)
    }

    fun read(picture: Plane, upright: (Double, Double) -> Double) {
        var first = 0
        noise = floorOfNoise(picture)
        blur(picture, 1, levels[0].v)
        for ((n, a) in levels.withIndex()) {
            val each = PER_CELL[n]
            peaks(n, a, first, each)
            first += CELLS_X * CELLS_Y * each
            if (n < levels.lastIndex) {
                blur(a, 1, d)
                shrink(a.w, levels[n + 1])
            }
        }
        peaks.sortWith(STRONGEST)
        count = 0
        for (k in peaks) {
            if (count == MOST || k.strong == 0f) break
            val s = SCALE[k.level]
            val x = 2 * (k.x + .5) * s - .5
            val y = 2 * (k.y + .5) * s - .5
            if (!describe(levels[k.level], k.x, k.y, upright(x, y), noise / s.toFloat())) continue
            u[count] = x
            v[count] = y
            large[count] = s
            count++
        }
    }

    // Sample the same Gaussian at twice the spacing for the wider half of the difference.
    private fun blur(a: Plane, step: Int, out: FloatArray) {
        val w = a.w
        val p = a.v
        val rim = 2 * step
        for (row in 0 until a.h) {
            val start = row * w
            val end = start + w
            for (i in start + rim until end - rim) {
                tmp[i] =
                    K0 * p[i] + K1 * (p[i - step] + p[i + step]) + K2 * (p[i - rim] + p[i + rim])
            }
            for (k in 0 until rim) {
                val i = start + k
                val j = end - 1 - k
                tmp[i] =
                    K0 * p[i] +
                        K1 * (p[max(start, i - step)] + p[i + step]) +
                        K2 * (p[start] + p[i + rim])
                tmp[j] =
                    K0 * p[j] +
                        K1 * (p[j - step] + p[min(end - 1, j + step)]) +
                        K2 * (p[j - rim] + p[end - 1])
            }
        }
        for (y in 0 until a.h) {
            val a0 = max(y - rim, 0) * w
            val a1 = max(y - step, 0) * w
            val a2 = y * w
            val a3 = min(y + step, a.h - 1) * w
            val a4 = min(y + rim, a.h - 1) * w
            for (x in 0 until w) {
                out[a2 + x] =
                    K0 * tmp[a2 + x] +
                        K1 * (tmp[a1 + x] + tmp[a3 + x]) +
                        K2 * (tmp[a0 + x] + tmp[a4 + x])
            }
        }
    }

    private fun shrink(w: Int, out: Plane) {
        for (y in 0 until out.h) {
            val v = (y + .5) * STEP - .5
            val fy = (v - v.toInt()).toFloat()
            for (x in 0 until out.w) {
                val u = (x + .5) * STEP - .5
                val i = v.toInt() * w + u.toInt()
                val fx = (u - u.toInt()).toFloat()
                out.v[y * out.w + x] =
                    (1 - fy) * ((1 - fx) * d[i] + fx * d[i + 1]) +
                        fy * ((1 - fx) * d[i + w] + fx * d[i + w + 1])
            }
        }
    }

    private fun peaks(level: Int, a: Plane, first: Int, each: Int) {
        blur(a, 2, d)
        for (i in a.v.indices) d[i] = a.v[i] - d[i]
        val w = a.w
        for (i in first until first + CELLS_X * CELLS_Y * each) peaks[i].strong = 0f
        for (y in EDGE until a.h - EDGE) for (x in EDGE until w - EDGE) {
            val i = y * w + x
            val c = d[i]
            if (abs(c) < 1.2f) continue
            val sign = if (c > 0) 1f else -1f
            val top = c * sign
            if (
                d[i - 1] * sign >= top ||
                    d[i + 1] * sign > top ||
                    d[i - w] * sign >= top ||
                    d[i + w] * sign > top ||
                    d[i - w - 1] * sign >= top ||
                    d[i - w + 1] * sign >= top ||
                    d[i + w - 1] * sign > top ||
                    d[i + w + 1] * sign > top
            )
                continue
            val xx = d[i - 1] + d[i + 1] - 2 * c
            val yy = d[i - w] + d[i + w] - 2 * c
            val xy = (d[i + w + 1] - d[i + w - 1] - d[i - w + 1] + d[i - w - 1]) / 4
            val det = xx * yy - xy * xy
            // An edge has no place along itself.
            if (det <= 0 || (xx + yy) * (xx + yy) > 12 * det) continue
            val gx = (d[i + 1] - d[i - 1]) / 2
            val gy = (d[i + w] - d[i - w]) / 2
            val fx = -(yy * gx - xy * gy) / det
            val fy = -(xx * gy - xy * gx) / det
            if (abs(fx) > 1 || abs(fy) > 1) continue
            val start = first + each * ((y * CELLS_Y / a.h) * CELLS_X + x * CELLS_X / w)
            var weakest = peaks[start]
            for (j in 1 until each) {
                val other = peaks[start + j]
                if (other.strong < weakest.strong) weakest = other
            }
            if (top <= weakest.strong) continue
            weakest.level = level
            weakest.x = x + fx.toDouble()
            weakest.y = y + fy.toDouble()
            weakest.strong = top
        }
    }

    /** Spatial weights are the same for every patch. Rotate both samples and slopes by gravity. */
    private fun describe(a: Plane, cx: Double, cy: Double, roll: Double, floor: Float): Boolean {
        val co = cos(roll).toFloat()
        val si = sin(roll).toFloat()
        val out = histogram
        out.fill(0f)
        for (sample in SAMPLES) {
            val x = (cx + .5 + co * sample.x - si * sample.y).toInt()
            val y = (cy + .5 + si * sample.x + co * sample.y).toInt()
            if (x < 1 || y < 1 || x >= a.w - 1 || y >= a.h - 1) return false
            val i = y * a.w + x
            val dx = a.v[i + 1] - a.v[i - 1]
            val dy = a.v[i + a.w] - a.v[i - a.w]
            val gx = co * dx + si * dy
            val gy = co * dy - si * dx
            // Shrink weak gradients before the square root in pack boosts them.
            val length = sqrt(gx * gx + gy * gy) - floor * .65f
            if (length < 1e-3f) continue
            // atan on [0,1] in units of 45 degrees, then reflect into the other octants.
            val ax = abs(gx)
            val ay = abs(gy)
            val r = min(ax, ay) / max(ax, ay)
            var angle = r * (1.27324f - .27324f * r)
            if (ay > ax) angle = 2 - angle
            if (gx < 0) angle = 4 - angle
            if (gy < 0) angle = 8 - angle
            val bin = angle.toInt()
            val right = length * (angle - bin)
            val left = length - right
            for (k in sample.index.indices) {
                val j = sample.index[k]
                val f = sample.weight[k]
                out[j + (bin and 7)] += f * left
                out[j + ((bin + 1) and 7)] += f * right
            }
        }
        var n = 0f
        for (f in out) n += f * f
        n = sqrt(n)
        if (n < 1e-3f) return false
        for (k in out.indices) out[k] = min(out[k], .2f * n)
        Backdrops.pack(out, marks, count * MARK)
        return true
    }

    private class Sample(i: Int, j: Int) {
        val x = (i - 7.5f) * 1.3f
        val y = (j - 7.5f) * 1.3f
        val index: IntArray
        val weight: FloatArray

        init {
            val fx = (i + .5f) / 4 - .5f
            val fy = (j + .5f) / 4 - .5f
            val near = exp(-(x * x + y * y) / (2 * 8f * 8f))
            val cells = ArrayList<Int>()
            val weights = ArrayList<Float>()
            for (row in 0..3) for (column in 0..3) {
                val dx = 1 - abs(column - fx)
                val dy = 1 - abs(row - fy)
                if (dx <= 0 || dy <= 0) continue
                cells += 8 * (4 * row + column)
                weights += dx * dy * near
            }
            index = cells.toIntArray()
            weight = weights.toFloatArray()
        }
    }

    private companion object {
        const val EDGE = 4
        // Five taps of the normalized Gaussian at sigma 0.8.
        const val K0 = .49911642f
        const val K1 = .22851215f
        const val K2 = .02192964f
        val STEP = sqrt(2.0)
        val PER_CELL = intArrayOf(3, 3, 2, 2, 2, 2)
        val SCALE = DoubleArray(PER_CELL.size) { STEP.pow(it) }
        val STRONGEST = compareByDescending<Peak> { it.strong }
        val SAMPLES = Array(256) { Sample(it % 16, it / 16) }
    }
}

private fun solve4(h: DoubleArray, g: DoubleArray): DoubleArray? {
    val c = inverse4(h) ?: return null
    return DoubleArray(4) { i -> (0..3).sumOf { c[4 * i + it] * g[it] } }
}

private fun inverse4(h: DoubleArray): DoubleArray? {
    val a = Array(4) { i -> DoubleArray(8) { if (it < 4) h[4 * i + it] else if (it - 4 == i) 1.0 else .0 } }
    for (i in 0..3) {
        val p = (i..3).maxBy { abs(a[it][i]) }
        if (abs(a[p][i]) < 1e-9) return null
        val t = a[i]
        a[i] = a[p]
        a[p] = t
        val f = a[i][i]
        for (k in 0..7) a[i][k] /= f
        for (r in 0..3) if (r != i) {
            val m = a[r][i]
            if (m != .0) for (k in 0..7) a[r][k] -= m * a[i][k]
        }
    }
    return DoubleArray(16) { a[it / 4][4 + it % 4] }
}
