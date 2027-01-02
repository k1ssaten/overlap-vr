package io.github.haor.overlap.core

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

// Vectors are arrays of 3, rotations arrays of 9 by rows, quaternions x y z w.
fun vec(x: Double, y: Double, z: Double) = doubleArrayOf(x, y, z)

fun add(a: DoubleArray, b: DoubleArray, k: Double = 1.0) = DoubleArray(a.size) { a[it] + k * b[it] }

fun sub(a: DoubleArray, b: DoubleArray) = DoubleArray(a.size) { a[it] - b[it] }

fun mul(a: DoubleArray, k: Double) = DoubleArray(a.size) { a[it] * k }

fun dot(a: DoubleArray, b: DoubleArray): Double {
    var s = 0.0
    for (i in a.indices) s += a[i] * b[i]
    return s
}

fun norm(a: DoubleArray) = sqrt(dot(a, a))

fun unit(a: DoubleArray) = mul(a, 1 / norm(a))

fun cross(a: DoubleArray, b: DoubleArray) =
    vec(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])

internal fun transpose(r: DoubleArray) =
    doubleArrayOf(r[0], r[3], r[6], r[1], r[4], r[7], r[2], r[5], r[8])

fun mm(a: DoubleArray, b: DoubleArray) =
    DoubleArray(9) {
        val i = it / 3
        val j = it % 3
        a[3 * i] * b[j] + a[3 * i + 1] * b[3 + j] + a[3 * i + 2] * b[6 + j]
    }

fun mv(a: DoubleArray, x: DoubleArray) =
    DoubleArray(3) { a[3 * it] * x[0] + a[3 * it + 1] * x[1] + a[3 * it + 2] * x[2] }

/** Transposed matrix times vector. */
fun tv(a: DoubleArray, x: DoubleArray) =
    DoubleArray(3) { a[it] * x[0] + a[3 + it] * x[1] + a[6 + it] * x[2] }

/** Rotation from a rotation vector. */
fun rot(x: Double, y: Double, z: Double): DoubleArray {
    val a2 = x * x + y * y + z * z
    val a = sqrt(a2)
    val s = if (a < 1e-6) 1 - a2 / 6 else sin(a) / a
    val c = if (a < 1e-4) .5 - a2 / 24 else (1 - cos(a)) / a2
    return doubleArrayOf(
        1 - c * (y * y + z * z),
        c * x * y - s * z,
        c * x * z + s * y,
        c * x * y + s * z,
        1 - c * (x * x + z * z),
        c * y * z - s * x,
        c * x * z - s * y,
        c * y * z + s * x,
        1 - c * (x * x + y * y),
    )
}

fun rot(v: DoubleArray, at: Int = 0) = rot(v[at], v[at + 1], v[at + 2])

fun quatMatrix(q: DoubleArray): DoubleArray {
    val n = sqrt(dot(q, q))
    val x = q[0] / n
    val y = q[1] / n
    val z = q[2] / n
    val w = q[3] / n
    return doubleArrayOf(
        1 - 2 * (y * y + z * z),
        2 * (x * y - z * w),
        2 * (x * z + y * w),
        2 * (x * y + z * w),
        1 - 2 * (x * x + z * z),
        2 * (y * z - x * w),
        2 * (x * z - y * w),
        2 * (y * z + x * w),
        1 - 2 * (x * x + y * y),
    )
}

/** Rotation vector of the turn from a to b, in the world: b * inverse(a). */
fun turnBetween(a: DoubleArray, b: DoubleArray): DoubleArray {
    var x = -b[3] * a[0] + b[0] * a[3] - b[1] * a[2] + b[2] * a[1]
    var y = -b[3] * a[1] + b[1] * a[3] - b[2] * a[0] + b[0] * a[2]
    var z = -b[3] * a[2] + b[2] * a[3] - b[0] * a[1] + b[1] * a[0]
    var w = b[3] * a[3] + b[0] * a[0] + b[1] * a[1] + b[2] * a[2]
    if (w < 0) {
        x = -x
        y = -y
        z = -z
        w = -w
    }
    val s = sqrt(x * x + y * y + z * z)
    val k = if (s < 1e-9) 2.0 else 2 * atan2(s, w) / s
    return vec(x * k, y * k, z * k)
}

/** Solves a * x = b for a symmetric positive matrix (n x n). Null when it is not one. */
fun cholesky(a: DoubleArray, n: Int): DoubleArray? {
    val l = DoubleArray(n * n)
    for (i in 0 until n) for (j in 0..i) {
        var s = a[i * n + j]
        for (k in 0 until j) s -= l[i * n + k] * l[j * n + k]
        if (i == j) {
            if (s <= 0) return null
            l[i * n + i] = sqrt(s)
        } else l[i * n + j] = s / l[j * n + j]
    }
    return l
}

fun back(l: DoubleArray, n: Int, b: DoubleArray): DoubleArray {
    val x = b.copyOf()
    for (i in 0 until n) {
        for (k in 0 until i) x[i] -= l[i * n + k] * x[k]
        x[i] /= l[i * n + i]
    }
    for (i in n - 1 downTo 0) {
        for (k in i + 1 until n) x[i] -= l[k * n + i] * x[k]
        x[i] /= l[i * n + i]
    }
    return x
}

/** Indices of the convex hull of points (x, y, x, y, ...), in order. */
fun hull(p: DoubleArray): IntArray {
    val n = p.size / 2
    val o = (0 until n).sortedWith(compareBy({ p[2 * it] }, { p[2 * it + 1] }))
    val h = IntArray(2 * n + 1)
    var k = 0
    fun side(a: Int, b: Int, c: Int) =
        (p[2 * b] - p[2 * a]) * (p[2 * c + 1] - p[2 * a + 1]) -
            (p[2 * b + 1] - p[2 * a + 1]) * (p[2 * c] - p[2 * a])
    for (i in o) {
        while (k >= 2 && side(h[k - 2], h[k - 1], i) <= 0) k--
        h[k++] = i
    }
    val low = k + 1
    for (j in n - 2 downTo 0) {
        val i = o[j]
        while (k >= low && side(h[k - 2], h[k - 1], i) <= 0) k--
        h[k++] = i
    }
    return h.copyOf(k - 1)
}

fun median(v: DoubleArray): Double {
    if (v.isEmpty()) return Double.NaN
    val s = v.sortedArray()
    val m = s.size / 2
    return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2
}

fun wrapDegrees(a: Double): Double {
    var b = a % 360
    if (b > 180) b -= 360
    if (b <= -180) b += 360
    return b
}

fun close(a: Double, b: Double, e: Double) = abs(a - b) < e
