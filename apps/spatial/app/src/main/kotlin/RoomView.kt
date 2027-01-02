package io.github.haor.overlap

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.haor.overlap.core.Gaze
import io.github.haor.overlap.core.Join
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.turnOf
import io.github.haor.overlap.core.vec
import kotlinx.coroutines.delay

/** A late guide tick can only draw in the world that supplied its positions. */
internal class RoomDrawing(val world: String) {
    @Volatile var stage: Move? = null
    @Volatile var picture: Picture? = null

    fun current(room: String, awake: Boolean) = awake && world == room
}

/** The drawing of the Stage that shows the visit. The coroutine of the Stage before it can still run for a moment. */
internal class Drawings(world: String) {
    @Volatile
    var current = RoomDrawing(world)
        private set

    /** Another Stage begins. */
    @Synchronized
    fun begin(world: String) {
        current = RoomDrawing(world)
    }

    /** The Stage of [old] has another world. Null: another Stage has begun, and its drawing stays. */
    @Synchronized
    fun follow(old: RoomDrawing, world: String): RoomDrawing? =
        if (current !== old) null else RoomDrawing(world).also { current = it }
}

/** What one visit draws: the Stage, the head in it and the picture. A visit can go through several Stages. */
internal class RoomView {
    /** The Stage that shows the guide now. Null: there is only the window. */
    @Volatile
    var stand: Stand? = null
        private set

    @Volatile var head: Move? = null
    private val drawings = Drawings(Hub.room)
    val drawing
        get() = drawings.current

    /** The head has no pose now. The Stage asks with each picture. */
    var lost by mutableStateOf(false)

    val focus = StationFocus()

    /** From now on nothing of the last Stage counts, also if that one is ready only later. */
    fun enter(next: Stand) {
        stand = next
        head = null
        drawings.begin(Hub.room)
    }

    /** No station. The card is all that the user sees. */
    fun empty() {
        drawing.picture = head?.let { Picture(it, emptyList()) }
    }

    /** The station that the user looks at closely. Its name tells the way back for a wrong one. */
    fun removable(
        now: Double,
        inWorld: Move,
        stage: Move,
        targets: List<Target>,
        gaze: Gaze?,
    ): StationChoice? {
        val caption = stand?.caption
        return focus.next(
            now,
            inWorld,
            targets,
            gaze,
            caption?.open?.inFrame(stage.back()),
            caption?.pointed == true,
        )
    }

    private var floorOf = ""

    /** Match the tracking world to the Stage. */
    suspend fun joinRooms(join: Join, on: () -> Boolean) {
        var next = 0.0
        var frame = drawing
        var told: Join.Result? = null
        var stood: Move? = null
        fun position() = Hub.track.at(Hub.track.last - .013)?.p
        while (true) {
            delay(30)
            if (!on()) return
            val world = Hub.room
            if (frame.world != world) {
                frame = drawings.follow(frame, world) ?: return
                join.clear()
                next = 0.0
                stood = null
            }
            val due = bootTime() > next
            if (due) {
                next = bootTime() + 2
                join.solve(Hub.track)
            }
            val now = join.held(Hub.track, bootTime()).takeIf { world == Hub.room }
            if (!on()) return
            frame.stage = now
            if (!due || now == null) continue
            position()?.let { h ->
                val height = now.at(h)[1]
                if (floorOf != world) Hub.note("the head is %.2f m above the Stage".format(height))
                floorOf = world
                Hub.stageFloor(world, h[1], height)
            }
            val h = position() ?: continue
            val step = stood?.let { sub(now.at(h), it.at(h)) }
            // The outline moves by as much. A real headset must show that this happens only when
            // the system moves the Stage.
            if (step == null || norm(step) > .005) {
                if (step != null)
                    Hub.note(
                        "the Stage moved %.0f mm, %.0f up".format(1e3 * norm(step), 1e3 * step[1])
                    )
                stood = now
            }
            val r = join.result ?: continue
            if (told.let { it == null || r.mm > 2 * it.mm + 1 || it.moved < 60 && r.moved >= 60 }) {
                told = r
                Hub.note(
                    ("join: left %.1f mm %.2f deg of %d poses, turned %.0f deg; head frame " +
                            "%.0f %.0f %.0f mm %.1f %.1f %.1f deg, delay %.0f ms, tilt %.2f deg")
                        .format(
                            r.mm,
                            r.deg,
                            r.n,
                            r.moved,
                            *Array(3) { 1e3 * r.head.p[it] },
                            *Array(3) { Math.toDegrees(turnOf(r.head.r)[it]) },
                            1e3 * r.delay,
                            Math.toDegrees(norm(vec(r.room.r[1], .0, r.room.r[7]))),
                        )
                )
            }
        }
    }
}

internal fun Target.inStage(m: Move) =
    Target(m * at, part, known, shape, reach?.inStage(m), outline)
