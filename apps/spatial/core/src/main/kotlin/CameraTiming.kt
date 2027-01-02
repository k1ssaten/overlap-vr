package io.github.haor.overlap.core

import java.util.Locale
import kotlin.math.sqrt

/** A shift in square pixels, and the motion of the station in px/ms. */
internal class ImageMotion(
    val frame: Int,
    val station: Int,
    val u: Double,
    val v: Double,
    val x: Double,
    val y: Double,
    val dx: Double,
    val dy: Double,
    val width: Int = PW,
)

/**
 * Start both eyes at the common readout time of this camera model. The final network readings are
 * fixed here. Do not use the fitted pose corrections or the assumed difference between eyes.
 */
internal fun Rig.motion(pose: Pose, o: Obs, body: Move): ImageMotion? {
    fun centre(camera: Camera): DoubleArray {
        val a = tv(camera.r, sub(body.p, camera.o))
        return DoubleArray(2).also { project(a[0], a[1], a[2], o.eye, it, 0) }
    }
    val point = centre(camera(pose, o.eye, null, 0))
    val t = late(point[0], point[1])
    val camera = camera(pose, o.eye, null, 0, t)
    val speed =
        sub(
            centre(camera(pose, o.eye, null, 0, t + .0005)),
            centre(camera(pose, o.eye, null, 0, t - .0005)),
        )
    // Fit the two components of a shift and a constant expansion of the outline.
    val a = DoubleArray(9)
    val b = DoubleArray(3)
    val uv = DoubleArray(2)
    for (i in o.s.indices) {
        val p =
            tv(camera.r, sub(body.at(vec(o.y[3 * i], o.y[3 * i + 1], o.y[3 * i + 2])), camera.o))
        project(p[0], p[1], p[2], o.eye, uv, 0)
        val n = vec(o.n[2 * i], o.n[2 * i + 1], 1.0)
        val d = n[0] * (o.t[2 * i] - uv[0]) + n[1] * (o.t[2 * i + 1] - uv[1])
        val w = 1 / (o.s[i] * o.s[i])
        for (j in 0..2) {
            b[j] += w * n[j] * d
            for (k in 0..2) a[3 * j + k] += w * n[j] * n[k]
        }
    }
    val shift = back(cholesky(a, 3) ?: return null, 3, b)
    return ImageMotion(
        o.f,
        o.k,
        point[0] - image.width * .5,
        point[1] - image.rows * .5,
        shift[0],
        shift[1],
        speed[0],
        speed[1],
        image.width,
    )
}

internal fun cameraTiming(rig: Rig, layout: Layout, r: Live.Result): String {
    val q = r.solution.q
    val pairs =
        r.used.mapIndexedNotNull { i, (k, s) ->
            val body = Move(stationTurn(q, layout, k), stationPlace(q, layout, k))
            val l = rig.motion(s.pose, r.obs[2 * i], body) ?: return@mapIndexedNotNull null
            val right = rig.motion(s.pose, r.obs[2 * i + 1], body) ?: return@mapIndexedNotNull null
            l to right
        }
    return timingReport(pairs, rig.n[31] * 1000)
}

/**
 * Each column is a two-dimensional predictor. Remove a separate constant for each station. This
 * keeps an error in the listed distance or the lens centres out of the timing estimate.
 */
private fun fit(pairs: List<Pair<ImageMotion, ImageMotion>>, stereo: Boolean): DoubleArray? {
    val n = if (stereo) 3 else 4
    val a = DoubleArray(n * n)
    val b = DoubleArray(n)
    for (group in pairs.groupBy { it.first.station }.values) {
        if (group.size < 2) continue
        val sum = DoubleArray(n + 1)
        for (axis in 0..1) {
            sum.fill(0.0)
            var total = 0.0
            for ((l, r) in group) {
                val dx = (l.dx + r.dx) / 2
                val dy = (l.dy + r.dy) / 2
                val speed = if (axis == 0) dx else dy
                val u = (l.u + r.u) / 2
                val v = (l.v + r.v) / 2
                val left = if (axis == 0) l.x else l.y
                val right = if (axis == 0) r.x else r.y
                // Limit the leverage of a fast, blurred turn. One px/ms already moves
                // an edge by one pixel for each millisecond of exposure.
                val w = 1 / (1 + dx * dx + dy * dy)
                // Relative scale and roll can look like a delay on a sweep in one direction.
                val zoom = if (axis == 0) u else v
                val roll = if (axis == 0) v else -u
                val row =
                    if (stereo) doubleArrayOf(speed, zoom, roll, right - left)
                    else doubleArrayOf(speed, speed * u / l.width, zoom, roll, (right + left) / 2)
                total += w
                for (j in row.indices) sum[j] += w * row[j]
                for (j in 0 until n) {
                    b[j] += w * row[j] * row[n]
                    for (k in 0 until n) a[j * n + k] += w * row[j] * row[k]
                }
            }
            for (j in 0 until n) {
                b[j] -= sum[j] * sum[n] / total
                for (k in 0 until n) a[j * n + k] -= sum[j] * sum[k] / total
            }
        }
    }
    if (a[0] < 1e-6) return null
    val lower = cholesky(a, n) ?: return null
    if ((0 until n).any { lower[it * n + it] * lower[it * n + it] < 1e-8 * a[it * n + it] })
        return null
    return back(lower, n, b).takeIf { it.all(Double::isFinite) }
}

internal class TimingFit(val value: DoubleArray, val spread: DoubleArray)

/** Leave out whole frames, not individual edges from the same exposure. */
internal fun timingFit(pairs: List<Pair<ImageMotion, ImageMotion>>, stereo: Boolean): TimingFit? {
    val frames = pairs.map { it.first.frame }.distinct()
    if (frames.size < 5) return null
    val value = fit(pairs, stereo) ?: return null
    val left = frames.map { f -> fit(pairs.filter { it.first.frame != f }, stereo) ?: return null }
    val spread =
        DoubleArray(value.size) { j ->
            val mean = left.sumOf { it[j] } / left.size
            sqrt(left.sumOf { (it[j] - mean) * (it[j] - mean) } * (left.size - 1) / left.size)
        }
    return TimingFit(value, spread)
}

internal fun timingReport(pairs: List<Pair<ImageMotion, ImageMotion>>, readout: Double): String {
    val eyes = timingFit(pairs, true)
    val both = timingFit(pairs, false)
    fun show(f: TimingFit?, j: Int, unit: String, scale: Double = 1.0, base: Double = 0.0) =
        if (f == null) "unknown"
        else
            "%.3f +/- %.3f %s"
                .format(Locale.ROOT, base + scale * f.value[j], scale * f.spread[j], unit)
    val skew = show(eyes, 0, "ms")
    val scale = show(eyes, 1, "%", 100.0)
    val columns = show(both, 1, "ms", base = readout)
    return "camera fit (${pairs.size} pairs, jackknife SE, log only): right-left $skew, " +
        "relative scale $scale, column readout $columns"
}
