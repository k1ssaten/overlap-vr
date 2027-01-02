package io.github.haor.overlap

import androidx.lifecycle.Lifecycle
import com.pico.spatial.core.container.SpaceState
import com.pico.spatial.core.container.getSelfSpaceState
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.sense.world.WorldTrackingManager
import com.pico.spatial.sense.world.WorldTrackingResult
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.add
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.quatMatrix
import io.github.haor.overlap.core.sub
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Only this installation's successful creation can supply an ID. Never enumerate anchors. */
internal class AnchorSlot(val id: UUID, val inWorld: Move) {
    class Stage(val world: String, val by: Move, val at: Double)

    companion object {
        private val file
            get() = File(Hub.context.noBackupFilesDir, "anchor")

        fun holds(id: UUID) = file.length() == 36L && file.readText() == id.toString()

        private suspend fun door() =
            withContext(Dispatchers.Main) {
                if (!Visit.inFront || !Visit.seen) null
                else
                    RoomDoor.at(Visit.door)?.takeIf {
                        it.lifecycle.currentState == Lifecycle.State.RESUMED &&
                            !it.isFinishing &&
                            it.getSelfSpaceState() == SpaceState.FULL_SPACE
                    }
            }

        suspend fun replace(fit: Found, stage: () -> Stage?): AnchorSlot? {
            if (BuildConfig.FLAVOR == "emulator") return null
            val door = door() ?: return null
            if (file.exists()) {
                val key = file.readText()
                // A process death between creation and saving the UUID leaves an empty slot.
                // The outcome is unknown. Never issue a second creation in that case.
                if (key.isEmpty()) {
                    Hub.note("anchor creation interrupted")
                    return null
                }
                val id = UUID.fromString(key)
                check(key == id.toString())
                if (stage() == null || door() !== door) return null
                val removed = withTimeoutOrNull(4000) { WorldTrackingManager.removeAnchor(id) }
                if (removed !is WorldTrackingResult.Success) {
                    Hub.note("anchor removal unconfirmed")
                    return null
                }
                check(file.delete())
            }
            if (door() !== door) return null
            val before = stage() ?: return null
            val head = anchorHead(fit.room)?.p ?: return null
            // One oriented anchor gives all six degrees of freedom. Keep it within easy reach.
            val toward = fit.bodies.map { sub(it.at.p, head) }.minBy(::norm)
            val point = before.by.at(add(head, toward, minOf(1.0, 2.5 / norm(toward))))
            check(point.all { it.isFinite() })
            val target = Vector3(point[0].toFloat(), point[1].toFloat(), point[2].toFloat())
            check(file.createNewFile())
            val result =
                withTimeoutOrNull(4000) {
                    WorldTrackingManager.createAnchor(target, EulerAngles(), "Overlap")
                }
            if (result is WorldTrackingResult.Error) {
                check(file.delete())
                Hub.note("anchor creation failed code=${result.errorCode}")
                return null
            }
            val anchor = (result as? WorldTrackingResult.Success)?.data ?: return null
            val id = anchor.anchorUUID
            check(id != UUID(0, 0))
            file.writeText(id.toString())
            val after = stage() ?: return null
            if (door() !== door) return null
            val pose = anchor.transform
            val q =
                pose.quaternion.run {
                    doubleArrayOf(x.toDouble(), y.toDouble(), z.toDouble(), w.toDouble())
                }
            val p = pose.position.run { doubleArrayOf(x.toDouble(), y.toDouble(), z.toDouble()) }
            if (norm(q) !in .999..1.001 || !(norm(sub(p, point)) < .03)) return null
            val at = Move(quatMatrix(q), p)
            val first = before.by.back() * at
            val last = after.by.back() * at
            if (!(norm(sub(first.p, last.p)) < .015)) return null
            return AnchorSlot(id, last)
        }
    }
}
