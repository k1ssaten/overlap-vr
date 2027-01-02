package io.github.haor.overlap

import android.animation.ValueAnimator
import android.util.Log
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import com.pico.spatial.core.container.SpatialViewContent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Shape
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.Way
import io.github.haor.overlap.core.add
import io.github.haor.overlap.core.dot
import io.github.haor.overlap.core.facing
import io.github.haor.overlap.core.mm
import io.github.haor.overlap.core.mul
import io.github.haor.overlap.core.mv
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.quatMatrix
import io.github.haor.overlap.core.rot
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.turnOf
import io.github.haor.overlap.core.tv
import io.github.haor.overlap.core.vec
import java.util.IdentityHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun quat(r: DoubleArray): Quat {
    // When looking straight ahead the mark can face the eye at exactly half a turn.
    // The skew part used by turnOf is then zero, just as for the identity.
    if (r[0] + r[4] + r[8] > -.999999)
        return wxyz(r).let {
            Quat(it[1].toFloat(), it[2].toFloat(), it[3].toFloat(), it[0].toFloat())
        }
    val i = if (r[0] > r[4] && r[0] > r[8]) 0 else if (r[4] > r[8]) 1 else 2
    val j = (i + 1) % 3
    val k = (i + 2) % 3
    val q = DoubleArray(3)
    q[i] = sqrt(1 + r[4 * i] - r[4 * j] - r[4 * k]) * .5
    q[j] = (r[3 * i + j] + r[3 * j + i]) / (4 * q[i])
    q[k] = (r[3 * i + k] + r[3 * k + i]) / (4 * q[i])
    val w = (r[3 * k + j] - r[3 * j + k]) / (4 * q[i])
    return Quat(q[0].toFloat(), q[1].toFloat(), q[2].toFloat(), w.toFloat())
}

fun DoubleArray.v3() = Vector3(this[0].toFloat(), this[1].toFloat(), this[2].toFloat())

internal fun distance2(a: DoubleArray, b: DoubleArray): Double {
    val x = a[0] - b[0]
    val y = a[1] - b[1]
    val z = a[2] - b[2]
    return x * x + y * y + z * z
}

// Each global resource needs its own release, even if the Stage has already gone away.
internal inline fun releaseStageResource(name: String, close: () -> Unit) {
    try {
        close()
    } catch (e: Exception) {
        Log.w(TAG, "Could not release $name", e)
    }
}

/** recalling: the short visit that brings the known place back. It has no names and no hands. */
class Scene(
    private val shapes: List<Shape>,
    private val caption: Caption,
    private val recalling: Boolean = false,
) : AutoCloseable {
    private val meshes = Meshes { closed }
    private val paints = ArrayList<UnlitMaterial>()
    private val all = ArrayList<Entity>()
    private val root = Entity()
    private val lights = Lights(recalling)
    private val dial = Dial()
    private val field = Field(lights)
    private val ring = Ring()
    private val lines = Lines(lights.lines, recalling)
    private val shells = ArrayList<Shell>()
    private val hands = ArrayList<Entity>()
    private lateinit var addHand: () -> Unit
    private val pretendedBodies = ArrayList<Entity>()
    private val rim = Silhouette(shapes.maxOf { it.points.size / 3 })

    private class Shell(val root: Entity, edges: List<Entity>, val lead: Entity, val tag: Entity?) {
        var at: Move? = null
        /** Where it goes: at follows this one, so that a better place does not start with a jolt. */
        var toward: Move? = null
        /** For how long its edge has been known, s. */
        var known = 0.0
        /** How much of the edge is drawn. It runs after the pictures without steps. */
        var drawn = 0.0
        val pace = LinePace()
        val outline = Outline(EdgeStrips(edges))
        var hand = Hand.RIGHT
        /** When and for which neighbours the hand was chosen. */
        var asked = .0
        var woven = -1
    }

    /** Where the number of a station stands. */
    private enum class Hand(val x: Int, val y: Int) {
        RIGHT(1, 0),
        LEFT(-1, 0),
        UNDER(0, -1),
        OVER(0, 1),
    }

    @Volatile private var closed = false
    private var ready = false
    private val visibility = IdentityHashMap<Entity, Boolean>()

    /** A write to the scene costs a call into the system: only when it changes something. */
    private fun Entity.show(value: Boolean) {
        if (visibility.put(this, value) != value) enabled = value
    }

    private var text: Entity? = null
    private var last = 0.0
    private val animate = ValueAnimator.areAnimatorsEnabled()

    private fun paint(c: Color4, blending: BlendingMode = BlendingMode.OPAQUE) =
        UnlitMaterial.create(blending)
            .apply {
                toGlobal()
                setBaseColor(c)
                setCullingMode(MaterialCullingMode.BACK)
                setApplyToneMapping(false)
            }
            .also { paints += it }

    private fun thing(name: String, vararg parts: Pair<MeshResource, UnlitMaterial>) =
        Entity().also {
            it.setName(name)
            for ((mesh, paint) in parts) it.components.set(ModelComponent(mesh, paint))
        }

    /** The scene can be closed at any moment while this goes on, see MainActivity and Visit. */
    suspend fun build(content: SpatialViewContent, say: Entity?, tags: List<Entity>) {
        if (closed) return
        val begun = System.nanoTime()
        fun put(e: Entity) =
            e.also {
                it.enabled = false
                root.addChild(it)
                all += it
            }
        fun Entity.part(name: String, mesh: MeshResource, paint: UnlitMaterial, z: Double) =
            thing(name, mesh to paint).also {
                addChild(it)
                it.place(.0, z)
            }
        content.addEntity(root)
        text =
            say?.also {
                it.enabled = false
                root.addChild(it)
            }

        // The outlines go out softly at the end of the short visit.
        val white =
            paint(WHITE, if (recalling) BlendingMode.TRANSPARENT else BlendingMode.OPAQUE).also {
                line = it
            }
        val ink = paint(Color4(.098f, .106f, .141f, 1f))
        // The system makes one mesh after the other, and the window must not stand still for that.
        root.addChild(lights.root)
        lights.build()
        if (closed) return
        val f = withContext(Dispatchers.IO) { meshes.Forms(shapes) }
        if (closed) return

        if (!recalling) {
            dial.build()
            root.addChild(dial.root)
        }
        repeat(if (recalling) Hub.layout.size.coerceIn(2, 8) else 8) { i ->
            val body = put(thing("station-$i"))
            val edges =
                List(Outline.COUNT) {
                    thing("edge-$it", f.strip to white).apply {
                        body.addChild(this)
                        enabled = false
                        // A soft light on both sides of the line.
                        part("glow", lights.edge, lights.glowPaint, .001).scale(1.0, GLOW)
                    }
                }
            val lead = thing("lead", f.strip to white).also(body::addChild)
            val tag = tags.getOrNull(i)?.also { put(it) }
            shells += Shell(body, edges, lead, tag)
        }
        addHand = {
            val hand = put(thing("hand-${hands.size}", f.border to ink))
            hand.part("ring", f.hand, white, -.001)
            hands += hand
        }
        if (!recalling) repeat(6) { addHand() }
        if (Play.stations.isNotEmpty()) {
            val black = paint(Color4(.05f, .05f, .06f, 1f))
            Play.stations.forEach { _ ->
                pretendedBodies += put(thing("pretended", f.skin!! to black))
            }
        }
        ready = true
        Hub.note("the marks are ready after %d ms".format((System.nanoTime() - begun) / 1000000))
        lights.grow()
    }

    /**
     * Everything here is in the coordinates of the Stage, in which the system tells the head pose.
     * The content of a SpatialView has an origin and a scale of its own. This puts [root] back on
     * the Stage.
     */
    private fun lay(view: Move?) {
        val content = root.getParent() ?: return
        val clock = System.nanoTime()
        // The emulator walks about in a played room: there the way changes with each frame.
        if (view == null && asked != 0L && clock - asked < 1_000_000_000) return
        asked = clock
        val p = content.convertPositionFrom(Vector3(0f, 0f, 0f), null)
        val q = content.convertRotationFrom(Quat(0f, 0f, 0f, 1f), null)
        val k = content.convertScaleFrom(Vector3(1f, 1f, 1f), null)
        val numbers = floatArrayOf(p.x, p.y, p.z, q.x, q.y, q.z, q.w, k.x, k.y, k.z)
        val stage =
            Move(
                quatMatrix(
                    doubleArrayOf(q.x.toDouble(), q.y.toDouble(), q.z.toDouble(), q.w.toDouble())
                ),
                vec(p.x.toDouble(), p.y.toDouble(), p.z.toDouble()),
            )
        val old = laid
        val scale = laidScale
        val moved =
            old == null ||
                scale == null ||
                k.x != scale.x ||
                k.y != scale.y ||
                k.z != scale.z ||
                !(norm(sub(old.p, stage.p)) <= .001) ||
                !(norm(turnOf(mm(old.back().r, stage.r))) <= .0005)
        if (moved)
            Hub.note(
                "the Stage in the marks' own coordinates: " +
                    numbers.joinToString(" ") { "%.4f".format(it) }
            )
        if (!numbers.all(Float::isFinite) || !moved && view == null) return
        val to =
            if (view == null) stage
            else Move(mm(stage.r, view.r), stage.at(mul(view.p, k.x.toDouble())))
        root.components.get<TransformComponent>()?.let {
            it.setPosition(to.p.v3())
            it.setQuaternion(quat(to.r))
            it.setScaleVector(k)
            laid = stage
            laidScale = k
        }
    }

    private var laid: Move? = null
    private var laidScale: Vector3? = null
    private var asked = 0L

    private fun Entity.place(x: Double, z: Double) {
        components.get<TransformComponent>()?.setPosition(Vector3(x.toFloat(), 0f, z.toFloat()))
    }

    private fun Entity.put(m: Move, scale: Double? = null) {
        components.get<TransformComponent>()?.let {
            it.setPosition(m.p.v3())
            it.setQuaternion(quat(m.r))
            scale?.toFloat()?.let { s -> it.setScaleVector(Vector3(s, s, s)) }
        }
    }

    private fun Entity.scale(x: Double, y: Double) =
        components.get<TransformComponent>()?.setScaleVector(Vector3(x.toFloat(), y.toFloat(), 1f))

    /** The display can stop delivering frames before the next draw. */
    internal fun hide() {
        if (closed) return
        root.show(false)
        shells.forEach { it.at = null }
    }

    /**
     * Each frame. head: where it is now; the picture is some frames old. room: from the world of
     * the head poses to the Stage, for what the emulator plays.
     */
    fun draw(picture: Picture?, head: Move?, room: Move?, seconds: Double) {
        if (closed) return
        val p =
            when {
                head == null || picture?.head === head -> picture
                picture == null -> Picture(head, emptyList())
                else -> picture.with(head)
            }
        if (last > 0) Cost.gap(((seconds - last) * 1e9).toLong())
        val dt = (seconds - last).coerceIn(.0, .1)
        last = seconds
        val view = Play.view?.back()
        lay(view)
        if (!ready && p != null) {
            // The first light can leave the card while the marks of the stations are still made.
            light(p, dt, seconds)
            say(p, dt, Level(p.head))
            root.show(true)
            return
        }
        pretendedBodies.forEachIndexed { k, e ->
            e.show(room != null)
            if (room != null) {
                val station = room * Play.stations[k]
                e.put(station)
                // The emulator's black box and outline share a parent. Both can be off by the
                // same amount, so check against the Stage independently of that parent.
                if (view != null) {
                    val d = e.convertPositionFrom(view.at(station.p).v3(), null)
                    val error = sqrt(d.x * d.x + d.y * d.y + d.z * d.z)
                    check(error < .003f) { "station $k off the Stage by $error m" }
                }
            }
        }
        if (p == null) {
            all.forEach { if (it !in pretendedBodies) it.show(false) }
            // Nobody knows yet where the head is. The words wait where most people look.
            val previous = caption.placement
            if (previous.at != null) caption.placement = previous.copy(at = null, atStation = false)
            text?.show(!Visit.windowInFront)
            text?.put(Move(Move.NONE.r, vec(.0, 1.3, -1.4)), caption.size.scale)
            root.show(true)
            return
        }
        val level = Level(p.head)
        few = Few.NONE
        light(p, dt, seconds)
        stations(p, dt, level, seconds)
        // Reuse both meshes and grow only to the largest list accepted by Replies.
        while (hands.size < (p.devices?.size ?: 0)) addHand()
        hands.forEachIndexed { k, e ->
            val at = p.devices?.getOrNull(k)
            e.show(at != null)
            at?.let { e.put(facing(it.p, p.head.p)) }
        }
        say(p, dt, level)
        few(p, dt, seconds, level)
        lines.draw(p, seconds, animate)
        dial.draw(seconds, dt, animate)
        lights.draw(p.head.p, dt, animate)
        root.show(true)
    }

    private var cardSince = Double.NaN

    private fun light(p: Picture, dt: Double, seconds: Double) {
        val card = caption.placement.at
        if (card != null && cardSince.isNaN()) cardSince = seconds
        // The window goes away while the room opens. The first light waits until the card is seen.
        val seen = card.takeIf { seconds - cardSince > OPENS }
        field.draw(p, dt, seconds, animate, seen, caption.size.halfWidth * DEPTH)
    }

    private val open = ArrayList<Target>(8)
    private val free = ArrayList<Shell>(8)
    private var shareTags = false
    private var opened: OpenName? = null
    private var usedTags = 0
    private var drawnStage: Move? = null

    private fun stations(p: Picture, dt: Double, level: Level, seconds: Double) {
        val forward = forward(p.head)
        waiting =
            if (!p.confirming) null
            else p.targets.maxBy { t -> sub(t.at.p, p.head.p).let { dot(it, forward) / norm(it) } }
        // Keep the same marks when the guide puts a different station first.
        open.clear()
        for (t in p.targets) open += t
        for (t in p.unlisted) open += t
        // Keep the fixed pool of outlines. A station behind the user must not occupy
        // the last slot when the user turns towards another one.
        if (open.size > shells.size) {
            open.sortByDescending { t ->
                sub(t.at.p, p.head.p).let { dot(it, forward) / norm(it) }
            }
            open.subList(shells.size, open.size).clear()
        }
        if (open.size > TAGS) shareTags = true
        usedTags = 0
        opened = null
        free.clear()
        // A recenter changes every existing mark immediately, before matching or interpolation.
        val change = p.changeFrom(drawnStage)
        drawnStage = p.stage
        change?.let(ring::moved)
        scatter(p)
        for (r in shells) {
            if (change != null) {
                r.at = r.at?.let { change * it }
                r.toward = r.toward?.let { change * it }
            }
            val at = r.at
            val t =
                if (at == null) null
                else
                    open
                        .minByOrNull { distance2(it.at.p, at.p) }
                        ?.takeIf { distance2(it.at.p, at.p) < .25 }
            if (t == null) free += r
            else {
                open.remove(t)
                shell(r, t, p, dt, level, seconds)
            }
        }
        for (r in free) {
            r.at = null
            r.known = .0
            r.drawn = .0
            r.pace.rest()
            val t = open.removeFirstOrNull()
            if (t == null) {
                r.root.show(false)
                if (!shareTags) r.tag?.show(false)
            } else shell(r, t, p, dt, level, seconds)
        }
        if (shareTags) for (i in usedTags until TAGS) shells[i].tag?.show(false)
        caption.open = opened
    }

    private var removing = false

    /** The user has taken a station away: its outline breaks into points, which fly back into the view. */
    private fun scatter(p: Picture) {
        val at = p.removed
        val now = at != null
        if (now == removing) return
        removing = now
        if (at == null || !animate) return
        val shell = shells.firstOrNull { r -> r.drawn > .5 && r.at?.let { distance2(it.p, at.p) < SAME } == true } ?: return
        val face = facing(checkNotNull(shell.at).p, p.head.p)
        ring.scatter(p.head.p) { u -> shell.outline.along(u).let { face.at(vec(-it[0], it[1], .0)) } }
    }

    /** What stands around a station now. One thing at a time, for the one looked at. */
    private enum class Few {
        NONE,
        /** The second network sees its edge: the ring closes around it and the line is drawn. */
        EDGE,
        /** How far the body has moved sideways. */
        DIAL,
        /** Every look is done, and the calculation is not. */
        WAIT,
    }

    private var few = Few.NONE
    private var fewBefore = Few.NONE
    private var fewSince = .0
    private var fewShell: Shell? = null
    private var fewFace = Move.NONE
    private var fewRadius = .0
    private var fewTarget: Target? = null
    /** The station that the user looks at while the calculation goes on. */
    private var waiting: Target? = null

    private fun shell(r: Shell, t: Target, p: Picture, dt: Double, level: Level, seconds: Double) {
        val shape = t.shape
        val locked = t.outlined
        val toward = p.revised(t, r.toward.takeIf { r.at != null }, r.known > .0, dt)
        r.toward = toward
        val old = r.at
        val now = if (old == null || toward === t.at) toward else old.toward(toward, soft(dt, BETTER))
        r.at = now
        r.known = if (locked) r.known + dt else .0
        val delta = sub(now.p, p.head.p)
        val far = norm(delta)
        val view = tv(p.head.r, delta)
        val inSight = far > .15 && -view[2] > .35 * far
        r.root.show(inSight)
        if (!inSight) {
            if (!shareTags) r.tag?.show(false)
            return
        }
        val face = facing(now.p, p.head.p)
        val upright = level.facing(face)
        r.root.put(face)
        // The line follows the pictures that were taken, never a clock of its own.
        val done = if (locked) outline(t, p) else .0
        r.drawn = r.pace.step(done, dt, animate)
        val drawn = r.drawn
        r.outline.draw(rim, shape.takeIf { locked }, face, now, far, drawn)
        val active = t === p.targets.firstOrNull() && t.part < 1 && p.way == Way.AHEAD
        val whole = locked && drawn >= 1
        if (active || t === waiting) {
            few =
                when {
                    t === waiting -> Few.WAIT
                    !locked -> Few.NONE
                    !whole -> Few.EDGE
                    p.lean == null -> Few.DIAL
                    else -> Few.NONE
                }
            fewShell = r
            fewTarget = t
            fewFace = Move((face * Move(upright, Move.NONE.p)).r, now.p)
            // Room for the corners of the outline, also when it is tiny or fills the view.
            val corner = hypot(r.outline.side(upright), r.outline.bottom(upright))
            fewRadius = maxOf(1.3 * corner, corner + 26 * PX * far, 64 * PX * far)
        } else if (t.part >= 1)
            dial.done(r, Move((face * Move(upright, Move.NONE.p)).r, now.p), seconds)
        // The known place comes back without names: there is nothing left to do at a station.
        val named = whole && !recalling
        val board = face * Move(upright, Move.NONE.p)
        if (named && (r.woven != lines.woven || seconds - r.asked > .2)) {
            r.hand = hand(r.hand, board)
            r.woven = lines.woven
            r.asked = seconds
        }
        tag(r, t, board, upright, far, named, p)
    }

    private var reached = emptyList<Double>()

    /**
     * When the known place comes back, a station gets its outline as soon as the light is there.
     */
    private fun outline(t: Target, p: Picture): Double {
        val i = p.targets.indexOf(t)
        if (p.back == null || i == 0) return t.outline
        if (reached.size != p.targets.size)
            reached = Lines.arrivals(p.targets.map { it.at.p }).map(Back::reached)
        return smooth(reached[i], reached[i] + .6, p.back)
    }

    /**
     * The light to the neighbours needs the place on its side. Between two lights it is under or
     * over.
     */
    private fun hand(old: Hand, face: Move): Hand {
        val ways =
            lines.neighbours(face.p).map {
                // A mark turns its front (-z) to the user, so its -x is on the right.
                val v = tv(face.r, sub(it, face.p))
                val long = max(1e-6, hypot(v[0], v[1]))
                doubleArrayOf(-v[0] / long, v[1] / long)
            }
        if (ways.size < 2) return if (ways.any { it[0] > 0 }) Hand.LEFT else Hand.RIGHT
        fun light(h: Hand) = ways.maxOf { it[0] * h.x + it[1] * h.y }
        // The card leaves room for it only under a station.
        val free = Hand.entries.filter { it != Hand.OVER || !caption.placement.above }
        val best = free.minBy(::light)
        // A small sway of the head must not move it to and fro.
        return if (old in free && light(old) < light(best) + .2) old else best
    }

    /** Its number stands beside it, at the size of the words on the card. */
    private fun tag(
        r: Shell,
        t: Target,
        face: Move,
        upright: DoubleArray,
        far: Double,
        whole: Boolean,
        p: Picture,
    ) {
        val come = p.come
        // The ring takes the place of the number, unless the user has to see how far away it is. When the
        // ring goes, the line grows out of the station and the number comes into view where it stays.
        val ringed = few == Few.DIAL && fewShell === r
        val lead = if (come) 1.0 else if (ringed) .0 else dial.lead(r)
        val clear = if (come) 1.0 else if (ringed) .0 else dial.name(r)
        val beside = whole && lead > 0
        // Panels belong to the root, so a visible station can use one from an unseen shell.
        val k =
            when {
                !shareTags -> shells.indexOf(r)
                beside && usedTags < TAGS -> usedTags++
                else -> -1
            }
        val tag = shells.getOrNull(k)?.tag
        r.lead.show(beside && tag != null)
        if (tag == null) return
        val size = caption.tagSize[k]
        tag.show(beside && size.halfWidth > 0)
        caption.clear(k, clear)
        if (!whole) return
        val number = Numbers.of(((p.stage ?: return).back() * t.at).p)
        val choice = p.removable?.takeIf { distance2((p.stage * it.place).p, t.at.p) < SAME }
        caption.tell(
            k,
            Caption.Tag(
                number,
                if (come) (far * 10).roundToInt() else null,
                t.part >= 1,
                r.hand == Hand.LEFT,
                choice,
            ),
        )
        val x = r.hand.x
        val y = r.hand.y
        val end =
            if (y == 0) r.outline.side(upright)
            else -r.outline.bottom(if (y < 0) upright else mul(upright, -1.0))
        fun beside(far: Double, aside: Double = .0) = vec(-x * far - aside, y * far, .0)
        r.lead.put(Move(upright, mv(upright, beside(end + (9 + 10 * lead) * PX * far))))
        val long = 20 * lead * PX * far
        val thin = 1.5 * PX * far
        if (y == 0) r.lead.scale(long, thin) else r.lead.scale(thin, long)
        val at =
            if (y == 0) beside(end + 35 * PX * far + size.halfWidth * far)
            // The words begin at the left end of the panel: the line meets the tick before them.
            else
                beside(
                    end + 35 * PX * far + size.halfHeight * far,
                    (size.halfWidth - 24 * PX) * far,
                )
        // The front of a panel is its other side.
        val pose = Move(mm(face.r, HALF_TURN), face.at(at))
        tag.put(pose, size.scale * far)
        if (choice != null && beside) {
            // The words are at the end of the panel that is nearer to the station.
            val half = caption.tagWide[k] * PX * far / 2
            val aside = (size.halfWidth * far - half) * if (r.hand == Hand.LEFT) 1 else -1
            opened = OpenName(choice, pose * Move(Move.NONE.r, vec(aside, .0, .0)), half, size.halfHeight * far)
        }
    }

    /** Where the card stands now, as the ring has to know it. */
    private fun card(): Wander.Card? {
        val size = caption.size
        val placement = caption.placement
        val at = placement.at ?: return null
        val scale = DEPTH * placement.scale / size.scale
        return Wander.Card(at, size.halfWidth * scale, size.halfHeight * scale)
    }

    /** The few points: the ring, those that run around an outline, on the way to a place, or beside the card. */
    private fun few(p: Picture, dt: Double, seconds: Double, level: Level) {
        val shell = fewShell
        if (few != fewBefore) {
            fewSince = seconds
            fewBefore = few
        }
        val t = seconds - fewSince
        val target = fewTarget
        val far = norm(sub(fewFace.p, p.head.p))
        val bound = shell?.takeIf { few == Few.EDGE || few == Few.DIAL }
        val aim = p.aim.takeIf { waiting == null }
        val at = aim?.at
        ring.step(
            aim,
            p.head,
            level,
            bound?.let { Ring.Lock(fewFace, fewRadius / far, it.drawn) },
            over = few == Few.DIAL,
            done = at != null && p.targets.any { it.part >= 1 && distance2(it.at.p, at) < SAME },
            field.unseen,
            card(),
            dt,
            animate,
        )
        if (few == Few.DIAL && shell != null && target != null)
            dial.aim(
                shell,
                fewFace,
                fewRadius,
                target.reach,
                p.head.p,
                seconds,
                if (ring.stands) Ring.SQUARE * PX * far / fewRadius else .0,
            )
        val card = caption.placement.at
        if (p.back != null && p.back > Back.HOME && card != null) home(card.p, p.back)
        if (ring.drawn) {
            lights.frame(ring.face)
            ring.show(p.head.p, bound?.drawn ?: .0) { i, place, px, lit -> lights.few.aim(i, place, px, lit, true) }
            for (i in Ring.COUNT until Lights.FEW) lights.few.rest(i)
            return
        }
        lights.frame(null)
        var used = 0
        fun put(place: DoubleArray, px: Double, lit: Double) = lights.few.aim(used++, place, px, lit, true)
        if (few == Few.WAIT && shell != null)
            // Two lights run around the outline while the calculation goes on.
            for (i in 0 until 2 * TRAIL) {
                val back = i / 2 / TRAIL.toDouble()
                val place = shell.outline.along((t / 2.6 + i % 2 * .5 - .16 * back).mod(1.0))
                put(fewFace.at(vec(-place[0], place[1], .0)), 4.2 * (1 - back), .9 * (1 - back))
            }
        else if (few == Few.NONE && p.back == null && !(p.joined && p.targets.count { it.known } >= 2)) {
            if (p.lean != null) walk(p, ::put)
            else if (p.way != Way.AHEAD)
                p.targets
                    .firstOrNull()
                    ?.takeIf { it.part < 1 }
                    ?.let { back(p, it.at.p, seconds, ::put) }
        }
        for (i in used until Lights.FEW) lights.few.rest(i)
    }

    private var line: UnlitMaterial? = null
    private var gone = 0

    /** In the end all light goes back into the card, and the outlines go out. */
    private fun home(card: DoubleArray, t: Double) {
        lights.lines.gather(card, smooth(Back.HOME, Back.END - .02, t))
        val step = (20 * smooth(Back.HOME, Back.END - .02, t)).roundToInt()
        if (step == gone) return
        gone = step
        val color = Color4(1f, 1f, 1f, 1 - step / 20f)
        line?.setBaseColor(color)
        lights.glowPaint.setBaseColor(color)
    }

    private val lead = Lead()

    /**
     * From the middle of the view towards a station that was seen before. At the end stands the ring of
     * points that means a station everywhere else: it tells what waits there.
     */
    private fun back(
        p: Picture,
        at: DoubleArray,
        t: Double,
        put: (DoubleArray, Double, Double) -> Unit,
    ) {
        val path = lead.path(p.head, at) ?: return
        fun place(angle: Double) = add(p.head.p, mul(path.at(angle), 1.7))
        val end = place(path.end)
        val face = facing(end, p.head.p)
        val half = .078 * (1 + .03 * sin(2.6 * t))
        for (i in 0 until RING) {
            val q = square(i / RING.toDouble(), half)
            put(face.at(vec(-q[0], q[1], .0)), 3.6, .55)
        }
        val first = Math.toRadians(6.0)
        val last = path.end - Math.toRadians(4.4)
        if (last <= first) return
        for (i in 0 until TRAIL) {
            val a = first + Math.toRadians(1.9 * i)
            if (a > last) break
            // The light runs outwards and reaches the ring.
            val wave = exp(-(((a - first) / (last - first) - t % 1.6 / 1.2) / .18).let { it * it })
            put(place(a), 1.8 + 2.4 * wave, .9 * wave)
        }
    }

    /** A step to the side: the bright point is the user, the light ends where to go. */
    private fun walk(p: Picture, put: (DoubleArray, Double, Double) -> Unit) {
        val left = p.lean?.left(p.head) ?: return
        val place = caption.placement.at ?: return
        val sign = if (left) -1.0 else 1.0
        val done = p.lean.fraction(p.head.p)
        val high =
            (if (caption.placement.above) -1 else 1) * (caption.size.halfHeight + .035) * DEPTH
        fun at(v: Double) = place.at(vec(sign * v * ROW * PX * DEPTH, high, .0))
        for (i in 0 until POINTS) {
            val v = i / (POINTS - 1.0) * 2 - 1
            val lit = v <= 2 * done - 1
            put(at(v), if (lit) 3.3 else 2.0, if (lit) .8 else .0)
        }
        put(at(2 * done - 1), 9.0, .9)
    }

    class Caption {
        @Volatile internal var placement = Placement()
        internal var size = CardSize()

        /**
         * What stands beside a station. The distance from the user is in tenths of a metre. It is
         * there only while the user shall go to another place.
         */
        data class Tag(
            val number: Int,
            val far: Int?,
            val done: Boolean,
            val left: Boolean,
            /** The user looks closely at it, and may take it away. */
            val choice: StationChoice? = null,
        )

        /** They are made with the room and wait out of view: a name must not be built while the ticks come. */
        val tags = List(TAGS) { mutableStateOf<Tag?>(Tag(it + 1, null, false, false)) }
        /** How clearly a name can be seen: it comes while the ring around its station goes. */
        internal val clears = List(TAGS) { mutableFloatStateOf(1f) }
        internal val tagSize = Array(TAGS + 4) { CardSize(.0, .0, .0) }

        internal fun tell(k: Int, tag: Tag) {
            if (k < TAGS && tags[k].value != tag) tags[k].value = tag
        }

        internal fun clear(k: Int, value: Double) {
            if (k < TAGS && clears[k].floatValue != value.toFloat()) clears[k].floatValue = value.toFloat()
        }

        /** The words turn with the station and stay at its distance, not at that of the card. */
        fun resizeTag(k: Int, width: Float, height: Float, metersPerDp: Float) {
            tagSize[k] = CardSize(width * PX / 2, height * PX / 2, PX / metersPerDp)
        }

        /** The name with its cross out, in the Stage, and whether a hand points at it. */
        @Volatile internal var open: OpenName? = null
        @Volatile internal var pointed = false
        /** How wide the words of a name are, dp. Its panel is wider. */
        internal val tagWide = FloatArray(TAGS + 4)

        @Volatile internal var kind = CardKind.FOLLOWS
        /** What the user sees now. */
        @Volatile private var picture: Picture? = null
        /** See [largeFits]. */
        internal fun fits() = picture?.let(::largeFits) != false
        internal fun sees(p: Picture) {
            picture = p
        }
        /** Only the bar is wanted from now on. */
        val folded = mutableStateOf(false)

        fun resize(width: Float, height: Float, metersPerDp: Float) {
            size = CardSize.measured(width, height, metersPerDp)
        }
    }

    private fun say(p: Picture, dt: Double, frame: Level) {
        if (Visit.windowInFront) {
            text?.show(false)
            return
        }
        caption.sees(p)
        val kind = if (p.say && text != null) caption.kind else CardKind.FOLLOWS
        val previous = caption.placement
        val next = kind.place(p, dt, frame, caption.size, previous, caption.folded.value, animate)
        if (next == null) {
            // The bar is drawn with the next picture. Until then nothing moves.
            caption.folded.value = true
            return
        }
        if (next === previous) return
        text?.show(p.say)
        text?.put(checkNotNull(next.at), next.scale)
        caption.placement = next
    }

    override fun close() {
        if (closed) return
        closed = true
        releaseStageResource("attachment") { text?.removeFromParent() }
        releaseStageResource("scene") { root.destroy(true) }
        all.clear()
        meshes.close()
        lights.close()
        dial.close()
        paints.forEach { paint -> releaseStageResource("material") { paint.close() } }
    }

    companion object {
        const val TAGS = 4
        /** Two places as near as this are the same station, m2. */
        private const val SAME = .0625
        private const val RING = 28
        private const val POINTS = 41
        private const val TRAIL = 14
        /** The system shows the Stage this long after its first frame, s. */
        private const val OPENS = .5
        /** Half of the row, in pixels of the design. */
        private const val ROW = 178
        private val WHITE = Color4(1f, 1f, 1f, 1f)
        private val HALF_TURN = rot(.0, Math.PI, .0)
        /** The light is wider than the line. */
        private const val GLOW = 8.0

        private fun forward(head: Move) = mv(head.r, vec(.0, .0, -1.0))

        /** A point on a rounded square, from the left middle over the top; u from 0 to 1. */
        private fun square(u: Double, h: Double): DoubleArray {
            val r = .36 * h
            val a = h - r
            val quarter = PI * r / 2
            var d = u * (8 * a + 4 * quarter)
            fun arc(x: Double, y: Double, from: Double) =
                vec(x + r * cos(from - d / r), y + r * sin(from - d / r), .0)
            if (d < a) return vec(-h, d, .0)
            d -= a
            if (d < quarter) return arc(-a, a, PI)
            d -= quarter
            if (d < 2 * a) return vec(-a + d, h, .0)
            d -= 2 * a
            if (d < quarter) return arc(a, a, PI / 2)
            d -= quarter
            if (d < 2 * a) return vec(h, a - d, .0)
            d -= 2 * a
            if (d < quarter) return arc(a, -a, .0)
            d -= quarter
            if (d < 2 * a) return vec(a - d, -h, .0)
            d -= 2 * a
            if (d < quarter) return arc(-a, -a, -PI / 2)
            d -= quarter
            return vec(-h, -a + d, .0)
        }
    }
}
