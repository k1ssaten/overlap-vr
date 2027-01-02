package io.github.haor.overlap.core

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sign

/** Reads outlines out of [drawn] pictures, as the precise network does with real ones. */
private val reader =
    object : Net {
        override fun run(left: FloatArray, right: FloatArray) = arrayOf(read(left), read(right))

        private fun read(x: FloatArray): FloatArray {
            // Green and blue are constant. They undo the even colours of the input.
            val far =
                FloatArray(48 * 48) { i ->
                    val at = 6 * ((2 * (i / 48) + 1) * CROP + 2 * (i % 48) + 1)
                    10 * (x[at] - x[at + 1]) / (x[at + 2] - x[at + 1])
                }
            // The distance grows by one for each camera pixel, so its slope tells the zoom.
            val slope =
                far.indices
                    .filter { it % 48 in 1..46 && it / 48 in 1..46 && abs(far[it]) < 8 }
                    .map { hypot(far[it + 1] - far[it - 1], far[it + 48] - far[it - 48]) / 4.0 }
            val zoom = 1 / median(slope.toDoubleArray())
            return FloatArray(48 * 48 * 2) {
                if (it % 2 == 0) (far[it / 2] * zoom / 4).toFloat() else -1f
            }
        }
    }

/** A picture whose red tells how far each pixel is inside the outline of a station. */
private fun drawn(rig: Rig, pose: Pose, body: Move, shape: Shape, patch: Patch): Patch {
    val at = outline(rig, rig.camera(pose, 0, null, 0, .0), 0, body.r, body.p, shape)!!.at
    val n = at.size / 2
    val u = List(n) { at[2 * it] }
    val v = List(n) { at[2 * it + 1] }
    val rgb = ByteArray(patch.w * patch.h * 3) { if (it % 3 == 1) 100 else 200.toByte() }
    for (y in 0 until patch.h) for (x in 0 until patch.w) {
        val a = patch.x + x + .5
        val b = (patch.y + y + .5) * STRETCH
        val inside =
            (0 until n).minOf { i ->
                val j = (i + 1) % n
                fun side(p: Double, q: Double) =
                    (u[j] - u[i]) * (q - v[i]) - (v[j] - v[i]) * (p - u[i])
                side(a, b) * sign(side(u.average(), v.average())) / hypot(u[j] - u[i], v[j] - v[i])
            }
        rgb[3 * (y * patch.w + x)] = (100 + 10 * inside).coerceIn(.0, 255.0).toInt().toByte()
    }
    return Patch(patch.x, patch.y, patch.w, patch.h, rgb)
}

/** With the wrong shell the bodies lean. The right one must get its chance before that refuses. */
internal fun leaningHousing() {
    // High on the wall and level, as mounts are. Only from below does a lean change the outline.
    val places =
        listOf(vec(-1.4, .9, -1.6), vec(1.7, .9, -1.4), vec(1.5, .9, 1.6), vec(-1.6, .9, 1.5))
    val rig = idealRoom(places, 0).rig
    val bodies = places.map { p -> Move(facing(p, vec(.0, p[1], .0)).r, p) }
    val layout = Layout(bodies.mapIndexed { k, b -> Listed("s$k", b.r, b.p) })
    fun box(height: Double, name: String) =
        Shape(
            name,
            listOf(-.06, .06)
                .flatMap { x -> listOf(-height, height).map { vec(x, it, -.08) + vec(x, it, .0) } }
                .reduce { a, b -> a + b },
        )
    val wrong = box(.044, "2.wrong")
    val right = box(.04, "2.right")
    val live = Live(rig, layout, listOf(wrong, right), reader)
    val place = Patch(700, 500, 224, 232, ByteArray(0))
    repeat(48) { i ->
        val k = i / 12
        val p = places[k]
        val eye = vec(.4 * (i % 12 / 11.0 - .5), .0, .0)
        val pose = Pose(.3 * i, facing(eye, p).r, eye, DoubleArray(3), DoubleArray(3))
        // The four samples of the search favour the wrong shell.
        val shell = if (i % 12 in listOf(0, 3, 7, 11)) wrong else right
        val patch = drawn(rig, pose, bodies[k], shell, place)
        val ray = sub(p, eye)
        val view = Sight(i, pose, listOf(patch, patch), .9)
        live.sight.take(listOf(Spot(.9, eye, unit(ray), norm(ray), view, emptyList())))
    }
    check(
        "the shell that stands straight replaces the leaning one",
        live.settle() &&
            live.confirmHousing() &&
            live.result!!.shape == 1 &&
            places.indices.all { norm(sub(places[it], live.place(it)!!)) < .005 },
    ) {
        live.report().joinToString()
    }
}
