package io.github.haor.overlap

import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.add
import io.github.haor.overlap.core.mul
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.vec
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.yield

/**
 * The first light on the wall comes out of the card. Two columns fly as one entity, and the field
 * takes over where they land. So the way costs few calls into the system.
 */
internal class Flight(private val root: Entity) {
    private val parts = ArrayList<Part>(PARTS)
    private var time = .0
    /** The column in the middle of the view when the first light left the card. */
    private var middle = 0

    /** All of it is on the wall. */
    var over = false
        private set

    /** meshes: the same points, each time with more blue light around them. */
    private class Part(private val entity: Entity, private val meshes: List<MeshResource>) {
        private val pose = checkNotNull(entity.components.get<TransformComponent>())
        private val model = checkNotNull(entity.components.get<ModelComponent>())
        private var last = -1.0
        private var glow = 0

        init {
            pose.setScaleVector(Vector3.ZERO)
        }

        fun turn(to: Quat) {
            pose.setQuaternion(to)
        }

        fun fly(k: Double, at: DoubleArray) {
            if (abs(k - last) < .004) return
            last = k
            val lit = (sin(PI * k) * (meshes.size - 1)).roundToInt()
            if (lit != glow) {
                glow = lit
                model.mesh = meshes[lit]
            }
            pose.setPosition(at.v3())
            // They grow as fast as they part from each other, or each part would look like a tuft.
            pose.setScaleVector(Vector3((smooth(.0, .06, k) * (.06 + .94 * k).pow(.4)).toFloat()))
        }

        fun land() {
            if (last > 1) return
            last = 2.0
            pose.setScaleVector(Vector3.ZERO)
        }
    }

    suspend fun build(meshes: List<MeshResource>, paint: UnlitMaterial, on: () -> Boolean) {
        repeat(PARTS) {
            if (!on()) return
            val e = Entity()
            e.components.set(ModelComponent(meshes[0], paint))
            root.addChild(e)
            parts += Part(e, meshes)
            if (it % 8 == 7) yield()
        }
    }

    private fun way(i: Int, t: Double): Double {
        val begin = SPREAD * i / (PARTS - 1)
        return smooth(begin, begin + LONG, t)
    }

    /** card: where the light comes from, [wide] m of it. center: the middle of the field. */
    fun draw(card: Move, wide: Double, center: DoubleArray, yaw: Double, dt: Double, animate: Boolean) {
        if (over || parts.size < PARTS) return
        if (time == .0) {
            middle = (yaw / Field.STEP).roundToInt()
            for (i in parts.indices) parts[i].turn(turn(first(i) * Field.STEP))
        }
        time += if (animate) dt.coerceAtLeast(1e-6) else 9.0
        for (i in parts.indices) {
            val k = way(i, time)
            if (k >= 1) {
                parts[i].land()
                continue
            }
            val azimuth = first(i) * Field.STEP
            val wall = around(MIDDLE, azimuth)
            val from = sub(card.at(vec((i / (PARTS - 1.0) - .5) * wide, .0, .01)), center)
            val at = add(from, sub(wall, from), k)
            at[1] += RISE * sin(PI * k)
            parts[i].fly(k, at)
        }
        over = way(PARTS - 1, time) >= 1
    }

    /** From the left. A part holds this column and the one on its left. */
    private fun first(i: Int) = middle + PARTS - 2 * i - 2

    /** The light of this column has arrived. */
    fun landed(column: Int): Boolean {
        if (over) return true
        val i = Math.floorDiv(middle + PARTS - 1 - column, 2)
        return i in 0 until PARTS && way(i, time) >= 1
    }

    companion object {
        const val PARTS = Lights.COLUMNS / 2
        /** From the first part to the last one, and the way of each, s. */
        private const val SPREAD = .4
        private const val LONG = .62
        /** The way bends up by this, m. */
        private const val RISE = .2
        /** The middle of the part that begins straight ahead. */
        val MIDDLE = around(Field.place(Lights.ROWS / 2), Field.STEP / 2)

        private fun around(p: DoubleArray, a: Double) =
            vec(p[0] * cos(a) + p[2] * sin(a), p[1], p[2] * cos(a) - p[0] * sin(a))

        private fun turn(a: Double) = Quat(0f, sin(a / 2).toFloat(), 0f, cos(a / 2).toFloat())
    }
}
