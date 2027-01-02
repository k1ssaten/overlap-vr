package io.github.haor.overlap

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import com.pico.spatial.core.container.SpatialViewContent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.tracking.DataProvider
import com.pico.spatial.tracking.hmd.HMDTrackingData
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import io.github.haor.overlap.core.Gaze
import io.github.haor.overlap.core.Join
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.mv
import io.github.haor.overlap.core.quatMatrix
import io.github.haor.overlap.core.tv
import io.github.haor.overlap.core.vec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What belongs to one Stage: the drawing, and the head in the coordinates of this Stage. */
class Stand
internal constructor(
    private val visit: RoomVisit,
    private val card: RoomCard,
    private val room: RoomView,
    private val here: CoroutineScope,
    private val leave: () -> Unit,
) : AutoCloseable {
    val join = Join()
    val caption = Scene.Caption()
    private val waitUntil = bootTime() + 6
    var awaitingPose by mutableStateOf(true)
        private set

    @Volatile
    var marksReady = false
        private set

    private var scene: Scene? = null
    private var eyes: EyeReader? = null

    @Synchronized
    internal fun gaze(now: Double, inWorld: Move): Gaze? {
        if (visit.reason != Visit.Reason.MEASURE || !current() || visit.start.paused || !Hub.awake())
            return null
        val h = room.head ?: return null
        val reader = eyes ?: EyeReader(visit.context).also { eyes = it }
        val ray = reader.read(now, h) ?: return null
        val size = caption.size
        val placement = caption.placement
        val card = placement.at?.let {
            val scale = DEPTH * placement.scale / size.scale
            Gaze.Panel(inWorld * h.back() * it, size.halfWidth * scale, size.halfHeight * scale)
        }
        return Gaze(mv(inWorld.r, tv(h.r, ray)), card)
    }

    @Synchronized
    internal fun stopEyes() {
        eyes?.close()
        eyes = null
    }

    private var hmd: HMDTrackingProvider? = null
    @Volatile private var closed = false

    fun current() = !closed && visit.scope.isActive && room.stand === this

    init {
        room.enter(this)
    }

    private val listener =
        object : DataProvider.DataListener<HMDTrackingData> {
            override fun onProvideData(data: HMDTrackingData) {
                val p = data.hmdPose.position
                val q = data.hmdPose.rotation
                if (!p.isFinite() || !current()) return
                val place = vec(p.x.toDouble(), p.y.toDouble(), p.z.toDouble())
                val turn =
                    doubleArrayOf(
                        q.x.toDouble(),
                        q.y.toDouble(),
                        q.z.toDouble(),
                        q.w.toDouble(),
                    )
                if (turn.sumOf { it * it } !in .99..1.01) return
                val h = Play.head(Move(quatMatrix(turn), place))
                room.head = h
                join.add(
                    bootTime(),
                    h.p,
                    wxyz(h.r).let { doubleArrayOf(it[1], it[2], it[3], it[0]) },
                )
            }
        }

    suspend fun build(content: SpatialViewContent, text: Entity?, tags: List<Entity>) {
        val shapes = withContext(Dispatchers.IO) { Hub.kit.shapes() }
        if (!current()) return
        val recalling = visit.reason == Visit.Reason.RECALL
        val scene = Scene(shapes, caption, recalling).also { scene = it }
        val hmd = HMDTrackingProvider().also { hmd = it }
        hmd.addListener(listener)
        here.launch {
            // A headset that falls asleep now can refuse for as long as it sleeps.
            var tries = 0
            while (current() && hmd.start() != DataProvider.StartResult.SUCCESS) delay(
                if (++tries < 20) 500 else 2000
            )
        }
        here.launch(Dispatchers.Default) {
            card.guarded { room.joinRooms(join) { isActive && current() } }
        }
        here.launch {
            var previous = 0L
            var drewPicture = false
            var windowInFront = false
            var frames = 0
            var slow = 0
            var longest = 0L
            while (isActive && !closed) {
                withFrameNanos { t ->
                    if (!current()) {
                        close()
                        return@withFrameNanos
                    }
                    if (previous != 0L && t - previous > 20_000_000) slow++
                    previous = t
                    val drawStart = System.nanoTime()
                    room.lost = Hub.lost
                    val h = room.head
                    if (awaitingPose && (h != null || bootTime() >= waitUntil))
                        awaitingPose = false
                    val frame = room.drawing
                    if (visit.start.paused) {
                        scene.hide()
                        return@withFrameNanos
                    }
                    val valid = !room.lost && frame.current(Hub.room, currentRoom())
                    val shown = if (valid) frame.picture else null
                    try {
                        scene.draw(
                            shown,
                            h,
                            frame.stage.takeIf { valid },
                            t * 1e-9,
                        )
                        if (shown != null && !drewPicture) {
                            drewPicture = true
                            Hub.note(
                                "room first picture drawn pose=${h != null} marks=$marksReady"
                            )
                        }
                        if (windowInFront != Foreground.window) {
                            windowInFront = Foreground.window
                            Hub.note("room window present=$windowInFront seen=${Visit.seen}")
                        }
                    } catch (e: Exception) {
                        if (visit.reason != Visit.Reason.RECALL || e is CancellationException) throw e
                        Hub.note("fault hs.recall_draw")
                        Hub.note("recall drawing failed: $e")
                        finish()
                        return@withFrameNanos
                    }
                    longest = maxOf(longest, System.nanoTime() - drawStart)
                }
                if (++frames == 450) {
                    Log.i(TAG, "room: $slow/450 gaps >20 ms, longest draw ${longest / 1000} us")
                    frames = 0
                    slow = 0
                    longest = 0L
                }
            }
        }
        scene.build(content, text, tags)
        marksReady = current()
        if (marksReady) Hub.note("room scene built")
    }

    internal fun hide() = scene?.hide()

    fun finish() {
        if (current() && here.isActive) {
            visit.finishedByUser = card.say.let { it?.end == true || it?.enough == true }
            leave()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        stopEyes()
        releaseStageResource("pose listener") { hmd?.removeListener(listener) }
        releaseStageResource("pose provider") { hmd?.stop() }
        scene?.close()
    }
}
