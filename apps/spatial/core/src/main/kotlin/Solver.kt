package io.github.haor.overlap.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

private const val RAD = PI / 180

/**
 * One outline in one eye: points y in station axes should be seen at t, along n, with spread s. f:
 * number of the pose; late: when this part of the picture was read.
 */
class Obs(
    val f: Int,
    val eye: Int,
    val k: Int,
    val y: DoubleArray,
    val t: DoubleArray,
    val n: DoubleArray,
    val s: DoubleArray,
    val late: Double,
) {
    fun of(pose: Int) = if (pose == f) this else Obs(pose, eye, k, y, t, n, s, late)
}

/**
 * Moves all listed stations as one body so that the outlines fit. Every head pose may be a little
 * wrong, every body may be turned a little against its listed direction.
 */
class Solver(
    private val rig: Rig,
    private val layout: Layout,
    swell: Double = .15,
    squint: Double = .75,
    thin: Double = 0.0,
    jitter: Double = 1.0,
    /** How much more than usual a body may turn against its listed direction. */
    body: Double = 1.0,
) {
    private val nq = size(layout)
    /**
     * Expected size of each number: pitch and roll of a body show well in a picture, its yaw
     * hardly. The last number of each station (px) says how much too fat its outline looks: glare
     * and blur move all edges by a tenth of a pixel, which would otherwise be taken for a
     * centimetre of distance.
     */
    private val prior =
        DoubleArray(nq) {
            when {
                it == nq - 1 -> max(squint, 1e-6)
                // Differential yaw during a visit changes disparity even at fixed depth.
                it >= nq - 4 -> .04 * RAD * rig.n[0] / (nq - 1 - it)
                it >= 6 + 3 * layout.size -> swell
                it == 0 || it in 3..5 -> 9.0
                it < 3 -> TILT
                (it - 6) % 3 == 1 -> 3 * RAD * body
                else -> .8 * RAD * body
            }
        }
    private val mean =
        DoubleArray(nq) { if (it >= 6 + 3 * layout.size && it < nq - 1) thin else 0.0 }
    private val pose = DoubleArray(6) { jitter * if (it < 3) .05 * RAD else .002 }

    /** The part of the cost for bodies that look turned, or larger or smaller than they are. */
    fun bodies(q: DoubleArray) =
        (6 until nq - 4).sumOf { i -> ((q[i] - mean[i]) / prior[i]).let { it * it } }

    private fun cameras(d: DoubleArray, poses: List<Pose>, obs: List<Obs>) =
        Array(obs.size) { i ->
            val o = obs[i]
            rig.camera(poses[o.f], o.eye, d, 6 * o.f, o.late)
        }

    // Orthogonal over a uniform sweep. Higher orders have less freedom, so the
    // fit can represent one smooth bend without fitting independent frame noise.
    private fun shift(q: DoubleArray, time: Double) =
        q[nq - 1] +
            time * q[nq - 2] +
            (.5 * (3 * time * time - 1)) * q[nq - 3] +
            (.5 * time * (5 * time * time - 3)) * q[nq - 4]

    private fun residuals(
        q: DoubleArray,
        cameras: Array<Camera>,
        obs: List<Obs>,
        time: DoubleArray,
    ): Array<DoubleArray> {
        val r = Array(layout.size) { stationTurn(q, layout, it) }
        val p = Array(layout.size) { stationPlace(q, layout, it) }
        return Array(obs.size) { i ->
            val o = obs[i]
            one(
                o,
                cameras[i],
                r[o.k],
                p[o.k],
                q[6 + 3 * layout.size + o.k],
                shift(q, time[o.f]) * (o.eye - .5),
            )
        }
    }

    private fun one(
        o: Obs,
        c: Camera,
        r: DoubleArray,
        p: DoubleArray,
        fat: Double,
        side: Double,
    ): DoubleArray {
        val a =
            DoubleArray(9) {
                val i = it / 3
                val j = it % 3
                c.r[i] * r[j] + c.r[3 + i] * r[3 + j] + c.r[6 + i] * r[6 + j]
            }
        val b = tv(c.r, sub(p, c.o))
        val u = DoubleArray(2)
        return DoubleArray(o.s.size) { m ->
            val x = o.y[3 * m]
            val y = o.y[3 * m + 1]
            val z = o.y[3 * m + 2]
            rig.project(
                a[0] * x + a[1] * y + a[2] * z + b[0],
                a[3] * x + a[4] * y + a[5] * z + b[1],
                a[6] * x + a[7] * y + a[8] * z + b[2],
                o.eye,
                u,
                0,
            )
            ((u[0] + side - o.t[2 * m]) * o.n[2 * m] +
                (u[1] - o.t[2 * m + 1]) * o.n[2 * m + 1] +
                fat) / o.s[m]
        }
    }

    private fun loss(r: DoubleArray): Double {
        var s = 0.0
        for (x in r) s += 8 * (sqrt(1 + x * x / 4) - 1)
        return s
    }

    private fun cost(r: Array<DoubleArray>, q: DoubleArray, d: DoubleArray): Double {
        var s = 0.0
        for (a in r) s += loss(a)
        for (i in d.indices) {
            val e = d[i] / pose[i % 6]
            s += e * e
        }
        for (i in 0 until nq) if (prior[i] < 5) {
            val e = (q[i] - mean[i]) / prior[i]
            s += e * e
        }
        return s
    }

    /**
     * Normal equations for one iteration. A couples the room and stations. Each B belongs to one
     * pose. E connects that pose to the room, but never to another pose.
     */
    private inner class Equations(private val nf: Int) {
        val a = DoubleArray(nq * nq)
        val g = DoubleArray(nq)
        private val b = Array(nf) { DoubleArray(36) }
        private val e = Array(nf) { DoubleArray(6 * nq) }
        private val gd = DoubleArray(6 * nf)

        fun linearize(
            q: DoubleArray,
            d: DoubleArray,
            poses: List<Pose>,
            obs: List<Obs>,
            views: Array<Camera>,
            time: DoubleArray,
            r: Array<DoubleArray>,
        ) {
            // A change of station or room parameters cannot move a camera in headset space.
            val h = 1e-5
            val jq =
                Array(nq) { j ->
                    val y = q.copyOf()
                    y[j] += h
                    residuals(y, views, obs, time)
                }
            val jd =
                Array(6) { j ->
                    val y = d.copyOf()
                    for (f in 0 until nf) y[6 * f + j] += h
                    residuals(q, cameras(y, poses, obs), obs, time)
                }
            val x = DoubleArray(nq + 6)
            for (i in obs.indices) {
                val f = obs[i].f
                val ri = r[i]
                for (m in ri.indices) {
                    val w = 1 / sqrt(1 + ri[m] * ri[m] / 4)
                    for (j in 0 until nq) x[j] = (jq[j][i][m] - ri[m]) / h
                    for (j in 0 until 6) x[nq + j] = (jd[j][i][m] - ri[m]) / h
                    for (j in 0 until nq) {
                        val wj = w * x[j]
                        if (wj == 0.0) continue
                        g[j] += wj * ri[m]
                        for (l in 0 until nq) a[j * nq + l] += wj * x[l]
                        for (l in 0 until 6) e[f][l * nq + j] += wj * x[nq + l]
                    }
                    for (j in 0 until 6) {
                        val wj = w * x[nq + j]
                        gd[6 * f + j] += wj * ri[m]
                        for (l in 0 until 6) b[f][j * 6 + l] += wj * x[nq + l]
                    }
                }
            }
        }

        fun addPriors(q: DoubleArray, d: DoubleArray) {
            for (j in 0 until nq) {
                a[j * nq + j] += 1 / (prior[j] * prior[j])
                if (prior[j] < 5) g[j] += (q[j] - mean[j]) / (prior[j] * prior[j])
            }
            for (f in 0 until nf) {
                for (j in 0 until 6) {
                    b[f][7 * j] += 1 / (pose[j] * pose[j])
                    gd[6 * f + j] += d[6 * f + j] / (pose[j] * pose[j])
                }
                b[f] = cholesky(b[f], 6)!!
            }
        }

        /** Form the Schur complement. Keep the pose factors for back substitution. */
        fun eliminatePoses() {
            for (f in 0 until nf) {
                val y = Array(nq) { j -> back(b[f], 6, DoubleArray(6) { e[f][it * nq + j] }) }
                val z = back(b[f], 6, DoubleArray(6) { gd[6 * f + it] })
                for (j in 0 until nq) {
                    for (l in 0 until nq) {
                        var s = 0.0
                        for (m in 0 until 6) s += e[f][m * nq + l] * y[j][m]
                        a[j * nq + l] -= s
                    }
                    var s = 0.0
                    for (m in 0 until 6) s += e[f][m * nq + j] * z[m]
                    g[j] -= s
                }
            }
            for (j in 0 until nq) for (l in 0 until j) {
                val s = (a[j * nq + l] + a[l * nq + j]) / 2
                a[j * nq + l] = s
                a[l * nq + j] = s
            }
        }

        fun poseStep(d: DoubleArray, dq: DoubleArray): DoubleArray {
            val d2 = d.copyOf()
            for (f in 0 until nf) {
                val y =
                    back(
                        b[f],
                        6,
                        DoubleArray(6) { i ->
                            var s = gd[6 * f + i]
                            for (j in 0 until nq) s += e[f][i * nq + j] * dq[j]
                            s
                        },
                    )
                for (i in 0 until 6) d2[6 * f + i] -= y[i]
            }
            return d2
        }
    }

    private fun covariance(l: DoubleArray, q: DoubleArray): Pair<DoubleArray, Double> {
        val k = DoubleArray(nq * nq)
        for (j in 0 until nq) {
            val y = back(l, nq, DoubleArray(nq) { if (it == j) 1.0 else 0.0 })
            for (i in 0 until nq) k[i * nq + j] = y[i]
        }
        // Compare with a stationary rig. If all three drift modes together move by less
        // than one posterior SD, condition on no drift and include the entire change of
        // the answer as uncertainty. Otherwise keep the full marginal uncertainty.
        val t = nq - 4
        val h = DoubleArray(9) { k[(t + it / 3) * nq + t + it % 3] }
        val lower = cholesky(h, 3) ?: return k to .0
        val modes = q.copyOfRange(t, t + 3)
        val w = back(lower, 3, modes)
        val signal = dot(w, modes)
        if (signal >= 1) return k to signal
        val rows = Array(nq) { i -> k.copyOfRange(i * nq + t, i * nq + t + 3) }
        for (i in 0 until nq) {
            val projected = back(lower, 3, rows[i])
            for (j in 0 until nq) {
                k[i * nq + j] += dot(w, rows[i]) * dot(w, rows[j]) - dot(projected, rows[j])
            }
        }
        return k to signal
    }

    fun solve(
        start: DoubleArray,
        poses: List<Pose>,
        obs: List<Obs>,
        steps: Int = 6,
        d0: DoubleArray? = null,
    ): Solution {
        var q = start.copyOf()
        val nf = poses.size
        var d = d0?.copyOf() ?: DoubleArray(6 * nf)
        // A common offset cannot explain two stations seen before and after the strap settles.
        // The constant term is the mean over the time interval, used again for later looks.
        val first = poses.minOfOrNull { it.t } ?: .0
        val span = (poses.maxOfOrNull { it.t } ?: first) - first
        val time = DoubleArray(nf) { (2 * (poses[it].t - first) - span) / max(1.0, span) }
        var views = cameras(d, poses, obs)
        var r = residuals(q, views, obs, time)
        var c = cost(r, q, d)
        var lam = 1e-3
        var factor: DoubleArray? = null
        for (step in 0 until steps) {
            val equations = Equations(nf)
            equations.linearize(q, d, poses, obs, views, time, r)
            equations.addPriors(q, d)
            equations.eliminatePoses()
            // Only the last successful factor contributes to the reported covariance.
            factor = cholesky(equations.a, nq) ?: factor
            var better = false
            val before = c
            for (go in 0 until 8) {
                val m = equations.a.copyOf()
                for (j in 0 until nq) m[j * nq + j] *= 1 + lam
                val l = cholesky(m, nq)
                if (l == null) {
                    lam *= 10
                    continue
                }
                val dq = mul(back(l, nq, equations.g), -1.0)
                val q2 = add(q, dq)
                val d2 = equations.poseStep(d, dq)
                val nextViews = cameras(d2, poses, obs)
                val r2 = residuals(q2, nextViews, obs, time)
                val c2 = cost(r2, q2, d2)
                if (c2 < c) {
                    q = q2
                    d = d2
                    views = nextViews
                    r = r2
                    c = c2
                    lam /= 5
                    better = true
                    break
                }
                lam *= 10
            }
            if (!better || before - c < 1e-4 * before) break
        }
        val uncertainty = factor?.let { covariance(it, q) }
        return Solution(
            q,
            d,
            c,
            uncertainty?.first,
            DoubleArray(obs.size) { loss(r[it]) },
            uncertainty?.second ?: .0,
        )
    }

    companion object {
        fun largest(q: DoubleArray, from: Int) = max(abs(q[from]), abs(q[from + 2])) / RAD
    }
}
