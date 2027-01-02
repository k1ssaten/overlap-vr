package io.github.haor.overlap

import io.github.haor.overlap.core.Aim
import io.github.haor.overlap.core.Glimpses
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.angle
import io.github.haor.overlap.core.mv
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.vec
import kotlinx.coroutines.delay

/** So long the room waits for the known place, s. */
private const val WAIT = 20.0

/**
 * The look for the known place goes on as in the window, see Answer. The room shows what it
 * sees, and closes when the place is back or when this takes too long. It opens no cameras.
 */
internal suspend fun recall(card: RoomCard, room: RoomView) {
    val world = Hub.room
    val until = bootTime() + WAIT
    val ring = Glimpses(Hub::note)
    var aim = Aim.FREE
    while (Hub.found == null) {
        if (Hub.room != world) return
        if (bootTime() > until || !Hub.remembersRoom) {
            Hub.note("the known place did not come back in the room")
            return
        }
        val frame = room.drawing
        if (frame.world != world) return
        val stage = frame.stage
        val h = room.head
        if (h != null && stage != null) {
            aim = ring.next(bootTime(), stage.back() * h, Hub.recallSight?.spotted.orEmpty())
            val checking = aim.state == Aim.State.CHECKING
            frame.picture =
                Picture(
                    h,
                    emptyList(),
                    stage = stage,
                    aim = aim.inStage(stage),
                    search = if (checking) Search.NONE else Search.LOOK,
                )
            card.say = if (checking) Say(R.string.hold) else Say.look
        }
        delay(60)
    }
    // Cold starts can finish the search before the two tracking frames agree.
    val wait = bootTime() + 5
    var announced = false
    while (
        room.drawing.stage == null && Hub.found != null && Hub.room == world && bootTime() < wait
    ) {
        card.say = Say.back(Hub.approximate)
        if (!announced) {
            announced = true
            Chime.FOUND.play()
        }
        delay(40)
    }
    Hub.note("aim accepted")
    val begun = bootTime()
    var order: List<Int>? = null
    while (Hub.found != null && Hub.room == world) {
        val t = bootTime() - begun
        if (t > Back.END) break
        val frame = room.drawing
        if (frame.world != world) return
        val bodies = Hub.knownBodies()
        val h = room.head
        val stage = frame.stage
        if (h != null && stage != null && bodies.isNotEmpty()) {
            val from = aim.at?.let(stage::at)
            val sorted =
                order?.takeIf { it.size == bodies.size }
                    ?: bodies.indices
                        .sortedBy { k ->
                            val at = stage.at(bodies[k].at.p)
                            if (from != null) norm(sub(at, from))
                            else angle(sub(at, h.p), mv(h.r, vec(.0, .0, -1.0)))
                        }
                        .also { order = it }
            val marks =
                sorted.mapIndexed { i, k ->
                    val drawn =
                        if (i == 0) smooth(.15, 1.0, t)
                        else smooth(Back.OTHER, Back.OTHER + .6, t)
                    Target(
                        stage * bodies[k].at,
                        if (drawn < 1) .5 else 1.0,
                        true,
                        bodies[k].shape,
                        null,
                        drawn,
                    )
                }
            frame.picture = Picture(h, marks, back = t, aim = Aim.accepted(marks.first().at.p))
        } else frame.picture = h?.let { Picture(it, emptyList(), back = t) }
        // The surroundings can bring it back before the user has found a station.
        if (!announced && t < if (bodies.size > 1) Back.TOLD else Back.FIRST)
            card.say = if (aim.at == null) Say.look else Say(R.string.hold)
        else {
            card.say = Say.back(Hub.approximate)
            if (!announced) {
                announced = true
                Chime.FOUND.play()
            }
        }
        delay(30)
    }
}
