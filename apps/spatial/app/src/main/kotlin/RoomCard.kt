package io.github.haor.overlap

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException

/** The card of the room and the points on it. The guide and the result write them, Compose shows them. */
internal class RoomCard(private val start: VisitStart) {
    /** The words without what only the end of the visit adds to them. */
    var caption by mutableStateOf<Say?>(null)
        private set

    var say: Say?
        get() =
            if (start.complete) finishedWords(caption, Hub.sweepStorage, Hub.locked) else caption
        set(value) {
            caption = value
        }

    /** The measured part of the station that the user looks at. */
    var part by mutableStateOf(0.0)

    var progress by mutableStateOf(Count(0, 0))

    var removal by mutableStateOf<Removal?>(null)

    /** A fault ends the guide. The card tells it. */
    suspend fun guarded(work: suspend () -> Unit) {
        try {
            work()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "room", e)
            Hub.note("fault hs.guide")
            Hub.note("the guide ended: $e")
            say = Say.broken
        }
    }
}
