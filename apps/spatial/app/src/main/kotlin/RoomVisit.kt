package io.github.haor.overlap

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive

/** What all parts of one visit to the room share: why it began, if it still goes on, and the way to the PC. */
internal class RoomVisit(
    val context: Context,
    parent: CoroutineScope,
    val reason: Visit.Reason,
    val start: VisitStart,
) {
    val scope =
        CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))

    /** The user has left with the button of a page that is complete. */
    @Volatile var finishedByUser = false

    val currentList
        get() = Link.session.guide.ifEmpty { Play.layout }

    // A late tick must not replace idle or put old places into the next world.
    inline fun <T> publishStep(world: String? = null, update: () -> T): T? =
        synchronized(outgoing) {
            scope.ensureActive()
            if (world == null || world == Hub.room && currentRoom()) update() else null
        }
}
