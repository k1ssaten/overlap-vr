package io.github.haor.overlap.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln

/**
 * Asks the precise network if a thing that the finder has found has the outline of a base station.
 * The finder sometimes takes a camera or a plug with a small lamp for one. Around such a thing the
 * network sees no clear outline.
 *
 * key: the points that the finder gives, in station axes (m).
 */
class Judge(
    private val rig: Rig,
    private val shapes: List<Shape>,
    private val key: DoubleArray,
    private val net: Net,
    private val trust: Double = 2.0,
) {
    /**
     * The size of the station is known. Else a 2.0 can pass for a 1.0 that is 15 % farther away.
     */
    val sized = shapes.distinctBy { it.generation }.size < 2

    /** Pose of the station from the finder's points in one eye. */
    fun guess(s: Spot): Move? {
        val n = key.size / 3
        val side = s.rays.map { d -> unit(cross(d, if (abs(d[1]) < .9) UP else ASIDE)) }
        val up = s.rays.mapIndexed { i, d -> cross(side[i], d) }
        fun residuals(m: Move): DoubleArray? {
            val out = DoubleArray(2 * n)
            for (i in 0 until n) {
                val p = sub(m.at(vec(key[3 * i], key[3 * i + 1], key[3 * i + 2])), s.o)
                val z = dot(p, s.rays[i])
                if (z < .1) return null
                out[2 * i] = dot(p, side[i]) / z
                out[2 * i + 1] = dot(p, up[i]) / z
            }
            return out
        }
        fun moved(m: Move, x: DoubleArray) = Move(mm(rot(x), m.r), add(m.p, vec(x[3], x[4], x[5])))
        var best: Move? = null
        var least = Double.MAX_VALUE
        val front = facing(add(s.o, s.r, s.z), s.o)
        for (yaw in doubleArrayOf(-.8, 0.0, .8)) for (roll in doubleArrayOf(0.0, PI)) {
            var m = Move(mm(mm(front.r, rot(0.0, yaw, 0.0)), rot(0.0, 0.0, roll)), front.p)
            var e = residuals(m) ?: continue
            for (go in 0 until 12) {
                val j =
                    Array(6) { k ->
                        val x = DoubleArray(6).apply { this[k] = STEP }
                        val f = residuals(moved(m, x)) ?: return@Array DoubleArray(2 * n)
                        DoubleArray(2 * n) { (f[it] - e[it]) / STEP }
                    }
                val a = DoubleArray(36)
                val b = DoubleArray(6)
                for (r in 0..5) {
                    for (c in 0..5) a[6 * r + c] = dot(j[r], j[c]) + if (r == c) 1e-6 else 0.0
                    b[r] = -dot(j[r], e)
                }
                val l = cholesky(a, 6) ?: break
                val x = back(l, 6, b)
                val big = maxOf(abs(x[0]), abs(x[1]), abs(x[2]))
                if (big > .5) for (i in x.indices) x[i] *= .5 / big
                val next = moved(m, x)
                val f = residuals(next) ?: break
                val better = dot(f, f) < dot(e, e)
                if (!better && go > 3) break
                m = next
                e = f
            }
            if (dot(e, e) < least) {
                least = dot(e, e)
                best = m
            }
        }
        return best
    }

    /**
     * blur: how unsure the network is about the outline, px of its small picture. at: the pose of
     * the station, from this one look. shape: the one that fits best. squint: how far the outline
     * in the right eye is beside the place that the lens numbers give, px.
     */
    class Seen(
        val blur: Double,
        val at: Move,
        val shape: Shape,
        val squint: Double = 0.0,
        val obs: List<Obs> = emptyList(),
    )

    /**
     * Null: not to be told. unsure: spread of the angle between the eyes, px. When it is large, the
     * size of the outline gives the distance, and the look tells the angle. away: the distance as
     * the movement of the head has shown it, m. Only a shape of the right size fits there.
     */
    fun look(
        s: Spot,
        unsure: Double = .75,
        rounds: Int = 3,
        away: Double? = null,
    ): Seen? {
        val start = guess(s) ?: return null
        var least = Double.MAX_VALUE
        var seen: Seen? = null
        var fits = false
        nextShape@ for (shape in shapes) {
            var at = start
            var last: Reading? = null
            var cost = 0.0
            var squint = 0.0
            for (round in 0 until rounds) {
                val layout = Layout(listOf(Listed("", at.r, DoubleArray(3))))
                val q = DoubleArray(size(layout))
                at.p.copyInto(q, 3)
                q[q.size - 1] = squint
                // If the fit leaves a crop, the previous reading describes a different pose.
                val ready =
                    prepare(rig, layout, shape, s.sight, 0, 0, q, null) ?: continue@nextShape
                val reading = finish(ready, net.run(ready.x[0], ready.x[1]), trust)
                last = reading
                val a =
                    Solver(rig, layout, squint = unsure, body = 5.0)
                        .solve(q, listOf(s.sight.pose), reading.obs, 4)
                cost = a.cost
                squint = a.q.last()
                at = Move(stationTurn(a.q, layout, 0), stationPlace(a.q, layout, 0))
            }
            val right = away != null && sameSize(norm(sub(at.p, s.o)), away)
            if (
                last != null &&
                    (right && !fits || right == fits && cost < least) &&
                    inView(s.sight, shape, at)
            ) {
                fits = right
                least = cost
                seen = Seen(last.blur, at, shape, squint, last.obs)
            }
        }
        return seen
    }

    // The last solver update has no following crop to check the new pose.
    private fun inView(sight: Sight, shape: Shape, at: Move): Boolean {
        for (e in 0..1) {
            val late = rig.lateAt(sight.pose, e, null, 0, at.p)
            val cam = rig.camera(sight.pose, e, null, 0, late)
            val g = outline(rig, cam, e, at.r, at.p, shape) ?: return false
            for (i in g.ids.indices) {
                val x = g.at[2 * i]
                val y = g.at[2 * i + 1] / rig.image.stretch
                if (!sight.eyes[e].holds(x, y, x, y)) return false
            }
        }
        return true
    }

    companion object {
        private const val STEP = 1e-5
        private val UP = vec(0.0, 1.0, 0.0)
        private val ASIDE = vec(1.0, 0.0, 0.0)
        /** Below this it is a station. */
        const val CLEAR = .6

        /** A 1.0 in place of a 2.0 seems 6 to 12 % farther away, the right shape 1 to 3 %. */
        fun sameSize(a: Double, b: Double) = abs(ln(a / b)) < .05
    }
}
