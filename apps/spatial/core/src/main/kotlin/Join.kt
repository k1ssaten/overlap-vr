package io.github.haor.overlap.core

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.sqrt

/** A rigid move: x -> r * x + p. */
class Move(val r: DoubleArray, val p: DoubleArray) {
    fun at(x: DoubleArray) = add(mv(r, x), p)

    operator fun times(b: Move) = Move(mm(r, b.r), at(b.p))

    fun back(): Move {
        val t = transpose(r)
        return Move(t, mul(mv(t, p), -1.0))
    }

    companion object {
        val NONE = Move(rot(0.0, 0.0, 0.0), DoubleArray(3))
    }
}

/** Rotation vector of a rotation matrix. */
fun turnOf(r: DoubleArray): DoubleArray {
    val v = vec(r[7] - r[5], r[2] - r[6], r[3] - r[1])
    val s = norm(v) / 2
    val c = (r[0] + r[4] + r[8] - 1) / 2
    val a = kotlin.math.atan2(s, c)
    if (c < 0 && s < 1e-6) {
        // At a half turn the skew part vanishes. The symmetric part still gives the axis.
        val k = (0..2).maxBy { r[4 * it] }
        val axis =
            DoubleArray(3) { i -> if (i == k) r[4 * k] - c else (r[3 * i + k] + r[3 * k + i]) / 2 }
        return mul(unit(axis), if (dot(axis, v) < 0) -a else a)
    }
    return if (s < 1e-9) mul(v, .5) else mul(v, a / (2 * s))
}

/**
 * Joins two rooms that watch the same head: the room of the camera poses (PoseTrack) and the room
 * in which the headset draws (Stage). The head frames of the two may differ a little and the second
 * pose comes with an unknown delay; both are found from the movement of the head.
 */
class Join {
    private companion object {
        /** What is left over at most when both rooms stood still, mm. */
        const val FITS = 3.0
        /** A position step is visible below the angular uncertainty of a late pose. */
        const val STEP = .01
        const val TURN = .02
        /** Short sweeps give nearly the same fit for many pairs of head and floor angles. */
        const val WIDE = 60.0
        const val ANGLE_NOISE = .0006
        /** The headset tells the head as it will be when the picture is seen, s. */
        const val USUAL = -.02
        const val WAITS = .1
        /** The tracking can pause for a moment. The drawing room does not move meanwhile, s. */
        const val HOLDS = 3.0
    }

    /** t: when it came. at: the same without the time by which it came later than others. */
    private class Seen(val t: Double, val r: DoubleArray, val p: DoubleArray, var at: Double = t)

    /**
     * room: camera room -> drawing room. rms: what is left over, mm and deg. moved: how much the
     * head turned (deg) while this was found.
     */
    class Result(
        val room: Move,
        val head: Move,
        val delay: Double,
        val mm: Double,
        val deg: Double,
        val n: Int,
        val moved: Double,
    )

    private val seen = ArrayList<Seen>()
    private var calibration: Result? = null
    /** The last solve gives a yaw reference only until the Stage moves. */
    private var sameStage = false
    private var drawn: Move? = null
    private var drawnAt = .0
    /** The newest pose that cut() has compared, and the newest one that came in time. */
    private var checked: Seen? = null
    private var punctual: Seen? = null
    @Volatile
    var result: Result? = null
        private set

    val size
        get() = synchronized(seen) { seen.size }

    /** A head pose in the drawing room, at the moment it arrived (s, same clock as the track). */
    fun add(t: Double, p: DoubleArray, q: DoubleArray) =
        synchronized(seen) {
            if (seen.isEmpty() || t > seen.last().t) {
                seen += Seen(t, quatMatrix(q), p)
                if (seen.size > 5400) seen.subList(0, 1350).clear()
            }
        }

    val latest
        get() = synchronized(seen) { seen.lastOrNull()?.t ?: .0 }

    fun clear() {
        synchronized(seen) {
            seen.clear()
            checked = null
            punctual = null
        }
        result = null
        calibration = null
        sameStage = false
        drawn = null
    }

    /**
     * Forgets the poses from before a jump of the drawing room: a new Stage first tells the head in
     * the coordinates of the last one, and the system can find the floor again. If the head hardly
     * moves, a mix of both rooms would else fit a wrong head frame.
     *
     * A pose that came late is no jump: it lies where the head was a moment ago. So the way of the
     * head is searched back to the pose before. What lies beside the way or ahead on it is a jump.
     */
    private fun cut(track: PoseTrack) =
        synchronized(seen) {
            val known = result
            val delay = known?.delay ?: USUAL
            val back = (known?.head ?: Move.NONE).back()
            var i = seen.size
            while (i > 0 && seen[i - 1].t > (checked?.t ?: -1.0)) i--
            var first = 0
            for (k in i until seen.size) {
                val b = seen[k]
                val end = b.t - delay
                // The track may not reach so far yet. Then this pose waits for the next time.
                val due = track.at(end) ?: continue
                val before = checked
                checked = b
                val a = punctual
                val u = a?.let { track.at(it.t - delay) }
                if (a == null || u == null) {
                    punctual = b
                    continue
                }
                val room = Move(a.r, a.p) * back * Move(u.r, u.p).back()
                val here = Move(b.r, b.p) * back
                fun off(w: Pose): Double {
                    val g = room * Move(w.r, w.p)
                    val far = norm(sub(w.p, u.p)) + norm(turnOf(mm(transpose(u.r), w.r)))
                    // Without the head frame a long way is not known well.
                    val extra = (if (known == null) .1 else .03) * far
                    return max(
                        norm(sub(g.p, here.p)) / (STEP + extra),
                        norm(turnOf(mm(transpose(g.r), here.r))) / (TURN + extra),
                    )
                }
                var best = off(due)
                if (best < .5) {
                    punctual = b
                    continue
                }
                var at = end
                fun search(from: Double, to: Double, step: Double) {
                    var t = to
                    while (t > from) {
                        val e = track.at(t)?.let(::off)
                        if (e != null && e < best) {
                            best = e
                            at = t
                        }
                        t -= step
                    }
                }
                val least = before!!.at - delay
                if (known == null) search(least - .04, end + .03, .004)
                else {
                    search(least, end + .006, .004)
                    search(max(least, at - .004), at + .004, .0005)
                    b.at = at + delay
                }
                if (best > 1) {
                    first = k
                    b.at = b.t
                    punctual = b
                } else if (known != null && b.t - a.t > WAITS) {
                    // Now and then a pose comes in time. If none does, the room has jumped back
                    // along the way, and the one that seems least late came in time.
                    first = k
                    while (first > 0 && seen[first - 1].t > a.t) first--
                    val new = seen.subList(first, k + 1)
                    val best = new.maxBy { it.at - it.t }
                    val shift = best.at - best.t
                    for (s in new) s.at -= shift
                    punctual = best
                }
            }
            if (first > 0) {
                seen.subList(0, first).clear()
                sameStage = false
            }
        }

    /** Finds everything from the last seconds. Call it now and then, off the main thread. */
    fun solve(track: PoseTrack, seconds: Double = 25.0): Result? {
        cut(track)
        var best: Result? = null
        var length = seconds
        // If the system moves the floor, a shorter time may lie wholly after the step.
        while (length > 2.5) {
            val r = solveLast(track, length) ?: break
            if (best == null || r.mm < best.mm / 2) best = r
            if (best.mm < FITS) break
            length /= 2
        }
        val old = result
        if (best == null || old != null && best.mm > max(FITS, 3 * old.mm)) return old
        if (best.moved >= WIDE && best.moved > (calibration?.moved ?: .0)) calibration = best
        sameStage = true
        result = best
        return best
    }

    private fun solveLast(track: PoseTrack, seconds: Double): Result? {
        val all =
            synchronized(seen) {
                val end = seen.lastOrNull()?.t ?: return null
                seen.filter { it.t > end - seconds }
            }
        if (all.size < 120) return null
        val pick = all.filterIndexed { i, _ -> i % max(1, all.size / 180) == 0 }
        val known = calibration ?: result
        val base = known?.room?.r ?: Move.NONE.r
        val frame = known?.head ?: Move.NONE
        val from = transpose(pick.first().r)
        val sweep = pick.maxOf { norm(turnOf(mm(from, it.r))) } * 180 / PI
        val wide = sweep >= WIDE && sweep > (calibration?.moved ?: .0)
        val timed = calibration != null && !wide
        val delay = known?.delay ?: USUAL
        val delays = if (timed) listOf(delay) else listOf(delay, .0, .02, .04)
        fun best(floor: DoubleArray?) =
            delays.mapNotNull { fit(track, pick, it, floor, frame, timed) }.minByOrNull { it.first }
        val fixed = best(base) ?: return null
        // A different head convention can contradict a level floor even on the first small
        // sweep. A single late pose cannot explain a persistent difference in the up axes.
        val different =
            known == null &&
                sweep >= 4 &&
                pick.count { s ->
                    val w = track.at(s.at - USUAL) ?: return@count false
                    val r = mm(s.r, transpose(w.r))
                    norm(vec(r[1], .0, r[7])) > .03
                } > pick.size / 2
        // Eight more parameters must pay for themselves in the likelihood of the poses (BIC).
        val free =
            if (wide || different)
                best(null)?.takeIf {
                    fixed.first - it.first > 8 * kotlin.math.ln(pick.size.toDouble())
                }
            else null
        val x = (free ?: fixed).second
        val room =
            Move(if (free == null) mm(rot(.0, x[1], .0), base) else rot(x, 0), x.copyOfRange(3, 6))
        val head = if (free == null) frame else Move(rot(x, 6), x.copyOfRange(9, 12))
        var a = 0.0
        var b = 0.0
        var n = 0
        var turn = 0.0
        var first: DoubleArray? = null
        for (s in pick) {
            val w = track.at(s.at - x[12]) ?: continue
            val g = room * Move(w.r, w.p) * head
            val e = norm(sub(g.p, s.p))
            val f = norm(turnOf(mm(transpose(g.r), s.r)))
            a += e * e
            b += f * f
            n++
            if (first == null) first = s.r
            turn = max(turn, norm(turnOf(mm(transpose(first), s.r))))
        }
        if (n < 60) return null
        return Result(
            room,
            head,
            x[12],
            1e3 * sqrt(a / n),
            sqrt(b / n) * 180 / PI,
            n,
            turn * 180 / PI,
        )
    }

    /**
     * The join of this moment from the newest poses, for drawing: it follows a new centre of the
     * drawing room at once.
     */
    fun now(track: PoseTrack, seconds: Double = .7): Move? {
        cut(track)
        val k = result ?: return null
        val back = k.head.back()
        val all =
            synchronized(seen) {
                val end = seen.lastOrNull()?.t ?: return null
                var i = seen.size
                while (i > 0 && seen[i - 1].t > end - seconds) i--
                seen.subList(i, seen.size).toList()
            }
        var sine = .0
        var cosine = .0
        var uncertain = .0
        val a = DoubleArray(3)
        val b = DoubleArray(3)
        var sum = 0.0
        val base = k.room.r
        val inverseBase = transpose(base)
        for (s in all) {
            val w = track.at(s.at - k.delay) ?: continue
            val weight = 1 / (1 + 4 * dot(w.w, w.w))
            val head = Move(s.r, s.p) * back
            val r = mm(mm(head.r, transpose(w.r)), inverseBase)
            // Recentring changes yaw and position. Both rooms keep their vertical axes.
            // About 2 ms of scatter in arrival time, on top of 0.6 mrad of angular noise.
            val timing = .002 * w.w[1] / ANGLE_NOISE
            val yaw = 1 / (1 + timing * timing)
            uncertain += 1 - yaw
            sine += yaw * (r[2] - r[6])
            cosine += yaw * (r[0] + r[8])
            for (i in 0..2) {
                a[i] += weight * w.p[i]
                b[i] += weight * head.p[i]
            }
            sum += weight
        }
        if (sum <= 0) return null
        // Use the last fit only for the yaw lost to timing noise, at most to the precision
        // of its mean. A recenter invalidates it at once. A yaw contributes twice its cosine.
        if (sameStage) {
            val scatter = k.deg * PI / 180 / ANGLE_NOISE
            cosine += 2 * minOf(uncertain, k.n / (1 + scatter * scatter))
        }
        val r = mm(rot(.0, atan2(sine, cosine), .0), base)
        return Move(r, sub(mul(b, 1 / sum), mv(r, mul(a, 1 / sum))))
    }

    /**
     * The same, but it stays during a short pause of the tracking. Without this all marks would
     * go and be drawn again from the start. t: now, on the clock of the poses.
     */
    fun held(track: PoseTrack, t: Double): Move? {
        now(track)?.let {
            drawn = it
            drawnAt = t
        }
        return drawn?.takeIf { t - drawnAt < HOLDS }
    }

    // x: turn and place of the room, turn and place of the head frame, delay.
    private fun fit(
        track: PoseTrack,
        seen: List<Seen>,
        delay: Double,
        base: DoubleArray?,
        frame: Move,
        timed: Boolean,
    ): Pair<Double, DoubleArray>? {
        val s0 =
            seen.firstNotNullOfOrNull { s -> track.at(s.at - delay)?.let { s to it } }
                ?: return null
        val x = DoubleArray(13)
        fun rotation(x: DoubleArray) = if (base == null) rot(x, 0) else mm(rot(.0, x[1], .0), base)
        val pose = Move(s0.second.r, s0.second.p) * frame
        val start = mm(s0.first.r, transpose(pose.r))
        if (base == null) turnOf(start).copyInto(x)
        else {
            val r = mm(start, transpose(base))
            x[1] = atan2(r[2] - r[6], r[0] + r[8])
        }
        sub(s0.first.p, mv(rotation(x), pose.p)).copyInto(x, 3)
        turnOf(frame.r).copyInto(x, 6)
        frame.p.copyInto(x, 9)
        x[12] = delay
        // Both rooms have a level floor, and both head frames are nearly the same.
        val loose =
            doubleArrayOf(.03, 9.0, .03, 99.0, 99.0, 99.0, .05, .05, .05, .15, .15, .15, .08)
        // Twelve derivatives change a transform but leave the same sampling times.
        val samples = arrayOfNulls<Pose>(seen.size)
        fun off(x: DoubleArray): DoubleArray {
            val out = DoubleArray(6 * seen.size + 13)
            val r = rotation(x)
            val p = vec(x[3], x[4], x[5])
            val room = Move(r, p)
            val head = Move(rot(x, 6), vec(x[9], x[10], x[11]))
            for ((i, s) in seen.withIndex()) {
                val time = s.at - x[12]
                val w =
                    samples[i]?.takeIf { it.t == time && track.retains(it) }
                        ?: track.at(time)?.also { samples[i] = it }
                        ?: continue
                val g = room * Move(w.r, w.p) * head
                val e = turnOf(mm(transpose(g.r), s.r))
                val k = 1 / (1 + 2 * norm(w.w))
                for (j in 0..2) {
                    out[6 * i + j] = k * e[j] / ANGLE_NOISE
                    out[6 * i + 3 + j] = k * (g.p[j] - s.p[j]) / .001
                }
            }
            val tilt = vec(r[1], 0.0, r[7])
            out[6 * seen.size] = tilt[0] / loose[0]
            out[6 * seen.size + 2] = tilt[2] / loose[2]
            for (j in 6..11) out[6 * seen.size + j] = x[j] / loose[j]
            out[out.lastIndex] = (x[12] - USUAL) / loose[12]
            return out
        }
        fun cost(e: DoubleArray): Double {
            var c = 0.0
            for (i in 0 until seen.size) {
                var s = 0.0
                for (j in 0..5) s += e[6 * i + j] * e[6 * i + j]
                c += 9 * kotlin.math.ln(1 + s / 9)
            }
            for (j in 6 * seen.size until e.size) c += e[j] * e[j]
            return c
        }
        val active =
            when {
                base == null -> IntArray(13) { it }
                timed -> intArrayOf(1, 3, 4, 5)
                else -> intArrayOf(1, 3, 4, 5, 12)
            }
        val count = active.size
        var e = off(x)
        var c = cost(e)
        var damp = 1e-4
        repeat(25) {
            val jac =
                Array(count) { h ->
                    val j = active[h]
                    val step = if (j == 12) 1e-4 else 1e-5
                    val y = x.copyOf()
                    y[j] += step
                    val f = off(y)
                    DoubleArray(e.size) { (f[it] - e[it]) / step }
                }
            val m = DoubleArray(count * count)
            val v = DoubleArray(count)
            var w = 1.0
            for (i in e.indices) {
                if (i == 6 * seen.size) w = 1.0
                else if (i < 6 * seen.size && i % 6 == 0) {
                    var s = 0.0
                    for (j in 0..5) s += e[i + j] * e[i + j]
                    w = 1 / (1 + s / 9)
                }
                for (a in active.indices) {
                    v[a] += w * jac[a][i] * e[i]
                    for (b in 0..a) m[count * a + b] += w * jac[a][i] * jac[b][i]
                }
            }
            for (a in active.indices) for (b in 0 until a) m[count * b + a] = m[count * a + b]
            var done = false
            for (tries in 0 until 6) {
                val n = m.copyOf()
                for (a in active.indices) n[(count + 1) * a] += damp * (m[(count + 1) * a] + 1e-9)
                val l = cholesky(n, count)
                if (l == null) {
                    damp *= 10
                    continue
                }
                val d = back(l, count, v)
                val y = x.copyOf()
                for (i in active.indices) y[active[i]] -= d[i]
                val f = off(y)
                val g = cost(f)
                if (g < c) {
                    done = c - g < 1e-6 * c
                    y.copyInto(x)
                    e = f
                    c = g
                    damp = max(1e-9, damp / 5)
                    break
                }
                damp *= 6
                if (tries == 5) done = true
            }
            if (done) return c to x
        }
        return c to x
    }
}

/**
 * Best rigid move between two lists of places, each with a turn of its own that counts for `arm`
 * metres.
 */
fun settle(from: List<Move>, to: List<Move>, arm: Double = .5): Move {
    fun cloud(m: Move) =
        listOf(m.p, m.at(vec(arm, 0.0, 0.0)), m.at(vec(0.0, arm, 0.0)), m.at(vec(0.0, 0.0, arm)))
    val a = from.flatMap(::cloud)
    val b = to.flatMap(::cloud)
    val ca = mul(a.reduce { x, y -> add(x, y) }, 1.0 / a.size)
    val cb = mul(b.reduce { x, y -> add(x, y) }, 1.0 / b.size)
    var r = mm(to[0].r, from[0].back().r)
    repeat(30) {
        val m = DoubleArray(9)
        val v = DoubleArray(3)
        for (i in a.indices) {
            val x = mv(r, sub(a[i], ca))
            val y = sub(b[i], cb)
            val e = cross(x, y)
            for (j in 0..2) {
                v[j] += e[j]
                for (k in 0..2) m[3 * j + k] += (if (j == k) dot(x, x) else 0.0) - x[j] * x[k]
            }
        }
        val l = cholesky(m, 3) ?: return@repeat
        val d = back(l, 3, v)
        r = mm(rot(d), r)
    }
    return Move(r, sub(cb, mv(r, ca)))
}

/** Where a wrong direction of a station is judged: about as far as the user stands from it, m. */
private const val REACH = 2.0

/**
 * The largest miss after the best rigid move between two lists of places: a distance, or the way
 * that a turn makes at [REACH]. Distances alone say too little: when one of two stations goes to
 * the side, the distance between them stays the same and the whole room turns with it.
 */
fun miss(from: List<Move>, to: List<Move>): Double {
    val m = settle(from, to, .3)
    return from.indices.maxOf { i ->
        val at = m * from[i]
        max(norm(sub(at.p, to[i].p)), norm(turnOf(mm(transpose(at.r), to[i].r))) * REACH)
    }
}
