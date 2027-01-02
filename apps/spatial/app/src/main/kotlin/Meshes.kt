package io.github.haor.overlap

import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.ecs.resource.MeshModel
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.math.Vector3
import io.github.haor.overlap.core.Body
import io.github.haor.overlap.core.Mesh
import io.github.haor.overlap.core.Shape
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlinx.coroutines.CancellationException

internal class Meshes(private val closed: () -> Boolean) : AutoCloseable {
    private val meshes = ArrayList<MeshResource>()

    private fun mesh(m: Mesh, name: String): MeshResource {
        if (closed()) throw CancellationException("room closed")
        val p =
            List(m.places.size / 3) {
                Vector3(m.places[3 * it], m.places[3 * it + 1], m.places[3 * it + 2])
            }
        val low = Vector3(p.minOf { it.x }, p.minOf { it.y }, p.minOf { it.z })
        val high = Vector3(p.maxOf { it.x }, p.maxOf { it.y }, p.maxOf { it.z })
        val box =
            BoundingBox(
                Vector3((low.x + high.x) / 2, (low.y + high.y) / 2, (low.z + high.z) / 2),
                Vector3((high.x - low.x) / 2, (high.y - low.y) / 2, (high.z - low.z) / 2 + .001f),
            )
        return MeshResource.createWithMeshModel(MeshModel(p, m.corners.toList()), box, name)
            .apply { toGlobal() }
            .also {
                // The user can leave the room while the IO thread is still making a mesh.
                synchronized(meshes) {
                    if (closed()) {
                        it.close()
                        throw CancellationException("room closed")
                    }
                    meshes += it
                }
            }
    }

    /** The flat forms that are lines. All points of light are in Lights.kt. */
    inner class Forms(shapes: List<Shape>) {
        val strip = mesh(Flat.area(listOf(-.5 to -.5, .5 to -.5, .5 to .5, -.5 to .5)), "edge")
        val hand = mesh(Flat.circle(.055).let { Flat.line(it + it[0], .004, true) }, "hand")
        val border = mesh(Flat.circle(.055).let { Flat.line(it + it[0], .008, true) }, "border")
        val skin = if (Play.stations.isEmpty()) null else mesh(Body.of(shapes[0]).skin, "pretended")
    }

    override fun close() {
        synchronized(meshes) { meshes.toList() }
            .forEach { mesh -> releaseStageResource("mesh") { mesh.close() } }
    }
}

/** Flat lines and areas in the plane z = 0, m. */
private object Flat {
    /** A line of this width along points; closed lines have the first point again at the end. */
    fun line(points: List<Pair<Double, Double>>, width: Double, closed: Boolean): Mesh {
        val places = ArrayList<Float>()
        val corners = ArrayList<Int>()
        for (i in points.indices) {
            val a = points[if (i > 0) i - 1 else if (closed) points.size - 2 else 0]
            val b = points[if (i < points.size - 1) i + 1 else if (closed) 1 else i]
            val l = hypot(b.first - a.first, b.second - a.second)
            val nx = -(b.second - a.second) / l * width / 2
            val ny = (b.first - a.first) / l * width / 2
            for (s in intArrayOf(1, -1)) places +=
                listOf(
                    (points[i].first + s * nx).toFloat(),
                    (points[i].second + s * ny).toFloat(),
                    0f,
                )
            if (i > 0) both(corners, 2 * i - 2, 2 * i - 1, 2 * i + 1, 2 * i)
        }
        return Mesh(places.toFloatArray(), corners.toIntArray())
    }

    /** Four corners, seen from both sides. */
    private fun both(out: ArrayList<Int>, a: Int, b: Int, c: Int, d: Int) {
        out += listOf(a, b, c, a, c, d, c, b, a, d, c, a)
    }

    fun area(points: List<Pair<Double, Double>>): Mesh {
        val places = ArrayList<Float>()
        places +=
            listOf(
                points.map { it.first }.average().toFloat(),
                points.map { it.second }.average().toFloat(),
                0f,
            )
        for (p in points) places += listOf(p.first.toFloat(), p.second.toFloat(), 0f)
        val corners = ArrayList<Int>()
        for (i in points.indices) {
            val a = 1 + i
            val b = 1 + (i + 1) % points.size
            corners += listOf(0, a, b, b, a, 0)
        }
        return Mesh(places.toFloatArray(), corners.toIntArray())
    }

    fun circle(r: Double, n: Int = 64) =
        List(n) { (r * cos(2 * PI * it / n)) to (r * sin(2 * PI * it / n)) }
}
