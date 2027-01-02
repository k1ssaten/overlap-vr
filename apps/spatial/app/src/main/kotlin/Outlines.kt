package io.github.haor.overlap

import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Shape
import io.github.haor.overlap.core.mm
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * A wire frame shows the back through the real box. Instead, pick the outside edges seen from the
 * head. Keep the points in 3D so the two eyes still see them at the right depth. All stations share
 * this scratch space. No meshes are built while looking around.
 */
internal class Silhouette(capacity: Int) {
    val x = DoubleArray(capacity)
    val y = DoubleArray(capacity)
    val z = DoubleArray(capacity)
    private val u = DoubleArray(capacity)
    private val v = DoubleArray(capacity)
    val path = IntArray(LIMIT + 1)
    private val peak = IntArray(LIMIT)
    private val error = DoubleArray(LIMIT)

    fun trace(points: DoubleArray, r: DoubleArray, distance: Double): Int {
        val n = points.size / 3
        var left = 0
        var right = 0
        for (i in 0 until n) {
            val a = points[3 * i]
            val b = points[3 * i + 1]
            val c = points[3 * i + 2]
            x[i] = r[0] * a + r[1] * b + r[2] * c
            y[i] = r[3] * a + r[4] * b + r[5] * c
            z[i] = r[6] * a + r[7] * b + r[8] * c
            val scale = distance / (distance + z[i])
            u[i] = x[i] * scale
            v[i] = y[i] * scale
            if (u[i] < u[left]) left = i
            if (u[i] > u[right]) right = i
        }
        // Split the chord that cuts off the most, down to about half a pixel.
        path[0] = left
        path[1] = right
        path[2] = left
        split(0, n)
        split(1, n)
        var size = 2
        while (size < LIMIT) {
            var k = 0
            for (i in 1 until size) if (error[i] > error[k]) k = i
            if (error[k] <= .00038 * distance) break
            for (i in size downTo k + 1) {
                path[i + 1] = path[i]
                peak[i] = peak[i - 1]
                error[i] = error[i - 1]
            }
            path[k + 1] = peak[k]
            split(k, n)
            split(k + 1, n)
            size++
        }
        return size
    }

    // Each shell keeps the projection so a head roll alone need not trace the shape again.
    fun copyHull(into: DoubleArray, count: Int) {
        for (i in 0 until count) {
            into[2 * i] = u[path[i]]
            into[2 * i + 1] = v[path[i]]
        }
    }

    private fun split(k: Int, n: Int) {
        val a = path[k]
        val b = path[k + 1]
        val dx = u[b] - u[a]
        val dy = v[b] - v[a]
        var best = 0.0
        for (i in 0 until n) {
            val d = dy * (u[i] - u[a]) - dx * (v[i] - v[a])
            if (d > best) {
                best = d
                peak[k] = i
            }
        }
        error[k] = best / hypot(dx, dy)
    }

    companion object {
        const val LIMIT = 20
    }
}

/** The strips of light that make a line. Each call goes into the system and costs time. */
internal interface Strips {
    fun place(i: Int, x: Double, y: Double, z: Double)

    /** Around the axis of the view by [roll], and out of its plane by [tilt], rad. */
    fun turn(i: Int, roll: Double, tilt: Double)

    fun size(i: Int, long: Double, wide: Double)

    fun show(i: Int, on: Boolean)
}

internal class EdgeStrips(private val edges: List<Entity>) : Strips {
    private val poses = edges.map { checkNotNull(it.components.get<TransformComponent>()) }

    override fun place(i: Int, x: Double, y: Double, z: Double) {
        poses[i].setPosition(Vector3(x.toFloat(), y.toFloat(), z.toFloat()))
    }

    override fun turn(i: Int, roll: Double, tilt: Double) {
        val c = cos(roll / 2)
        val s = sin(roll / 2)
        val u = cos(tilt / 2)
        val v = sin(tilt / 2)
        poses[i].setQuaternion(
            Quat((-s * v).toFloat(), (c * v).toFloat(), (s * u).toFloat(), (c * u).toFloat())
        )
    }

    override fun size(i: Int, long: Double, wide: Double) {
        poses[i].setScaleVector(Vector3(long.toFloat(), wide.toFloat(), 1f))
    }

    override fun show(i: Int, on: Boolean) {
        edges[i].enabled = on
    }
}

/**
 * The line around a station. It grows from the left of the user to both sides, and its two ends are where the
 * pictures have come to: the strip at an end gets longer, a strip does not come as a whole. A strip is
 * written only when the user could see the difference, so a better distance or a small turn of the station
 * moves the line and does not lay it again.
 */
internal class Outline(private val strips: Strips) {
    private var segments = 0
    private var shape: Shape? = null
    private var distance = .0
    private var rotation: DoubleArray? = null

    /** The corners in the order of the trace: as the user sees them, and in space. */
    private val hull = DoubleArray(2 * Silhouette.LIMIT)
    private val space = DoubleArray(3 * Silhouette.LIMIT)

    /** Edge n of the way goes from corner order[n] to the next one. It begins at from[n] and is long[n]. */
    private val order = IntArray(Silhouette.LIMIT)
    private val from = DoubleArray(Silhouette.LIMIT)
    private val long = DoubleArray(Silhouette.LIMIT)
    private var length = .0
    private var part = .0

    private class Strip {
        val ends = DoubleArray(6) { Double.NaN }
        var roll = Double.NaN
        var tilt = Double.NaN
        var long = Double.NaN
        var wide = Double.NaN
        var shown = false
    }

    /** What the system knows. Strip n lies on edge n. */
    private val written = List(COUNT) { Strip() }

    fun bottom(r: DoubleArray): Double {
        var low = .0
        for (i in 0 until segments) low = min(low, hull[2 * i] * r[1] + hull[2 * i + 1] * r[4])
        return low
    }

    /** The end of the outline to the right of the user, in the same axes as [bottom]. */
    fun side(r: DoubleArray): Double {
        var most = .0
        for (i in 0 until segments) most = min(most, hull[2 * i] * r[0] + hull[2 * i + 1] * r[3])
        return -most
    }

    /** A point on it as the user sees it, x to the right. u goes from the left over the top. */
    fun along(u: Double): DoubleArray {
        if (segments == 0) return doubleArrayOf(.0, .0)
        var d = u * length
        var n = 0
        while (n < segments && d > from[n] + long[n]) n++
        // The way begins in the middle of its first edge, and ends there.
        if (n == segments) {
            n = 0
            d -= length
        }
        val i = order[n]
        val j = order[(n + 1) % segments]
        val k = if (long[n] > 0) ((d - from[n]) / long[n]).coerceIn(.0, 1.0) else .0
        return doubleArrayOf(
            -hull[2 * i] - (hull[2 * j] - hull[2 * i]) * k,
            hull[2 * i + 1] + (hull[2 * j + 1] - hull[2 * i + 1]) * k,
        )
    }

    private fun turned(a: DoubleArray, b: DoubleArray?) =
        b == null || a.indices.any { abs(a[it] - b[it]) > .005 }

    /**
     * The way around: from the left of the user, at half of the height, over the top. A corner cannot be
     * the beginning. Which one is at the far left changes with a small turn, and the line would leap.
     */
    private fun sort() {
        // Twice the area tells the direction of the trace, seen with x to the right.
        var area = .0
        var low = Double.POSITIVE_INFINITY
        var high = Double.NEGATIVE_INFINITY
        for (i in 0 until segments) {
            val j = (i + 1) % segments
            area += hull[2 * j] * hull[2 * i + 1] - hull[2 * i] * hull[2 * j + 1]
            low = min(low, hull[2 * i + 1])
            high = max(high, hull[2 * i + 1])
        }
        val step = if (area > 0) -1 else 1
        val half = (low + high) / 2
        // It goes up on the left, and only there.
        val first =
            (0 until segments).firstOrNull {
                hull[2 * it + 1] <= half && hull[2 * (it + step).mod(segments) + 1] > half
            } ?: 0
        length = .0
        for (n in 0 until segments) {
            val i = (first + step * n).mod(segments)
            val j = (i + step).mod(segments)
            order[n] = i
            long[n] = hypot(hull[2 * i] - hull[2 * j], hull[2 * i + 1] - hull[2 * j + 1])
            if (n == 0) {
                val up = hull[2 * j + 1] - hull[2 * i + 1]
                from[0] = if (up > 0) -long[0] * (half - hull[2 * i + 1]) / up else .0
            } else from[n] = from[n - 1] + long[n - 1]
            length += long[n]
        }
    }

    /** drawn: how much of the line is there, 0 to 1. */
    fun draw(
        rim: Silhouette,
        visible: Shape?,
        face: Move,
        now: Move,
        far: Double,
        drawn: Double,
    ) {
        if (visible == null) {
            if (shape != null) for (i in 0 until COUNT) show(i, false)
            shape = null
            segments = 0
            return
        }
        // Turning the head in place does not change the outline in the station's frame.
        // A step of some millimetres changes it by less than one can see.
        val rotation = mm(face.back().r, now.r)
        val traced =
            shape !== visible || abs(distance - far) > .006 * far || turned(rotation, this.rotation)
        if (traced) {
            segments = rim.trace(visible.points, rotation, far)
            shape = visible
            distance = far
            this.rotation = rotation
            rim.copyHull(hull, segments)
            for (i in 0 until segments) {
                val p = rim.path[i]
                space[3 * i] = rim.x[p]
                space[3 * i + 1] = rim.y[p]
                space[3 * i + 2] = rim.z[p]
            }
            sort()
            for (i in segments until SPARE) show(i, false)
        }
        if (!traced && part == drawn) return
        part = drawn
        // Both ends have gone so far, and they meet on the right.
        val gone = drawn * length / 2
        val meet = length / 2
        var spare = false
        for (n in 0 until segments) {
            val a = from[n]
            val b = a + long[n]
            if (drawn >= 1) lay(n, n, a, b)
            else if (n == 0) lay(n, n, max(a, -gone), min(b, gone))
            else if (b <= meet) lay(n, n, a, min(b, gone))
            else if (a >= meet) lay(n, n, max(a, length - gone), b)
            else {
                lay(n, n, a, min(b, gone))
                lay(SPARE, n, max(a, length - gone), b)
                spare = true
            }
        }
        if (!spare) show(SPARE, false)
    }

    private fun show(i: Int, on: Boolean) {
        val s = written[i]
        if (s.shown == on) return
        s.shown = on
        strips.show(i, on)
    }

    /** A strip on edge n, from one place of the way to another one. Nothing between them: no strip. */
    private fun lay(i: Int, n: Int, begin: Double, end: Double) {
        if (end <= begin) return show(i, false)
        val s = written[i]
        val a = 3 * order[n]
        val b = 3 * order[(n + 1) % segments]
        val t = (begin - from[n]) / long[n]
        val u = (end - from[n]) / long[n]
        // About a tenth of a pixel of the headset.
        val fine = .00003 * distance
        var same = true
        for (k in 0..2) {
            val way = space[b + k] - space[a + k]
            val p = space[a + k] + way * t
            val q = space[a + k] + way * u
            if (!(abs(p - s.ends[k]) <= fine && abs(q - s.ends[k + 3]) <= fine)) same = false
            place[k] = p
            place[k + 3] = q
        }
        // A line as wide as in the design: 2.6 of its pixels.
        val wide = max(.0022, distance * .00202)
        if (!same || !(abs(wide - s.wide) <= .03 * wide)) {
            place.copyInto(s.ends)
            strips.place(i, (place[0] + place[3]) / 2, (place[1] + place[4]) / 2, (place[2] + place[5]) / 2)
            // The direction is that of the whole edge: the first bit of a strip has none of its own.
            val dx = space[b] - space[a]
            val dy = space[b + 1] - space[a + 1]
            val dz = space[b + 2] - space[a + 2]
            val span = hypot(dx, dy)
            val roll = atan2(dy, dx)
            val tilt = atan2(-dz, span)
            if (!(abs(roll - s.roll) <= .001 && abs(tilt - s.tilt) <= .001)) {
                s.roll = roll
                s.tilt = tilt
                strips.turn(i, roll, tilt)
            }
            // A little longer, so that no gap is at a corner.
            val far = hypot(span, dz) * (u - t) + wide * .65
            if (!(abs(far - s.long) <= fine && abs(wide - s.wide) <= .03 * wide)) {
                s.long = far
                s.wide = wide
                strips.size(i, far, wide)
            }
        }
        show(i, true)
    }

    private val place = DoubleArray(6)

    companion object {
        /** One more than edges: the two ends of the line can both be on the last edge. */
        const val COUNT = Silhouette.LIMIT + 1
        private const val SPARE = Silhouette.LIMIT
    }
}
