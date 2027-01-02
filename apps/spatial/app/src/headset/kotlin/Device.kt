package io.github.haor.overlap

import android.content.Context
import androidx.compose.ui.Modifier
import com.pico.spatial.ui.foundation.material.backgroundMaterial
import com.pico.spatial.ui.platform.Material
import com.pico.spatial.ui.platform.MaterialHighlight
import io.github.haor.overlap.core.Cue
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Sightings

/** What differs between the headset and the emulator. */
fun newMeasure(
    context: Context,
    kit: Kit,
    brain: Brain,
    list: List<Station>?,
    sight: Sightings,
    quiet: Boolean,
    wanted: () -> Boolean,
): Measure =
    CameraMeasure(context, kit, brain, Hub.track, list, sight, quiet, wanted, Hub::camerasMayOpen)

/** Only the emulator has a user that is played. */
object Play {
    val stations = emptyList<Move>()
    val layout = emptyList<Station>()
    val view: Move? = null

    fun head(real: Move) = real

    fun follow(@Suppress("UNUSED_PARAMETER") c: Cue) = Unit
}

/** Glass of the system: what is behind it, blurred. The edge is our own, see Sheet.kt. */
internal fun Modifier.glass() = backgroundMaterial(true, Material.Thin, MaterialHighlight.Hidden)
