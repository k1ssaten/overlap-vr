package io.github.haor.overlap.core

import kotlin.math.IEEErem
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

private const val DEG = PI / 180
internal const val WALL_POINTS = 40

/** What a finished measurement knows about the stations, as far as a later look needs it. */
class Known(
    /** The lenses, with the correction of the right eye that belongs to the answer. */
    val rig: Rig,
    val shape: Shape,
    /** Where each station stands and how its body is turned, in the headset's world. */
    val bodies: List<Move>,
    /** How much too fat each outline looks, px. */
    val fat: DoubleArray,
    /** How far the pictures of the two eyes are shifted against each other, px. */
    val squint: Double,
    /** Stations that were really seen. The place of another one comes from the list. */
    val seen: List<Int> = bodies.indices.toList(),
    /** Estimated variance at the user when the stations were measured, in square metres. */
    val initialVariance: Double? = null,
    /** Estimated RMS hand displacement, m. Includes survey uncertainty before PC alignment. */
    val handSpread: Double? = null,
    val accuracy: Accuracy? = null,
    /** Optional evidence from the same station list. Kept outside the binary room format. */
    val housing: Housing? = null,
) {
    fun withHousing(value: Housing?) =
        Known(rig, shape, bodies, fat, squint, seen, initialVariance, handSpread, accuracy, value)

    internal fun limited(sd: Double) =
        Known(
            rig,
            shape,
            bodies,
            fat,
            squint,
            seen,
            initialVariance,
            sd,
            accuracy?.let { Accuracy(it.stationError, max(it.handError, P80 * sd)) },
            housing,
        )

    /** An unobserved mount with a wrong listing must not become a recovery target. */
    fun without(k: Int): Known {
        require(k !in seen)
        return excluding(k)
    }

    /** A moved mount must leave at least two independently measured bodies. */
    fun afterPush(k: Int): Known? =
        if (k in bodies.indices && seen.count { it != k } >= 2) excluding(k) else null

    private fun excluding(k: Int): Known {
        val keep = bodies.indices.filter { it != k }
        return Known(
            rig,
            shape,
            keep.map { bodies[it] },
            DoubleArray(keep.size) { fat[keep[it]] },
            squint,
            keep.indices.filter { keep[it] in seen },
            initialVariance,
            handSpread,
            accuracy,
            housing,
        )
    }
}

/**
 * One station in one picture. at: where it stands by this picture alone. blur: infinite when
 * nothing like a station was there.
 */
class Glimpse(
    val k: Int,
    val eye: DoubleArray,
    val turning: Double,
    val at: DoubleArray,
    /**
     * How the body was expected to be turned, and how much further it is about the vertical, rad.
     */
    val start: DoubleArray,
    val turn: Double,
    val blur: Double,
    val runs: Int = 0,
) {
    val clear
        get() = blur < Judge.CLEAR
}

/** Looks for known stations where they should be, with the precise network only. */
class Glance(private val known: Known, private val trust: Double = 2.0) {
    private val rig = known.rig

    /** Recall carries the survey's outline corrections unchanged into the new world. */
    fun against(survey: Known, views: List<List<Backdrop>>, learn: Set<Int> = emptySet()): Room? {
        if (survey.fat !== known.fat || views.size != survey.bodies.size) return null
        return Room(survey, views, learn)
    }

    /** Matches the surroundings in the frame of the first answer, also after Recall or a leap. */
    inner class Room
    internal constructor(
        private val survey: Known,
        private val views: List<List<Backdrop>>,
        private val learn: Set<Int>,
    ) {
        private val finder = Backdrops(Recall(survey).rig)
        private var extra: Pair<Int, Backdrop>? = null

        /** Why the last picture did not supply a background fit. */
        var miss: String? = null
            private set

        fun has(k: Int) = k in views.indices && (views[k].directCount > 0 || k in learn)

        fun view(pose: Pose, cut: Cutter) = finder.view(pose, cut)

        fun view(pose: Pose, left: ByteArray, right: ByteArray) = finder.view(pose, left, right)

        fun match(pictures: List<Pair<Int, View>>, seen: List<Glimpse>): Pair<Int, Backing>? {
            extra = null
            val outlines = seen.filter { it.clear }.groupBy { it.k }
            val confirmed = pictures.filter { (k, _) -> (outlines[k]?.size ?: 0) >= 2 }
            val usable = confirmed.filter { has(it.first) }
            if (usable.isEmpty()) {
                miss = if (confirmed.isEmpty()) "outline" else "noRef"
                return null
            }
            val (k, view) =
                usable.firstOrNull { norm(it.second.pose.w) <= .5 }
                    ?: usable.minBy { norm(it.second.pose.w) }
            val second =
                usable
                    .filter { it.first == k && it.second !== view }
                    .minByOrNull { norm(it.second.pose.w) }
                    ?.second
            val moving = norm(view.pose.w) > .5
            if (moving && second == null) {
                miss = "motion"
                return null
            }
            val clear = outlines.getValue(k)
            miss = null
            val at = DoubleArray(3) { i -> median(DoubleArray(clear.size) { clear[it].at[i] }) }
            val old = survey.bodies[k]
            val side = tv(clear.first().start, sub(view.pose.p, at))
            val near =
                views[k]
                    .take(views[k].directCount)
                    .sortedBy { norm(sub(tv(old.r, sub(it.pose.p, old.p)), side)) }
                    .take(5)
                    .map(finder::solid)
            val scene = finder.read(view)
            val scenes = arrayListOf(scene)
            var matches = if (moving) emptyList() else finder.matches(near, scenes, old.p)
            var b = finder.align(matches, at)
            // A turn blurs the picture. Use two exposures together then, or when
            // one picture has too little overlap with the original views.
            if (second != null && near.isNotEmpty() && (b?.support ?: matches.size) < WALL_POINTS) {
                scenes += finder.read(second)
                matches = finder.matches(near, scenes, old.p)
                b = finder.align(matches, at)
            }
            // Never displace a survey view. Only fill a gap in coverage.
            if (b == null || b.support < WALL_POINTS) {
                // Each new point has one vote across all reference views.
                val points = scenes.sumOf { s -> s.eyes.sumOf { it.ray.size } }
                miss =
                    when {
                        near.isEmpty() -> "noRef"
                        points < WALL_POINTS -> "points n=$points"
                        b != null -> "matches n=${b.support}"
                        matches.size < WALL_POINTS -> "matches raw=${matches.size}"
                        else -> "noFit raw=${matches.size}"
                    }
                if (k in learn && views[k].directCount < 16 && norm(view.pose.w) <= .35) {
                    val fresh = finder.remember(scene)
                    if (
                        fresh != null &&
                            fresh.size >= WALL_POINTS &&
                            views.sumOf { group -> group.sumOf { it.size } } + fresh.size <=
                                Stored.MAX_POINTS
                    )
                        extra = k to fresh
                }
                return null
            }
            // DriftTracker estimates changes since placement. The match starts at the original survey.
            val turn = (b.yaw - turnAbout(old.r, known.bodies[k].r)).IEEErem(2 * PI)
            // One new ray can match several survey views, even in a single exposure.
            return k to Backing(turn, b.place, b.support, b.turnError, b.placeError)
        }

        /** Call after DriftTracker has accepted this look. Only feature descriptions survive. */
        fun extended(keep: DriftTracker): List<List<Backdrop>>? {
            val (k, fresh) = extra ?: return null
            extra = null
            val by = keep.toSurvey(survey, k) ?: return null
            val p = fresh.pose
            val pose = Pose(p.t, mm(by.r, p.r), by.at(p.p), mv(by.r, p.w), mv(by.r, p.v))
            val added = Backdrop(pose, fresh.places, fresh.marks, fresh.image)
            return views.mapIndexed { i, old -> if (i == k) old.withStation(added) else old }
        }
    }

    /** Whether both eyes see all of the station, from its front and not too far away. */
    fun shows(pose: Pose, body: Move): Boolean {
        val v = sub(pose.p, body.p)
        return norm(v) in .7..CAMERA_RANGE &&
            angle(mv(body.r, vec(0.0, 0.0, -1.0)), v) < 75 &&
            (0..1).all { eye ->
                box(pose, body, eye)?.let {
                    it[0] > EDGE &&
                        it[1] > EDGE &&
                        it[2] < rig.image.width - EDGE &&
                        it[3] < rig.image.rows - EDGE
                } == true
            }
    }

    /** x0 y0 x1 y1 of the outline in one eye (stretched rows). */
    private fun box(pose: Pose, body: Move, eye: Int): DoubleArray? {
        val c = rig.camera(pose, eye, null, 0, rig.lateAt(pose, eye, null, 0, body.p))
        val o = outline(rig, c, eye, body.r, body.p, known.shape) ?: return null
        val b = doubleArrayOf(1e9, 1e9, -1e9, -1e9)
        for (i in o.at.indices) {
            b[i % 2] = min(b[i % 2], o.at[i])
            b[2 + i % 2] = max(b[2 + i % 2], o.at[i])
        }
        return b
    }

    /**
     * body: where the station should be now. reach: how far it may be beside that, rad. Null when
     * the picture does not show that place.
     */
    fun look(net: Net, pose: Pose, k: Int, body: Move, reach: Double, cutter: Cutter) =
        look(net, pose, k, body, reach, cutter) { true }

    /** An interrupted search cannot vouch for a mount, even if an early guess fitted. */
    fun look(
        net: Net,
        pose: Pose,
        k: Int,
        body: Move,
        reach: Double,
        cutter: Cutter,
        timeLeft: () -> Boolean,
    ): Glimpse? {
        if (!shows(pose, body)) return null
        val m = reach * rig.n[0] + SLACK
        val eyes =
            List(2) {
                val b = box(pose, body, it)!!
                val x = max(0, (b[0] - m).toInt())
                val y = max(0, ((b[1] - m) / rig.image.stretch).toInt())
                val w = min(rig.image.width, (b[2] + m).toInt()) - x
                val h = min(rig.image.height, ((b[3] + m) / rig.image.stretch).toInt()) - y
                cutter.cut(it, x, y, w, h)
            }
        // The first picture of a session can be black. That does not mean that the station is gone.
        if (eyes.any(::black)) return null
        val sight = Sight(0, pose, eyes, 1.0)
        val layout = Layout(listOf(Listed("", body.r, DoubleArray(3))))
        var runs = 0
        fun read(p: Turned): Reading? {
            val q = DoubleArray(size(layout))
            q[0] = p.turn
            p.p.copyInto(q, 3)
            val ready = prepare(rig, layout, known.shape, sight, 0, 0, q, null) ?: return null
            runs++
            return finish(ready, net.run(ready.x[0], ready.x[1]), trust)
        }
        var best = Double.POSITIVE_INFINITY
        var at = Turned(body.p, 0.0)
        val away = sub(body.p, pose.p)
        // On a vertical sight line any horizontal axis spans the search plane.
        val right =
            if (away[0] == 0.0 && away[2] == 0.0) vec(1.0, 0.0, 0.0)
            else unit(cross(away, vec(0.0, 1.0, 0.0)))
        val up = unit(cross(right, away))
        // The network finds an outline only when it begins close to it. Try places around, too.
        for ((x, y) in PLACES) {
            if (hypot(x, y) * STEP > reach) break
            if (!timeLeft()) return null
            val l = norm(away) * STEP
            var p = Turned(add(add(body.p, right, x * l), up, y * l), 0.0)
            var r = read(p) ?: continue
            var still = false
            for (round in 0 until ROUNDS) {
                if (r.blur > MAYBE) break
                val next = fit(r, pose, body.r, p, k) ?: break
                still = norm(sub(next.p, p.p)) < .002 * norm(away)
                p = next
                if (still) break
                if (!timeLeft()) return null
                r = read(p) ?: break
            }
            if (!still) continue
            if (r.blur < best) {
                best = r.blur
                at = p
            }
            if (best < Judge.CLEAR) break
        }
        return Glimpse(k, pose.p, norm(pose.w), at.p, body.r, at.turn, best, runs)
    }

    private fun black(p: Patch): Boolean {
        for (i in p.rgb.indices step 13) if ((p.rgb[i].toInt() and 255) > BLACK) return false
        return true
    }

    private class Turned(val p: DoubleArray, val turn: Double)

    private fun residuals(r: Reading, pose: Pose, turn: DoubleArray, p: DoubleArray, k: Int) =
        r.obs.flatMap { o ->
            val c = rig.camera(pose, o.eye, null, 0, o.late)
            val u = DoubleArray(2)
            val side = known.squint * (o.eye - .5)
            List(o.s.size) { m ->
                val q =
                    tv(
                        c.r,
                        sub(add(p, mv(turn, vec(o.y[3 * m], o.y[3 * m + 1], o.y[3 * m + 2]))), c.o),
                    )
                rig.project(q[0], q[1], q[2], o.eye, u, 0)
                ((u[0] + side - o.t[2 * m]) * o.n[2 * m] +
                    (u[1] - o.t[2 * m + 1]) * o.n[2 * m + 1] +
                    known.fat[k]) / o.s[m]
            }
        }

    /** The place and the turn about the vertical that fit the outline best. */
    private fun fit(r: Reading, pose: Pose, body: DoubleArray, at: Turned, k: Int): Turned? {
        var x = doubleArrayOf(at.p[0], at.p[1], at.p[2], at.turn)
        fun all(x: DoubleArray) = residuals(r, pose, mm(rot(0.0, x[3], 0.0), body), x.copyOf(3), k)
        repeat(4) {
            val e = all(x)
            val j = List(4) { i -> all(x.copyOf().also { it[i] += 1e-5 }) }
            val a = DoubleArray(16)
            val b = DoubleArray(4)
            a[15] = 1 / (TURN * TURN)
            b[3] = -x[3] / (TURN * TURN)
            for (m in e.indices) {
                val w = 1 / sqrt(1 + e[m] * e[m] / 4)
                for (i in 0..3) {
                    val y = (j[i][m] - e[m]) / 1e-5
                    b[i] -= w * y * e[m]
                    for (l in 0..3) a[4 * i + l] += w * y * (j[l][m] - e[m]) / 1e-5
                }
            }
            x = add(x, back(cholesky(a, 4) ?: return null, 4, b))
        }
        return Turned(x.copyOf(3), x[3])
    }

    private companion object {
        const val EDGE = 14.0
        const val SLACK = 24.0
        const val BLACK = 10
        const val ROUNDS = 5
        const val STEP = .9 * DEG
        /** A body can seem to be turned as far as this, rad. */
        const val TURN = 4 * DEG
        /** Px of the small picture: something is there, a second look may show it clearly. */
        const val MAYBE = 1.0
        /** Even places around the middle, the nearest first, in units of STEP. */
        val PLACES =
            (-9..9)
                .flatMap { j -> (-13..13).map { i -> (i + .5 * j) to (.5 * sqrt(3.0) * j) } }
                .sortedBy { hypot(it.first, it.second) }
    }
}
