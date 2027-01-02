package io.github.haor.overlap

import android.graphics.Bitmap
import android.graphics.Color
import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshModel
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.Resource
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector2
import com.pico.spatial.core.math.Vector3
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.add
import io.github.haor.overlap.core.mul
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.vec
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/** One pixel of the design, seen from the eye: 22.4 of them are one degree. */
internal const val PX = 1.0 / 1286

/**
 * All points of light in the room. A point and the blue light around it are one square with one
 * picture: as two, the system would draw them in any order, and the blue could hide the white. A
 * step of the guide only gives them new places, and they fly there. So the light on the wall gathers around a station when it is found.
 */
internal class Lights(val flies: Boolean = false) : AutoCloseable {
    val root = Entity()
    /** The points that take part in rings and rows. Their places are in the Stage. */
    val few = Layer(FEW)
    /** Those between the stations, see [Lines]. */
    val lines = Layer(Lines.POINTS, Lines.LIT, off = !flies)
    /**
     * The field on the walls and the way out of it. Their places are seen from the middle of the
     * field, which follows the head, see [center]: a step of the user is one call into the system.
     */
    val field = Columns()
    val path = Layer(COLUMNS)
    /** Only the short visit to the known room has one. */
    var flight: Flight? = null
        private set

    private val around = Entity()
    private val middle = vec(.0, .0, .0)
    private val resources = ArrayList<Resource>()
    /** One point of each strength of the blue light, and the paint for all of them. */
    private lateinit var points: List<MeshResource>
    private lateinit var light: UnlitMaterial
    @Volatile private var closed = false
    /** How long the wall has been empty, s. The first search needs all points at once. */
    private var idle = -30.0
    /** The field is on the wall: its light comes and goes with each turn of the head. */
    var busy = false
    lateinit var edge: MeshResource
        private set

    lateinit var glowPaint: UnlitMaterial
        private set

    init {
        root.addChild(few.root)
        root.addChild(lines.root)
        root.addChild(around)
        around.addChild(field.root)
        around.addChild(path.root)
    }

    /**
     * What the system knows about one square. Each write to an entity is a call into the system:
     * one that has hardly changed is left alone.
     */
    private class Sprite(
        private val layer: Layer,
        private val entity: Entity,
        private val points: List<MeshResource>,
        private var glow: Int,
        on: Boolean,
    ) {
        var on = on
            private set

        private val pose = checkNotNull(entity.components.get<TransformComponent>())
        private val model = checkNotNull(entity.components.get<ModelComponent>())
        private var x = .0
        private var y = .0
        private var z = .0
        private var r = .0
        /** The way in which it looks at the eye. */
        private var u = .0
        private var v = .0
        private var w = .0

        init {
            pose.setScaleVector(NOTHING)
        }

        fun hide() {
            if (r == .0) return
            r = .0
            pose.setScaleVector(NOTHING)
        }

        /** Tells if it is off. */
        fun rest(): Boolean {
            if (!on || r > 0 || layer.switches == 0) return !on
            layer.switches--
            entity.enabled = false
            on = false
            return true
        }

        /** Tells if it is on. */
        fun wake(): Boolean {
            if (on || layer.switches == 0) return on
            layer.switches--
            entity.enabled = true
            on = true
            return true
        }

        /** Tells if the system knows it now. */
        fun show(
            px: Double,
            py: Double,
            pz: Double,
            eye: DoubleArray,
            size: Double,
            lit: Double,
        ): Boolean {
            val level = strength(lit, glow)
            if (level != glow) {
                glow = level
                model.mesh = points[level]
            }
            val far = abs(px - x) + abs(py - y) + abs(pz - z)
            val moved = r == .0 || far > .05 * size + .0002
            val grown = r == .0 || abs(size - r) >= .05 * r
            if (!moved && !grown) return true
            if (!wake()) return false
            if (moved) {
                x = px
                y = py
                z = pz
                pose.setPosition(Vector3(px.toFloat(), py.toFloat(), pz.toFloat()))
                val a = px - eye[0]
                val b = py - eye[1]
                val c = pz - eye[2]
                val k = 1 / hypot(hypot(a, b), c)
                // Nobody sees that a flat point is turned by two degrees.
                if (abs(a * k - u) + abs(b * k - v) + abs(c * k - w) > .035) {
                    u = a * k
                    v = b * k
                    w = c * k
                    pose.setQuaternion(turn(a, b, c))
                }
            }
            if (!grown) return true
            r = size
            pose.setScaleVector(Vector3(size.toFloat(), size.toFloat(), 1f))
            return true
        }

        /** The flat square faces the eye. */
        private fun turn(x: Double, y: Double, z: Double): Quat {
            val a = atan2(-x, -z) / 2
            val b = atan2(y, hypot(x, z)) / 2
            val p = cos(a)
            val q = sin(a)
            val u = cos(b)
            val v = sin(b)
            return Quat((p * v).toFloat(), (q * u).toFloat(), (-q * v).toFloat(), (p * u).toFloat())
        }
    }

    /**
     * [count] points, each on its own way. faint: the blue light that they have while they are out.
     * off: they begin switched off.
     */
    internal class Layer(
        private val count: Int,
        private val faint: Double = .0,
        private val off: Boolean = false,
    ) {
        val root = Entity()
        private val goal = DoubleArray(3 * count)
        private val place = DoubleArray(3 * count)
        private val size = DoubleArray(count)
        private val wanted = DoubleArray(count)
        private val glow = DoubleArray(count) { faint }
        private val glowing = DoubleArray(count) { faint }
        private val jump = BooleanArray(count)
        private val points = ArrayList<Sprite>(count)
        /**
         * To switch an entity on or off costs the system much more than to move it. So a point
         * that is out has no size, and only a few in each frame are switched.
         */
        var switches = 0
            internal set

        /** So many points are kept on, or switched on one by one before they are needed. */
        var ready = 0
            set(value) {
                if (value != field) calm.fill(false)
                field = value
            }

        /** These are where they shall be, seen from [seen]. Then a frame has nothing to do for them. */
        private val calm = BooleanArray(count)
        private val seen = vec(.0, .0, .0)

        /** Hundreds of entities at once would hold up the window. */
        suspend fun build(meshes: List<MeshResource>, paint: UnlitMaterial, on: () -> Boolean) {
            val glow = strength(faint, 0)
            while (points.size < count && on()) {
                repeat(min(12, count - points.size)) {
                    val e = Entity()
                    e.components.set(ModelComponent(meshes[glow], paint))
                    if (off) e.enabled = false
                    points += Sprite(this, e, meshes, glow, !off)
                    root.addChild(e)
                }
                yield()
            }
        }

        /**
         * Where point i goes. px: its radius in the picture of the design, so that it looks the
         * same from any distance. lit: how much blue light is around it, 0 to 1.
         */
        fun aim(i: Int, at: DoubleArray, px: Double, lit: Double = .0, once: Boolean = false) {
            val k = 3 * i
            if (
                calm[i] && wanted[i] == px && glow[i] == lit &&
                    goal[k] == at[0] && goal[k + 1] == at[1] && goal[k + 2] == at[2]
            )
                return
            at.copyInto(goal, k)
            wanted[i] = px
            glow[i] = lit
            if (once) jump[i] = true
            calm[i] = false
        }

        fun rest(i: Int) {
            if (wanted[i] > 0) calm[i] = false
            wanted[i] = .0
            glow[i] = faint
        }

        fun rest() = repeat(count, ::rest)

        fun draw(eye: DoubleArray, dt: Double, animate: Boolean, unused: Boolean) {
            val turned = distance2(eye, seen) >= NEAR * NEAR
            if (turned) eye.copyInto(seen)
            val quick = if (animate) soft(dt, .05) else 1.0
            switches = SWITCHES
            var woken = false
            for (i in points.indices) {
                if (calm[i] && !turned) continue
                if (size[i] == .0 && wanted[i] <= .0) {
                    if (i >= ready) calm[i] = unused && points[i].rest()
                    else {
                        if (!woken && !points[i].on) woken = points[i].wake()
                        calm[i] = points[i].on
                    }
                    continue
                }
                // Not all at the same pace: a crowd, not a plate.
                val pace = if (animate && !jump[i]) soft(dt, .1 + .05 * (i * 37 % 17) / 17) else 1.0
                if (wanted[i] > 0)
                    for (k in 3 * i..3 * i + 2) place[k] += (goal[k] - place[k]) * pace
                jump[i] = false
                size[i] +=
                    (wanted[i] - size[i]) * (if (wanted[i] > 0) min(1.0, 1.4 * pace) else quick)
                glowing[i] += (glow[i] - glowing[i]) * quick
                if (size[i] < .15) {
                    if (wanted[i] <= .0) size[i] = .0
                    points[i].hide()
                    calm[i] = false
                    continue
                }
                val x = place[3 * i]
                val y = place[3 * i + 1]
                val z = place[3 * i + 2]
                val r = size[i] * PX * hypot(hypot(x - eye[0], y - eye[1]), z - eye[2])
                calm[i] = points[i].show(x, y, z, eye, r, glowing[i]) && arrived(i)
            }
        }

        private fun arrived(i: Int): Boolean {
            if (abs(size[i] - wanted[i]) + abs(glowing[i] - glow[i]) > .02) return false
            var far = .0
            for (k in 3 * i..3 * i + 2) far += abs(goal[k] - place[k])
            return far < .0002
        }

        /** All points together shrink into this place: k from 0 to 1. It costs two calls. */
        fun gather(at: DoubleArray, k: Double) {
            val pose = checkNotNull(root.components.get<TransformComponent>())
            pose.setPosition(mul(at, k).v3())
            pose.setScaleVector(Vector3((1 - k).toFloat()))
        }

        fun clear() {
            points.clear()
        }
    }

    /**
     * The field: hundreds of points, but they breathe in columns. So a column is one entity, and
     * it takes one of a few meshes, in which its points have grown or shrunk together.
     */
    internal class Columns {
        val root = Entity()
        /** For each strength of the blue light the same column in some sizes. */
        private val meshes = ArrayList<List<MeshResource>>()
        private val columns = ArrayList<Column>()
        private val places = arrayOfNulls<Quat>(COLUMNS)

        private class Column(entity: Entity, private val meshes: List<List<MeshResource>>) {
            private val pose = checkNotNull(entity.components.get<TransformComponent>())
            private val model = checkNotNull(entity.components.get<ModelComponent>())
            /** Which mesh is seen, from 1. Nothing is seen of 0. */
            private var step = 0
            private var glow = 0
            private var mesh = meshes[0][0]

            init {
                pose.setScaleVector(NOTHING)
            }

            fun turn(to: Quat) {
                pose.setQuaternion(to)
            }

            /** size: 1 is the largest. */
            fun show(size: Double, lit: Double) {
                val level =
                    if (size * meshes[0].size < .6) glow
                    else min(strength(lit, glow), meshes.size - 1)
                val sizes = meshes[level]
                val want = size * sizes.size
                if (level == glow && abs(want - step) < .6) return
                val seen = step > 0
                glow = level
                step = want.roundToInt().coerceIn(0, sizes.size)
                if (step > 0 && sizes[step - 1] !== mesh) {
                    mesh = sizes[step - 1]
                    model.mesh = mesh
                }
                if (seen != step > 0) pose.setScaleVector(if (step == 0) NOTHING else FULL)
            }
        }

        /**
         * The columns, still without blue light. make: a mesh of the seven points, with this
         * strength of the light and this size of 1.
         */
        suspend fun build(
            make: (Int, Double) -> MeshResource,
            paint: UnlitMaterial,
            on: () -> Boolean,
        ) {
            sizes(0, STEPS, make, on)
            repeat(COLUMNS) {
                if (!on()) return
                val e = Entity()
                e.components.set(ModelComponent(meshes[0][0], paint))
                columns += Column(e, meshes)
                root.addChild(e)
                if (it % 12 == 11) yield()
            }
        }

        /** The blue light, which nobody sees before the user has looked at some of the wall. */
        suspend fun glow(make: (Int, Double) -> MeshResource, on: () -> Boolean) {
            for (level in 1 until GLOWS) if (on()) sizes(level, STEPS / 2, make, on)
        }

        private suspend fun sizes(
            level: Int,
            steps: Int,
            make: (Int, Double) -> MeshResource,
            on: () -> Boolean,
        ) {
            val new =
                withContext(Dispatchers.IO) {
                    (1..steps).mapNotNull { if (on()) make(level, it / steps.toDouble()) else null }
                }
            if (new.size == steps) meshes += new
        }

        /** The column that now stands in this direction, rad to the left. */
        fun turn(slot: Int, azimuth: Double) {
            val to = Quat(0f, sin(azimuth / 2).toFloat(), 0f, cos(azimuth / 2).toFloat())
            places[slot] = to
            columns.getOrNull(slot)?.turn(to)
        }

        fun show(slot: Int, size: Double, glow: Double) {
            columns.getOrNull(slot)?.show(size, glow)
        }

        fun clear() {
            columns.clear()
        }
    }

    private fun <T : Resource> T.keep() = apply {
        toGlobal()
        resources += this
    }

    private fun paint(picture: Bitmap) =
        UnlitMaterial.create(BlendingMode.TRANSPARENT).keep().apply {
            setBaseColor(Color4(1f, 1f, 1f, 1f))
            setBaseColorTexture(TextureResource.create(picture).keep())
            setApplyToneMapping(false)
            setCullingMode(MaterialCullingMode.NONE)
            setDepthWrite(false)
        }

    /** A square of this size around the middle, with a part of the picture on it. */
    private fun quad(half: Float, name: String, left: Float = 0f, top: Float = 0f, right: Float = 1f): MeshResource {
        val corners =
            listOf(
                Vector3(-half, -half, 0f),
                Vector3(half, -half, 0f),
                Vector3(half, half, 0f),
                Vector3(-half, half, 0f),
            )
        val bottom = 1 - top
        val uv = listOf(Vector2(left, top), Vector2(right, top), Vector2(right, bottom), Vector2(left, bottom))
        val model = MeshModel(corners, listOf(0, 1, 2, 0, 2, 3), null, null, uv)
        val box = BoundingBox(Vector3.ZERO, Vector3(half, half, .01f))
        return MeshResource.createWithMeshModel(model, box, name).keep()
    }

    /** How much of its picture a point needs. Without light around it, it is a small square. */
    private fun part(level: Int) = if (level == 0) 1.15 / AROUND else 1.0

    /**
     * Columns of the field beside each other, seen from its middle. level: the strength of the blue
     * light. size: that of the points, 1 is a column at rest. from: the point around which they
     * turn and grow.
     */
    private fun column(level: Int, size: Double, count: Int = 1, from: DoubleArray? = null): MeshResource {
        val name = "column $level $size"
        val part = part(level)
        val corners = ArrayList<Vector3>()
        val uv = ArrayList<Vector2>()
        val order = ArrayList<Int>()
        for (i in 0 until count) for (j in 0 until ROWS) {
            val at = Field.place(j, i)
            val r = Field.radius(j) * size * AROUND * part
            val flat = hypot(at[0], at[2])
            val side = vec(-at[2] / flat, .0, at[0] / flat)
            val up = mul(vec(-at[0] * at[1] / flat, flat, -at[2] * at[1] / flat), 1 / norm(at))
            val n = corners.size
            for ((x, y) in listOf(-1 to -1, 1 to -1, 1 to 1, -1 to 1)) {
                val corner = add(add(at, side, x * r), up, y * r)
                corners += (if (from == null) corner else sub(corner, from)).v3()
                uv += Vector2(((level + .5 + x * part / 2) / GLOWS).toFloat(), (.5 + y * part / 2).toFloat())
            }
            for (k in intArrayOf(0, 1, 2, 0, 2, 3)) order += n + k
        }
        val model = MeshModel(corners, order, null, null, uv)
        val far = Field.FAR.toFloat()
        val mesh = MeshResource.createWithMeshModel(model, BoundingBox(Vector3.ZERO, Vector3(far, far, far)), name)
        mesh.toGlobal()
        // The room can close while the other thread is still at work. Nobody else would close this one.
        synchronized(meshes) {
            if (closed) {
                releaseStageResource("light") { mesh.close() }
                throw CancellationException("room closed")
            }
            meshes += mesh
        }
        return mesh
    }

    private val meshes = ArrayList<MeshResource>()

    /**
     * What the marks of a station need. The field on the wall comes later, see [grow]. In the known
     * room it is the other way around: there the light on the wall is the first thing to see.
     */
    suspend fun build() {
        val (line, point) =
            withContext(Dispatchers.Default) {
                val line =
                    picture(64) { _, y, _ ->
                        val a = exp(-(abs(y) / .42f).let { it * it }) * .85f * (1 - y * y)
                        Color.argb(a.coerceIn(0f, 1f), .33f, .447f, 1f)
                    }
                val point =
                    picture(128, GLOWS) { x, y, level ->
                        val d = hypot(x, y)
                        val soft = if (d < .35f) 1 - d / .35f * .62f else .38f * (1 - (d - .35f) / .65f)
                        val blue = soft.coerceIn(0f, 1f) * level / (GLOWS - 1)
                        val white = ((1f / AROUND - d) * 64 + .5f).coerceIn(0f, 1f)
                        Color.argb(maxOf(white, blue), maxOf(white, .33f), maxOf(white, .447f), 1f)
                    }
                line to point
            }
        // The system takes these on the main thread only. The room can close at each pause.
        if (closed) return
        edge = quad(.5f, "edge glow")
        glowPaint = paint(line)
        light = paint(point)
        points =
            List(GLOWS) {
                val half = part(it).toFloat() / 2
                quad(2 * half * AROUND, "point $it", (it + .5f - half) / GLOWS, .5f - half, (it + .5f + half) / GLOWS)
            }
        if (flies) {
            // The field takes over from the flight: it has to be there first.
            field.build(::sized, light) { !closed }
            if (!closed) depart()
            // What the stations need would make the light stumble on its way, and it is needed later.
            withTimeoutOrNull(3000) { while (!closed && flight?.over != true) delay(30) }
        }
        if (!closed) few.build(points, light) { !closed }
        // It was closed while the last meshes were made.
        if (closed) forget()
    }

    private fun forget() =
        synchronized(meshes) {
            meshes.forEach { releaseStageResource("light") { it.close() } }
            meshes.clear()
        }

    /** The points on their way out of the card. */
    private suspend fun depart() {
        val meshes =
            withContext(Dispatchers.IO) { List(GLOWS) { column(it, 1.0, 2, Flight.MIDDLE) } }
        if (closed) return
        val way = Flight(around)
        way.build(meshes, light) { !closed }
        if (!closed) flight = way
    }

    private fun sized(level: Int, size: Double) = column(level, size * Field.LARGEST)

    /** The field on the wall. It lights up from one side while it is made. */
    suspend fun grow() {
        if (!closed) path.build(points, light) { !closed }
        if (!flies && !closed) field.build(::sized, light) { !closed }
        if (!closed) lines.build(points, light) { !closed }
        if (!closed) field.glow(::sized) { !closed }
        // It was closed while the last meshes were made.
        if (closed) forget()
    }

    /** Some square pictures side by side. */
    private fun picture(n: Int, count: Int = 1, color: (Float, Float, Int) -> Int): Bitmap {
        val pixels =
            IntArray(n * n * count) {
                val x = it % (n * count)
                color((x % n + .5f) / n * 2 - 1, (it / (n * count) + .5f) / n * 2 - 1, x / n)
            }
        // The material multiplies with the alpha itself. A usual bitmap has done that before, and
        // the light would be a dark ring.
        return Bitmap.createBitmap(n * count, n, Bitmap.Config.ARGB_8888).apply {
            isPremultiplied = false
            setPixels(pixels, 0, n * count, 0, 0, n * count, n)
        }
    }

    /** Puts the field around this place. */
    fun center(at: DoubleArray) {
        if (norm(sub(at, middle)) < .0003) return
        at.copyInto(middle)
        around.components.get<TransformComponent>()?.setPosition(at.v3())
    }

    private var frame: Move? = null

    /**
     * The [few] have the axes of the ring while it is there. Then a turn of the head is one call into
     * the system, and not one for each point. Null: they are in the Stage.
     */
    fun frame(to: Move?) {
        if (to == null && frame == null) return
        frame = to
        val pose = few.root.components.get<TransformComponent>() ?: return
        val m = to ?: Move.NONE
        pose.setPosition(m.p.v3())
        pose.setQuaternion(quat(m.r))
    }

    fun draw(eye: DoubleArray, dt: Double, animate: Boolean) {
        idle = if (busy) .0 else idle + dt
        few.draw(frame?.back()?.at(eye) ?: eye, dt, animate, idle > REST)
        lines.draw(eye, dt, animate, idle > REST)
        path.draw(NOWHERE, dt, animate, idle > REST)
    }

    override fun close() {
        closed = true
        resources.asReversed().forEach { releaseStageResource("light") { it.close() } }
        resources.clear()
        few.clear()
        lines.clear()
        path.clear()
        field.clear()
        forget()
    }

    companion object {
        const val FEW = 48
        const val COLUMNS = 48
        const val ROWS = 7
        /**
         * A column has this many sizes, and half as many with blue light. Each mesh takes the
         * system about as long as a frame, so more of them would hold back the first light.
         */
        private const val STEPS = 12
        private const val SWITCHES = 8
        /** The size of a point does not change visibly on this way of the head, m. */
        private const val NEAR = .01
        /** The blue light around a point has these strengths, from none to all. */
        const val GLOWS = 5
        /** It reaches this many times as far as the point. */
        private const val AROUND = 4

        /** A small change keeps the old strength, or a point would flicker between two. */
        private fun strength(lit: Double, old: Int): Int {
            val want = lit * (GLOWS - 1)
            return if (abs(want - old) < .6) old else want.roundToInt().coerceIn(0, GLOWS - 1)
        }
        private const val REST = 3.0
        private val NOTHING = Vector3(0f, 0f, 0f)
        private val FULL = Vector3(1f, 1f, 1f)
        private val NOWHERE = vec(.0, .0, .0)
    }
}
