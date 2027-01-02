package io.github.haor.overlap

import android.content.Context
import androidx.compose.ui.Modifier
import com.pico.spatial.ui.foundation.material.backgroundMaterial
import com.pico.spatial.ui.platform.Material
import io.github.haor.overlap.core.Cue
import io.github.haor.overlap.core.Live
import io.github.haor.overlap.core.Measured
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Pause
import io.github.haor.overlap.core.Progress
import io.github.haor.overlap.core.Shape
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.Spotted
import io.github.haor.overlap.core.Step
import io.github.haor.overlap.core.Way
import io.github.haor.overlap.core.add
import io.github.haor.overlap.core.inView
import io.github.haor.overlap.core.mm
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.rot
import io.github.haor.overlap.core.side
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.vec
import kotlin.concurrent.thread
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * The emulator has no cameras, no tracking library, no base stations, and nobody who walks around.
 * All that is played here, so that the guide and the link can be tried: a user looks where the
 * guide points and goes where it says.
 */
object Play {
    /** The Stage in the world of the head poses. */
    private val world = Move(rot(0.0, 2.1, 0.0), vec(1.3, -.4, .8))
    private val places =
        listOf(
            Move(rot(0.0, 3.6, 0.0), vec(-.9, 2.0, -1.9)),
            Move(rot(0.0, 2.0, 0.0), vec(1.9, 1.9, -.9)),
        )
    val stations = places.map { world * Move(mm(it.r, rot(.25, 0.0, 0.0)), it.p) }
    val layout =
        Move(rot(0.0, 1.0, 0.0), vec(.3, .1, -.4)).let { pc ->
            stations.mapIndexed { k, m -> Station("LHB-PLAY000${k + 1}", 2, pc * m) }
        }

    private var yaw = 0.0
    private var pitch = 0.0
    private var at: DoubleArray? = null
    private var last = 0.0
    private var compareAt = Double.POSITIVE_INFINITY
    @Volatile private var look: DoubleArray? = null
    @Volatile private var go: DoubleArray? = null
    @Volatile private var spin = 0.0
    /** The guide asks for a movement from side to side; aside is how far it has come, m. */
    @Volatile private var sweep = false
    private var aside = 0.0
    private var turning = 0.0
    private var nodding = 0.0

    /** What the played head sees while the real one of the emulator stands still. */
    @Volatile
    var view: Move? = null
        private set

    fun follow(c: Cue) {
        val stage = world.back()
        go = c.walk?.let { stage.at(it) }
        spin =
            if (c.step != Step.OTHER || c.way == Way.AHEAD) 0.0
            else if (c.way == Way.LEFT) .8 else -.8
        look = c.targets.firstOrNull()?.let { stage.at(it.at.p) } ?: places[0].p
        sweep =
            c.step == Step.HOLD &&
                c.targets.firstOrNull()?.let { it.outlined && it.part < 1 } == true
    }

    /** The real head comes seldom here; the played one moves at the pace of a headset. */
    @Volatile private var real: Move? = null
    @Volatile private var played: Move? = null
    val inWorld
        get() = played?.let { world * it }

    fun head(real: Move): Move {
        val first = this.real == null
        this.real = real
        if (first)
            thread(isDaemon = true, name = "player") {
                while (true) {
                    step()
                    Thread.sleep(9)
                }
            }
        return played ?: real
    }

    private fun step() {
        val real = real ?: return
        val now = bootTime()
        val dt = if (last == 0.0) 0.0 else (now - last).coerceAtMost(.1)
        // The headset compares its map some time after a gap. This world never moves.
        if (last != 0.0 && now - last > .3) compareAt = now + .7
        var map: Pause.Comparison? = null
        if (now >= compareAt) {
            compareAt = Double.POSITIVE_INFINITY
            map = Pause.Comparison(true, .0, .0)
        }
        last = now
        val p = at ?: real.p.copyOf()
        go?.let { g ->
            vec(g[0] - p[0], 0.0, g[2] - p[2]).let { d ->
                if (norm(d) > .01) for (k in 0..2) p[k] += d[k] / norm(d) * min(norm(d), .45 * dt)
            }
        }
        at = p
        val d = look?.takeIf { spin == 0.0 }?.let { sub(it, p) }
        // A head takes some time to start and to stop, or it looks like a leap of the world.
        val turn = if (d == null) spin else 3 * wrap(atan2(-d[0], -d[2]) - yaw)
        val nod = if (d == null) 0.0 else 3 * (atan2(d[1], hypot(d[0], d[2])) * .75 - pitch)
        turning += (turn.coerceIn(-.8, .8) - turning).coerceIn(-5 * dt, 5 * dt)
        nodding += (nod.coerceIn(-.5, .5) - nodding).coerceIn(-5 * dt, 5 * dt)
        yaw += turning * dt
        pitch += nodding * dt
        val goal = if (sweep) .2 * sin(2.1 * now) else 0.0
        aside += (goal - aside).coerceIn(-.3 * dt, .3 * dt)
        // Nobody stands like a rock.
        val h =
            Move(
                mm(
                    rot(0.0, yaw + .12 * sin(now * .9), 0.0),
                    rot(pitch + .05 * sin(now * 1.3), 0.0, .02 * sin(now * .7)),
                ),
                add(
                    add(p, vec(cos(yaw), 0.0, -sin(yaw)), aside),
                    vec(.04 * sin(now * .8), .01 * sin(now * 1.9), .03 * sin(now * .6)),
                ),
            )
        view = h * real.back()
        played = h
        val m = world * h
        Hub.take(HeadPose(now, m.p, wxyz(m.r), map = map))
    }

    private fun wrap(a: Double) = atan2(sin(a), cos(a))
}

fun newMeasure(
    context: Context,
    kit: Kit,
    brain: Brain,
    list: List<Station>?,
    sight: Sightings,
    quiet: Boolean,
    wanted: () -> Boolean,
): Measure = PretendMeasure(list ?: emptyList(), kit.shapes(2)[0])

/** Counts how often a station would be in the picture. */
private class PretendMeasure(private var list: List<Station>, private val shape: Shape) : Measure {
    override fun learn(list: List<Station>?) {
        this.list = list ?: emptyList()
    }

    override val problem: String? = null
    private val seen = List(Play.stations.size) { ArrayList<DoubleArray>() }
    private val last = DoubleArray(Play.stations.size)
    private var steady = 0

    override fun progress(): Progress {
        val now = bootTime()
        val pose =
            Play.inWorld ?: return Progress(Live.Phase.LOOKING, emptyList(), emptyList(), false)
        for ((k, s) in Play.stations.withIndex()) if (inView(pose, s.p) && now - last[k] > .3) {
            seen[k] += pose.p
            last[k] = now
        }
        val known = list.size == Play.stations.size && seen.all { it.size >= 5 }
        steady = if (known) steady + 1 else 0
        return Progress(
            if (known) Live.Phase.ALIGNED else Live.Phase.LOOKING,
            Play.stations.indices
                .filter { seen[it].isNotEmpty() }
                .map {
                    Spotted(
                        add(Play.stations[it].p, vec(.0, .0, .0)),
                        min(14, seen[it].size) * .5,
                        side(Play.stations[it].p, seen[it]),
                        last[it],
                        if (seen[it].size > 2) Play.stations[it] else null,
                        shape,
                    )
                },
            if (known)
                Play.stations.indices.map {
                    Measured(
                        Play.stations[it],
                        min(14, seen[it].size),
                        side(Play.stations[it].p, seen[it]),
                    )
                }
            else emptyList(),
            steady > 15,
            shape = shape,
        )
    }

    override fun report() = listOf("played")

    override fun close() = Unit
}

/**
 * The older system of the emulator puts a bright edge of about 3 pixels on top of everything. It
 * cannot be hidden here, so the edge of a sheet looks thicker than on the headset.
 */
internal fun Modifier.glass() = backgroundMaterial(true, Material.Thin)
