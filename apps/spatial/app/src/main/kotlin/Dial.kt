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
import io.github.haor.overlap.core.Reach
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * A ring of ticks around the station that the user looks at. The whole ring is as long as the way
 * that the head has to go sideways. The lowest tick is where the user began, and the way behind
 * them is lit: to the left, to the right, or both. It closes when the way is long enough, so
 * nobody has to go to a certain side.
 *
 * One is the radius to the inner end of a tick, and the root has the real size. So a tick is
 * written again only when it lights up or the head passes it.
 */
internal class Dial : AutoCloseable {
    val root = Entity()
    private val pose = checkNotNull(root.components.get<TransformComponent>())
    private val resources = ArrayList<Resource>()
    private val ticks = ArrayList<Tick>(Ticks.COUNT)
    private val glows = ArrayList<Tick>(Ticks.GLOWS)
    private lateinit var dim: UnlitMaterial
    private lateinit var blue: UnlitMaterial

    /** The outer ticks of each three open out from beside the middle one. */
    private val before = Entity()
    private val after = Entity()
    private val look = Ticks()

    /** The station around which it stands. */
    private var owner: Any? = null
    private var face = Move.NONE
    /** How clear the paints are now: as they were made. */
    private var dimNow = 1.0
    private var blueNow = 1.0
    private var fan = .0

    /** How much of the line to a name may be seen now, and of the name: the ring takes their place. */
    fun lead(station: Any) = if (owner === station) look.lead else 1.0

    fun name(station: Any) = if (owner === station) look.name else 1.0

    private class Tick(entity: Entity) {
        private val pose = checkNotNull(entity.components.get<TransformComponent>())
        private var long = .0
        private var wide = .0

        init {
            pose.setScaleVector(NOTHING)
        }

        fun show(l: Double, w: Double) {
            if (w < .002) {
                if (wide == .0) return
                long = .0
                wide = .0
                pose.setScaleVector(NOTHING)
            } else if (abs(l - long) + abs(w - wide) > .004) {
                long = l
                wide = w
                pose.setScaleVector(Vector3(l.toFloat(), w.toFloat(), 1f))
            }
        }
    }

    private fun <T : Resource> T.keep() = apply {
        toGlobal()
        resources += this
    }

    private fun mesh(name: String, x: ClosedFloatingPointRange<Double>, half: Double, at: DoubleArray, turns: Boolean) =
        ArrayList<Vector3>().let { corners ->
            val order = ArrayList<Int>()
            val uv = ArrayList<Vector2>()
            for (a in at) {
                val n = corners.size
                for ((u, v) in listOf(x.start to -half, x.endInclusive to -half, x.endInclusive to half, x.start to half)) {
                    corners += Vector3((u * cos(a) - v * sin(a)).toFloat(), (u * sin(a) + v * cos(a)).toFloat(), 0f)
                    uv += Vector2(if (u == x.start) 0f else 1f, if (v < 0) 0f else 1f)
                }
                for (k in intArrayOf(0, 1, 2, 0, 2, 3)) order += n + k
                if (turns) for (k in intArrayOf(2, 1, 0, 3, 2, 0)) order += n + k
            }
            val box = BoundingBox(Vector3.ZERO, Vector3(1.5f, 1.5f, .01f))
            MeshResource.createWithMeshModel(MeshModel(corners, order, null, null, uv), box, name).keep()
        }

    private fun paint(blending: BlendingMode, texture: Bitmap? = null) =
        UnlitMaterial.create(blending).keep().apply {
            setBaseColor(Color4(1f, 1f, 1f, 1f))
            texture?.let { setBaseColorTexture(TextureResource.create(it).keep()) }
            setApplyToneMapping(false)
            setCullingMode(MaterialCullingMode.NONE)
            if (blending != BlendingMode.OPAQUE) setDepthWrite(false)
        }

    /** On the main thread, as the system wants it. */
    fun build() {
        dim = paint(BlendingMode.TRANSPARENT)
        blue = paint(BlendingMode.TRANSPARENT, halo())
        // The system draws clear things in any order. A lit tick is solid and stands in front, so
        // the blue light behind can never cover it.
        val white = paint(BlendingMode.OPAQUE)
        fun part(mesh: MeshResource, paint: UnlitMaterial, z: Float, to: Entity = root) =
            Entity().also {
                it.components.set(ModelComponent(mesh, paint))
                it.components.get<TransformComponent>()?.setPosition(Vector3(0f, 0f, z))
                to.addChild(it)
            }
        root.addChild(before)
        root.addChild(after)
        part(mesh("dial", 1.0..1 + Ticks.LONG, Ticks.WIDE / 2, DoubleArray(Ticks.COUNT) { angle((it + .5) / Ticks.COUNT) }, false), dim, .008f)
        val one = mesh("tick", .0..1.0, .5, doubleArrayOf(.0), true)
        repeat(Ticks.COUNT) {
            val three = if (it % 3 == 0) before else if (it % 3 == 1) root else after
            ticks += Tick(part(one, white, 0f, three).stand((it + .5) / Ticks.COUNT, 1.0, .0))
        }
        val soft = mesh("tick glow", -1.0..1.0, 1.0, doubleArrayOf(.0), false)
        repeat(Ticks.GLOWS) { glows += Tick(part(soft, blue, 0f).stand((it + .5) / Ticks.GLOWS, 1 + Ticks.LONG / 2, .016)) }
        pose.setScaleVector(NOTHING)
    }

    /** The front of a mark is -z, so its -x is on the right of the user. */
    private fun angle(turns: Double) = atan2(-cos(2 * PI * turns), -sin(2 * PI * turns))

    private fun Entity.stand(turns: Double, r: Double, z: Double) = apply {
        val a = angle(turns)
        components.get<TransformComponent>()?.let {
            it.setPosition(Vector3((r * cos(a)).toFloat(), (r * sin(a)).toFloat(), z.toFloat()))
            it.setQuaternion(Quat(0f, 0f, sin(a / 2).toFloat(), cos(a / 2).toFloat()))
        }
    }

    /**
     * The user shall move now. size: the radius, m. dot: how large the points of the [Ring] are that stand there
     * and become ticks, as a part of the radius, or 0.
     */
    fun aim(station: Any, at: Move, size: Double, reach: Reach?, eye: DoubleArray, t: Double, dot: Double) {
        if (owner !== station || look.rests || look.ends) {
            owner = station
            look.begin(t, size, dot)
        }
        face = at
        look.aim(size, reach, eye)
    }

    /** The way of this station is long enough: the ring closes around it. */
    fun done(station: Any, at: Move, t: Double) {
        if (owner !== station || look.rests) return
        face = at
        look.end(t)
    }

    /** Each frame, after [aim] or [done]. */
    fun draw(t: Double, dt: Double, animate: Boolean) {
        if (ticks.isEmpty()) return
        if (!look.step(t, dt, animate)) {
            if (owner != null) pose.setScaleVector(NOTHING)
            owner = null
            return
        }
        val size = look.size.toFloat()
        pose.setPosition(face.p.v3())
        pose.setQuaternion(quat(face.r))
        pose.setScaleVector(Vector3(size, size, size))
        if (abs(look.rest - dimNow) > .004) {
            dimNow = look.rest
            dim.setBaseColor(Color4(1f, 1f, 1f, dimNow.toFloat()))
        }
        if (abs(look.blue - blueNow) > .005) {
            blueNow = look.blue
            blue.setBaseColor(Color4(1f, 1f, 1f, blueNow.toFloat()))
        }
        if (look.fan != fan) {
            fan = look.fan
            before.turn(fan)
            after.turn(-fan)
        }
        for (i in ticks.indices) ticks[i].show(look.long[i], look.wide[i])
        for (i in glows.indices) glows[i].show(look.glow[i], look.glow[i])
    }

    private fun Entity.turn(turns: Double) =
        components.get<TransformComponent>()?.setQuaternion(Quat(0f, 0f, sin(-PI * turns).toFloat(), cos(-PI * turns).toFloat()))

    private fun halo(): Bitmap {
        val n = 64
        val pixels =
            IntArray(n * n) {
                val d = hypot((it % n + .5f) / n * 2 - 1, (it / n + .5f) / n * 2 - 1)
                val a = if (d >= 1) 0f else (1 - d) * (1 - d)
                Color.argb(a, .33f, .447f, 1f)
            }
        // The material multiplies with the alpha itself.
        return Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888).apply {
            isPremultiplied = false
            setPixels(pixels, 0, n, 0, 0, n, n)
        }
    }

    override fun close() {
        ticks.clear()
        glows.clear()
        resources.asReversed().forEach { releaseStageResource("dial") { it.close() } }
        resources.clear()
    }

    private companion object {
        val NOTHING = Vector3(0f, 0f, 0f)
    }
}
