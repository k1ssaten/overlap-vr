package io.github.haor.overlap.core

import kotlin.math.abs
import kotlin.math.ceil

/** Triangles: places (x y z ...) in metres and corner numbers. */
class Mesh(val places: FloatArray, val corners: IntArray)

/**
 * What is drawn for a station: a closed skin around its measured points, and thin bars along the
 * edges a person sees.
 */
class Body(val skin: Mesh, val bars: Mesh) {
    companion object {
        private class Face(val n: DoubleArray, val ring: IntArray)

        /**
         * Top, bottom or the sides: the two rims are where the skin changes from one to another, so
         * that a round edge gives one line.
         */
        private fun rim(n: DoubleArray) = if (n[1] > .707) 1 else if (n[1] < -.707) -1 else 0

        fun of(shape: Shape, wide: Double = .0009): Body {
            val p = thin(shape.points)
            val faces = join(p, hull3(p))
            val skin = ArrayList<Int>()
            for (f in faces) for (i in 1 until f.ring.size - 1) {
                skin += f.ring[0]
                skin += f.ring[i]
                skin += f.ring[i + 1]
            }
            // An edge belongs to two faces.
            val at = HashMap<Long, IntArray>()
            for ((k, f) in faces.withIndex()) for (i in f.ring.indices) {
                val a = f.ring[i]
                val b = f.ring[(i + 1) % f.ring.size]
                val key = minOf(a, b) * 100000L + maxOf(a, b)
                at.getOrPut(key) { intArrayOf(-1, -1) }
                    .let { if (it[0] < 0) it[0] = k else it[1] = k }
            }
            val edges =
                at.filter { (_, k) -> k[1] >= 0 && rim(faces[k[0]].n) != rim(faces[k[1]].n) }
            val near = HashMap<Int, ArrayList<Int>>()
            for (key in edges.keys) {
                val a = (key / 100000).toInt()
                val b = (key % 100000).toInt()
                near.getOrPut(a) { ArrayList() } += b
                near.getOrPut(b) { ArrayList() } += a
            }
            // Each rim as a closed line with a point every 2 mm, smoothed a little.
            val bars = ArrayList<Double>()
            val corners = ArrayList<Int>()
            val rims = ArrayList<List<DoubleArray>>()
            val left = near.keys.toHashSet()
            while (left.isNotEmpty()) {
                val ring = arrayListOf(left.first())
                left.remove(ring[0])
                while (true) {
                    val n = near[ring.last()]!!.firstOrNull { it in left } ?: break
                    ring += n
                    left.remove(n)
                }
                if (ring.size < 8) continue
                var line =
                    ring.indices.flatMap { i ->
                        val u = p[ring[i]]
                        val v = p[ring[(i + 1) % ring.size]]
                        val n = ceil(norm(sub(v, u)) / .002).toInt()
                        List(n) { add(mul(u, 1 - it / n.toDouble()), v, it / n.toDouble()) }
                    }
                repeat(3) {
                    val o = line
                    line =
                        o.indices.map { i ->
                            add(
                                mul(o[i], .5),
                                add(o[(i + 1) % o.size], o[(i + o.size - 1) % o.size]),
                                .25,
                            )
                        }
                }
                rims += line
                val c = mul(line.reduce { x, y -> add(x, y) }, 1.0 / line.size)
                for (i in line.indices) bar(
                    line[i],
                    line[(i + 1) % line.size],
                    unit(sub(line[i], c)),
                    wide,
                    bars,
                    corners,
                )
            }
            // Four upright lines at the corners, looked for in the same directions on both rims.
            if (rims.size == 2)
                for (d in
                    listOf(
                        vec(-1.0, 0.0, -.5),
                        vec(1.0, 0.0, -.5),
                        vec(-1.0, 0.0, 1.0),
                        vec(1.0, 0.0, 1.0),
                    )) bar(
                    rims[0].maxByOrNull { dot(it, d) }!!,
                    rims[1].maxByOrNull { dot(it, d) }!!,
                    unit(d),
                    wide,
                    bars,
                    corners,
                )
            return Body(
                Mesh(FloatArray(3 * p.size) { p[it / 3][it % 3].toFloat() }, skin.toIntArray()),
                Mesh(FloatArray(bars.size) { bars[it].toFloat() }, corners.toIntArray()),
            )
        }

        /** Points closer than 2.5 mm to one that is kept add nothing to the picture. */
        private fun thin(x: DoubleArray): List<DoubleArray> {
            val all = List(x.size / 3) { vec(x[3 * it], x[3 * it + 1], x[3 * it + 2]) }
            val c = mul(all.reduce { a, b -> add(a, b) }, 1.0 / all.size)
            val out = ArrayList<DoubleArray>()
            for (v in all.sortedByDescending { norm(sub(it, c)) }) if (
                out.none { norm(sub(it, v)) < .0025 }
            )
                out += v
            return out
        }

        /**
         * Convex skin, point by point: triangles that see the new point are replaced by a fan from
         * it.
         */
        private fun hull3(p: List<DoubleArray>): List<IntArray> {
            val a = p.indices.minByOrNull { p[it][0] }!!
            val b = p.indices.maxByOrNull { norm(sub(p[it], p[a])) }!!
            val u = unit(sub(p[b], p[a]))
            val c = p.indices.maxByOrNull { norm(cross(u, sub(p[it], p[a]))) }!!
            val n = unit(cross(u, sub(p[c], p[a])))
            val d = p.indices.maxByOrNull { abs(dot(n, sub(p[it], p[a]))) }!!
            val mid = mul(add(add(p[a], p[b]), add(p[c], p[d])), .25)
            fun out(t: IntArray): IntArray {
                val m = cross(sub(p[t[1]], p[t[0]]), sub(p[t[2]], p[t[0]]))
                return if (dot(m, sub(p[t[0]], mid)) < 0) intArrayOf(t[0], t[2], t[1]) else t
            }
            var tri =
                listOf(
                        intArrayOf(a, b, c),
                        intArrayOf(a, b, d),
                        intArrayOf(a, c, d),
                        intArrayOf(b, c, d),
                    )
                    .map(::out)
            for (i in p.indices) {
                if (i == a || i == b || i == c || i == d) continue
                val (seen, rest) =
                    tri.partition { t ->
                        val m = unit(cross(sub(p[t[1]], p[t[0]]), sub(p[t[2]], p[t[0]])))
                        dot(m, sub(p[i], p[t[0]])) > 1e-7
                    }
                if (seen.isEmpty()) continue
                val rim = HashSet<Long>()
                for (t in seen) for (j in 0..2) rim += t[j] * 100000L + t[(j + 1) % 3]
                val new = ArrayList<IntArray>()
                for (e in rim) {
                    val x = (e / 100000).toInt()
                    val y = (e % 100000).toInt()
                    if (y * 100000L + x !in rim) new += intArrayOf(x, y, i)
                }
                tri = rest + new
            }
            return tri
        }

        /**
         * Triangles that lie flat side by side become one face, so that no edge is drawn across it.
         */
        private fun join(p: List<DoubleArray>, tri: List<IntArray>): List<Face> =
            tri.map { t -> Face(unit(cross(sub(p[t[1]], p[t[0]]), sub(p[t[2]], p[t[0]]))), t) }

        private fun bar(
            a: DoubleArray,
            b: DoubleArray,
            up: DoubleArray,
            wide: Double,
            out: ArrayList<Double>,
            corners: ArrayList<Int>,
        ) {
            val l = unit(sub(b, a))
            val s = unit(cross(l, up))
            val n0 = out.size / 3
            val u = cross(s, l)
            val e = .4 * wide
            for ((x, k) in listOf(a to -e, b to e)) for ((i, j) in
                listOf(1 to 1, -1 to 1, -1 to -1, 1 to -1)) for (h in 0..2) out +=
                x[h] + k * l[h] + wide * (i * s[h] + j * u[h])
            for (q in 0..3) {
                val r = (q + 1) % 4
                for (c in intArrayOf(q, r, 4 + r, q, 4 + r, 4 + q)) corners += n0 + c
            }
            for (c in intArrayOf(0, 2, 1, 0, 3, 2, 4, 5, 6, 4, 6, 7)) corners += n0 + c
        }
    }
}
