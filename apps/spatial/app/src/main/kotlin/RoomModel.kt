package io.github.haor.overlap

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One visit to the room: the guide, then the check with the hands. */
class RoomModel
internal constructor(
    context: Context,
    parent: CoroutineScope,
    reason: Visit.Reason,
    start: VisitStart,
) : AutoCloseable {
    private val visit = RoomVisit(context, parent, reason, start)
    private val card = RoomCard(start)
    private val room = RoomView()
    private val result = RoomResult(visit, card, room)
    private val guide = RoomGuide(visit, card, room, result)

    internal val context
        get() = visit.context

    val say
        get() = card.say

    /** The measured part of the station that the user looks at. */
    val part
        get() = card.part

    val progress
        get() = card.progress

    val removal
        get() = card.removal

    val lost
        get() = room.lost

    internal var finishedByUser by visit::finishedByUser

    internal fun hide() = room.stand?.hide()

    fun removeStation(target: StationChoice) = room.focus.remove(target)

    fun undoRemoval(item: Removal) = guide.undoRemoval(item)

    fun keepMeasuring() = result.keepMeasuring()

    /**
     * Without the picture of the room, for a headset that does not open it. The texts are enough.
     * goOn: the visit began in a room, and what was measured there counts.
     */
    fun alone(goOn: Boolean) {
        visit.scope.launch(Dispatchers.Default) {
            card.guarded {
                var known = goOn && visit.start.answered
                while (visit.scope.isActive && !guide.over) {
                    if (!(known && result.measured()) && !guide.measure()) {
                        delay(90)
                        continue
                    }
                    known = false
                    while (visit.scope.isActive && result.measured()) {
                        result.doneText()
                        delay(200)
                    }
                }
            }
        }
    }

    /** What belongs to the next Stage. [leave] closes it. */
    fun stand(here: CoroutineScope, leave: () -> Unit) = Stand(visit, card, room, here, leave)

    /** The guide with all that it measures. It goes on while the user moves between two Stages. */
    fun begin() {
        if (visit.reason == Visit.Reason.RECALL) {
            card.say = Say.look
            visit.scope.launch(Dispatchers.Default) {
                try {
                    card.guarded { recall(card, room) }
                } finally {
                    withContext(Dispatchers.Main.immediate) {
                        if (visit.scope.isActive) {
                            val current = room.stand
                            if (current != null && current.current() && Hub.awake())
                                current.finish()
                            else Visit.stopRecall()
                        }
                    }
                }
            }
        } else visit.scope.launch(Dispatchers.Default) { card.guarded(::lead) }
    }

    private suspend fun lead() {
        if (visit.reason == Visit.Reason.CHECK) result.check()
        while (visit.scope.isActive && !guide.over) {
            if (guide.measure()) result.check() else delay(90)
        }
    }

    override fun close() {
        visit.scope.cancel()
        room.stand?.stopEyes()
        room.drawing.picture = null
        if (visit.reason == Visit.Reason.RECALL) return
        guide.leave()
    }
}
