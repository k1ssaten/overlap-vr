package io.github.haor.overlap

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.pico.spatial.ui.foundation.dsl.Stage
import com.pico.spatial.ui.foundation.dsl.launch
import com.pico.spatial.ui.platform.stub.SpatialLaunchActivity

/** Activities and Stage compositions overlap during a handoff. Only the main thread counts them. */
internal object Foreground {
    @Volatile private var count = 0
    @Volatile private var hiddenAt = Double.NEGATIVE_INFINITY

    val visible
        get() = count > 0

    // Keep a warm loader through a brief gap between the window and the Stage.
    val justHidden
        get() = bootTime() - hiddenAt < 1

    fun show() {
        count++
    }

    fun hide() {
        if (count == 1) hiddenAt = bootTime()
        count--
    }

    /** The window is on the display. While the room opens it stays in front of the room. */
    @Volatile var window = false

    // Visit keeps the guide open even between Stages.
    var inRoom by mutableStateOf(false)
}

class App : Application() {
    companion object {
        var hasRoom = true
            private set
    }

    override fun onCreate() {
        super.onCreate()
        Diagnostics.install(this, getProcessName().substringAfter(':', "main"))
        if (getProcessName() != packageName)
            return // the process that reads the head poses has no pages
        Hub.prepare(this)
        Cost.start(this)
        try {
            launch {
                Stage("room") { Room(0) }
                Stage("room2") { Room(1) }
            }
        } catch (e: Throwable) {
            hasRoom = false
            Log.w(TAG, "no Stage on this device", e)
        }
    }
}

/** A door to Full Space. What is in it is in Room.kt, and why there are two is in Visit.kt. */
abstract class RoomDoor(private val number: Int) : SpatialLaunchActivity() {
    class Arrival(val id: String)

    var arrival by mutableStateOf<Arrival?>(null)
        private set

    /** Home can take focus before onStop clears this flag. */
    @Volatile
    var started = false
        private set

    private var top = false

    private fun accept(intent: Intent): Boolean {
        val id = intent.getStringExtra(VISIT) ?: return false
        if (!Visit.accepts(id, number)) return false
        doors[number].value = this
        if (arrival?.id != id || Visit.door != number) arrival = Arrival(id)
        return true
    }

    override fun onCreate(state: Bundle?) {
        val accepted = accept(intent)
        super.onCreate(state)
        if (!accepted) finish()
    }

    override fun onNewIntent(intent: Intent) {
        // Both rooms are singleTask. A retry may reach an existing composition.
        if (accept(intent)) setIntent(intent) else if (!Visit.accepts(arrival?.id, number)) finish()
        super.onNewIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        started = true
        Foreground.show()
        if (at(number) === this) arrival?.let { Visit.visibility(it.id) }
    }

    override fun onResume() {
        super.onResume()
        val id = arrival?.id
        if (id != null && at(number) === this && Visit.accepts(id, number)) {
            Visit.hold(number, id, on = false)
            Runner.start(this)
        } else finish()
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        top = isTopResumedActivity
        if (!isTopResumedActivity && at(number) === this) arrival?.let { Visit.away(number, it.id) }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        Hub.note("the user leaves room $number")
        if (at(number) === this && !isFinishing)
            arrival?.let { Visit.hold(number, it.id, on = true) }
    }

    override fun onStop() {
        started = false
        Foreground.hide()
        super.onStop()
        if (at(number) === this) arrival?.let { Visit.visibility(it.id) }
    }

    override fun onDestroy() {
        if (at(number) === this) {
            doors[number].value = null
            if (Visit.reason == Visit.Reason.RECALL && Visit.accepts(arrival?.id) && !Visit.inFront)
                Visit.closed(number, checkNotNull(arrival).id)
        }
        super.onDestroy()
    }

    companion object {
        private const val VISIT = "visit"
        private val doors = Array(2) { mutableStateOf<RoomDoor?>(null) }
        private val kinds = arrayOf(RoomActivity::class.java, OtherRoomActivity::class.java)

        fun at(number: Int) = doors[number].value

        fun started(number: Int, id: String?) =
            id != null && at(number)?.run { started && !isFinishing && arrival?.id == id } == true

        fun started(id: String?) = started(0, id) || started(1, id)

        /** No other app is in front of it. */
        fun inUse(id: String?) = (0..1).any { started(it, id) && at(it)?.top == true }

        fun intent(context: Context, to: Int, id: String) =
            Intent(context, kinds[to]).putExtra(VISIT, id)

        /** In Full Space the system lets only the room itself open another room. */
        fun open(from: Int, to: Int, id: String) {
            val here = at(from) ?: return
            if (started(from, id) && Visit.accepts(id, to)) {
                // This handoff must not look like a user leaving the guide.
                val next = intent(here, to, id).addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION)
                here.startActivity(next)
            }
        }

        /** A Stage and the window can share a task. Only finish this Activity. */
        fun close(number: Int, id: String) {
            at(number)?.takeIf { it.arrival?.id == id }?.finish()
        }
    }
}

class RoomActivity : RoomDoor(0)

class OtherRoomActivity : RoomDoor(1)
