package io.github.haor.overlap

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.haor.overlap.core.Gaze
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Target

/** A late guide tick can only draw in the world that supplied its positions. */
internal class RoomDrawing(val world: String) {
    @Volatile var stage: Move? = null
    @Volatile var picture: Picture? = null

    fun current(room: String, awake: Boolean) = awake && world == room
}

/** What one visit draws: the Stage, the head in it and the picture. The guide goes on while the user moves between two Stages. */
internal class RoomView {
    /** The Stage that shows the guide now. Null: there is only the window. */
    @Volatile
    var stand: RoomModel.Stand? = null
        private set

    @Volatile var head: Move? = null
    @Volatile var drawing = RoomDrawing(Hub.room)

    /** The head has no pose now. The Stage asks with each picture. */
    var lost by mutableStateOf(false)

    val focus = StationFocus()

    /** From now on nothing of the last Stage counts, also if that one is ready only later. */
    fun enter(next: RoomModel.Stand) {
        stand = next
        head = null
        drawing = RoomDrawing(Hub.room)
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
}
