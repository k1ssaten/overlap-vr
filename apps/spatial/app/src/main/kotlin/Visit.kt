package io.github.haor.overlap

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.haor.overlap.core.RoomRequests
import io.github.haor.overlap.core.RoomRequests.Step
import io.github.haor.overlap.core.RoomRequests.Waking
import io.github.haor.overlap.core.RoomRequests.Watch
import io.github.haor.overlap.core.Sightings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** These pages, and the PC with them, ask for a new measurement: the unfinished one does not help. */
private val asksAgain =
    setOf(
        R.string.moved_text,
        R.string.remeasure_text,
        R.string.window_recall,
        R.string.window_around,
        R.string.window_recall_none,
        R.string.window_recall_seen,
    )
private val disputed = setOf(R.string.apart, R.string.imprecise)

/**
 * After a cancellation the page stays as it was, and its second button leads back to the unfinished
 * pictures. A third button, or a blue one, would hide what the page asks for.
 */
internal fun WindowPage.withResume(available: Boolean): WindowPage =
    if (available && more == WindowAction.AGAIN && title !in disputed && text !in asksAgain)
        copy(more = WindowAction.RESUME)
    else this

/** Shared by both Stages and the window if the room stays covered. */
internal class VisitStart(val action: WindowAction) {
    private var resume = action == WindowAction.RESUME

    /** Only the first capture started by the button ignores unfinished pictures. */
    val fresh
        get() = !resume

    /** A full sweep can replace the previous room before SteamVR supplies a list. */
    @Volatile var complete = false

    /** This visit has already published an answer. */
    @Volatile var answered = false

    /** No new capture until the display interruption has been classified. */
    @Volatile var paused = false

    fun take(left: Unfinished?, world: String, now: Double): Sightings? {
        val old = if (fresh) null else left?.resume(world, now)
        // Only the first camera session takes its instruction from the button.
        resume = true
        if (old == null) Numbers.clear()
        return old
    }
}

/** The system takes the window away in this time after it was told to go, s. */
private const val CLOSES = .6

/**
 * One stay in the room, from Start until the user leaves. It can go through several Stages.
 *
 * PICO OS 6.4 shows a mixed Stage and resets its immersion at the same moment, in either order. If
 * the reset comes second, the picture of the real room lies over everything that the Stage draws,
 * about every second time. Only the next Stage takes it away. So there are two equal rooms, and the
 * visit moves to the other one when the system tells that this one is covered. The guide and its
 * cameras go on meanwhile.
 *
 * All of this runs on the main thread.
 */
object Visit {
    private val scope = MainScope()
    private var model: RoomModel? = null
    private val requests = RoomRequests()
    /** The room that the user is in. */
    val door
        get() = requests.door

    private var watch: Job? = null
    private var move: Job? = null
    private var exit: Job? = null
    /** The display went off. Until the end of this nothing else moves the visit. */
    private var sleep: Job? = null
    private var movedAt = Double.NEGATIVE_INFINITY
    private var begun = 0.0

    /** Nothing covers the room. The window can go. */
    var seen by mutableStateOf(false)
        private set

    @Volatile private var seenAt = Double.POSITIVE_INFINITY

    /**
     * The window that opened the room is still in front of it. Then the room has no card yet: the
     * user would see one behind the other. A window that does not go must not take the card away.
     */
    val windowInFront
        get() = Foreground.window && bootTime() < seenAt + CLOSES

    /** The user sees a room of this visit, also one that has started but draws nothing yet. */
    val inFront
        get() = RoomDoor.started(requests.visit)

    /** Only the Stage that owns the guide can prove it is visible. */
    private val showing
        get() = RoomDoor.started(door, requests.visit)

    /** What a room is open for. */
    enum class Reason {
        /** The guide measures the stations. */
        MEASURE,
        /** The user compares the rings with the controllers. */
        CHECK,
        /** The app looks for the known place by itself. The room only shows it, see Answer. */
        RECALL,
    }

    /** The same request determines what the room and its window fallback can do. */
    var reason = Reason.MEASURE
        private set

    internal var start = VisitStart(WindowAction.START)
        private set

    internal fun ask(reason: Reason, action: WindowAction) =
        requests.ask().also {
            Hub.note(
                "visit request reason=${reason.name.lowercase()} action=${action.name.lowercase()}"
            )
            if (reason == Reason.MEASURE) {
                SurveyVisit.requested()
                Hub.note("guide requested")
            }
            this.reason = reason
            start = VisitStart(action)
            exit?.cancel()
            exit = null
        }

    fun mayHideWindow(id: String?) = Hub.inRoom && showing && requests.mayHideWindow(id, seen)

    fun arrived(id: String) = requests.arrived(id)

    fun accepts(id: String?, number: Int? = null) = requests.accepts(id, number)

    fun hold(door: Int, id: String, on: Boolean) {
        if (!requests.hold(door, id, on)) return
        if (on && reason == Reason.RECALL) {
            endRecall()
            return
        }
        if (on) seen = false
        visibility(id)
    }

    /** A timeout belongs only to the request that started the timer. */
    fun timeout(id: String?): Boolean {
        if (model != null || !accepts(id)) return false
        requests.leave(id)
        return requests.arrived(checkNotNull(id))
    }

    /** Another app can be in front while the Stage stays resumed on its own display. */
    fun away(number: Int, id: String) {
        if (accepts(id) && number == door && move == null) stopRecall()
    }

    /** The headset takes the focus from the room also when it falls asleep. */
    fun stopRecall() = if (Hub.awake()) endRecall() else displayOff()

    /**
     * Android lets only an app that the user sees open a window. Keep the Stage until wake. Measure
     * the interruption on the boot clock, even if the process slept too.
     */
    fun displayOff() {
        if (sleep?.isActive == true) return
        val id = requests.visit ?: return
        val guide = model ?: return endRecall()
        val off = darkSince
        start.paused = true
        guide.hide()
        watch?.cancel()
        if (reason == Reason.RECALL) {
            move?.cancel()
            move = null
        }
        sleep =
            scope.launch {
                while (accepts(id)) {
                    val awake = Hub.awakeFor()
                    val duration =
                        if (reason == Reason.RECALL) Double.POSITIVE_INFINITY
                        else displaySince - off
                    when (requests.waking(awake, RoomDoor.inUse(id), duration)) {
                        Waking.WAIT -> delay(300)
                        Waking.CONTINUE -> {
                            start.paused = false
                            sleep = null
                            visibility(id)
                            return@launch
                        }
                        Waking.WINDOW -> leave(id)
                        Waking.END -> leave(id, back = false)
                    }
                }
            }
    }

    /** A request can outlive the window and its composition. */
    fun endRecall() {
        if (reason != Reason.RECALL) return
        val id = requests.visit ?: return
        if (model != null) leave(id, back = false)
        else {
            timeout(id)
            RoomDoor.close(0, id)
            RoomDoor.close(1, id)
        }
    }

    fun enter(context: Context, door: Int, id: String): RoomModel? {
        if (!requests.enter(door, id)) return null
        if (reason == Reason.RECALL && !Hub.awake()) {
            endRecall()
            return null
        }
        move?.cancel()
        move = null
        seen = false
        val guide =
            model
                ?: RoomModel(context, scope, reason, start).also {
                    model = it
                    begun = bootTime()
                    seenAt = Double.POSITIVE_INFINITY
                    Hub.recallRoom = reason == Reason.RECALL
                    Foreground.inRoom = true
                    it.begin()
                }
        visibility(id)
        return guide
    }

    /** An Activity can start before or after its Stage enters, or never enter at all. */
    fun visibility(id: String) {
        if (!accepts(id) || model == null || sleep?.isActive == true) return
        watch?.cancel()
        if (!showing) seen = false
        val now = bootTime()
        val next = requests.watch(inFront, showing, move != null, seen)
        if (next == Watch.NONE) return
        if (next == Watch.AWAY && reason == Reason.RECALL && move == null) {
            watch =
                scope.launch {
                    delay(250)
                    if (accepts(id) && !inFront) stopRecall()
                }
            return
        }
        if (next == Watch.AWAY) {
            watch =
                scope.launch {
                    while (true) {
                        delay(500)
                        if (!accepts(id) || inFront) return@launch
                        if (requests.away(bootTime(), now, Hub.awakeFor())) {
                            abandon()
                            return@launch
                        }
                    }
                }
            return
        }
        watch =
            scope.launch {
                delay(if (next == Watch.STAGE) 1300 else 3000)
                // Never close the only started room to reveal one that has not started.
                if (!showing) {
                    while (!Hub.awake()) delay(300)
                    if (inFront) leave(id, inWindow = true)
                    return@launch
                }
                Hub.note(
                    "nothing covers the room, moved ${requests.moves} times in %.1f s"
                        .format(now - begun)
                )
                seen = true
                if (seenAt == Double.POSITIVE_INFINITY) seenAt = bootTime()
                RoomDoor.close(1 - door, id)
            }
    }

    /** The system changed the immersion of the Stage: now the real room covers it. */
    fun covered(door: Int, level: Int) {
        val id = requests.visit ?: return
        if (door != this.door || model == null || move != null) return
        if (reason == Reason.RECALL && start.paused) return
        if (inFront) watch?.cancel()
        seen = false
        move =
            scope.launch {
                // The knob of the headset sends many of these.
                delay(80)
                while (start.paused || !inFront || !Hub.awake()) delay(300)
                val afterPause = bootTime() - movedAt > 20
                movedAt = bootTime()
                var tries = 0
                if (requests.transfer(afterPause)) {
                    Hub.note(
                        "the system covers room $door, level $level: to the other one, ${requests.moves}"
                    )
                    // The user can have left it a moment ago.
                    if (showing) {
                        RoomDoor.close(1 - door, id)
                        withTimeoutOrNull(1000) { while (RoomDoor.at(1 - door) != null) delay(20) }
                    }
                    tries = 3
                }
                while (true) {
                    val visible = !start.paused && inFront && Hub.awake()
                    when (requests.handoff(bootTime(), visible, tries)) {
                        Step.WAIT -> delay(300)
                        Step.OPEN -> {
                            tries--
                            RoomDoor.open(door, 1 - door, id)
                            delay(3000)
                        }
                        Step.WINDOW -> break
                    }
                }
                Hub.note("fault hs.room_covered")
                Hub.note("the room stays covered: the guide goes on in the window")
                leave(id, inWindow = true)
            }
    }

    /**
     * Disposal during a handoff belongs to the old Stage. Any other was not asked for here: the
     * user has gone to another app, and our window must not come up in front of it.
     */
    fun closed(door: Int, id: String) {
        if (door == this.door && move == null) leave(id, back = false)
    }

    /** Ends a room that the user does not see any more. Start works again. */
    fun abandon() {
        val id = requests.visit ?: return
        Hub.note("the user has left room $door for another app")
        leave(id, back = false)
    }

    /**
     * Ask for the window while the room is still in front: Android lets only an app that the user
     * sees open a window. The Stage closes behind it.
     */
    fun leave(
        id: String,
        inWindow: Boolean = false,
        back: Boolean = true,
        closeStage: (suspend () -> Unit)? = null,
    ) {
        if (!accepts(id)) return
        val guide = model ?: return
        val app = guide.context
        val current = door
        Hub.note(
            "visit leave reason=${reason.name.lowercase()} userFinish=${guide.finishedByUser} fallback=$inWindow seen=$seen window=${Foreground.window}"
        )
        val other = requests.leave(id, back && inFront && (reason != Reason.RECALL || Hub.awake()))
        watch?.cancel()
        watch = null
        move?.cancel()
        move = null
        sleep?.cancel()
        sleep = null
        seen = false
        Foreground.inRoom = false
        Hub.recallRoom = false
        model = null
        guide.close()
        if (requests.returning(id))
            app.startActivity(
                Intent(app, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(MainActivity.RETURN_FROM, id)
                    // The window looks for the known place without a guide.
                    .putExtra(MainActivity.IN_WINDOW, inWindow && reason != Reason.RECALL)
            )
        // Either room can be the last Activity that may still start a window.
        RoomDoor.close(other, id)
        // The guide's job ends here, and the composition when its Stage closes.
        exit =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    if (
                        closeStage != null &&
                            withTimeoutOrNull(1000) {
                                closeStage()
                                true
                            } != true
                    )
                        Hub.note("Stage close timed out")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Hub.note("Stage close failed: $e")
                } finally {
                    RoomDoor.close(current, id)
                }
            }
    }
}
