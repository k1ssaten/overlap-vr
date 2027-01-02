package io.github.haor.overlap

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.haor.overlap.core.Device
import io.github.haor.overlap.core.PCReply
import io.github.haor.overlap.core.fitsPC
import kotlin.math.min
import org.json.JSONException
import org.json.JSONObject

internal enum class Tell {
    MEASURED,
    CORRECTION,
    ROLLBACK,
}

/** Repeat a withdrawal on the next link in case the previous one broke during the send. */
internal class AnswerRevision {
    var value = 0L
        private set

    private var withdrawn = false

    fun newLink(): Boolean {
        if (!withdrawn) value = 0
        return withdrawn
    }

    fun publish(hasStations: Boolean) {
        withdrawn = !hasStations
        value++
    }
}

/** PC feedback. The same lock orders publications, replies and changes of world. */
internal class Replies(private val currentRoom: () -> Boolean) {
    var ready = false
        private set

    // The list can arrive before a map comparison ends.
    var answerDue = false
        private set

    private val answers = AnswerRevision()
    val revision
        get() = answers.value

    private var status by mutableStateOf(PCReply())

    /** The PC has confirmed the present answer, and has had no complaint since then. */
    var fits = false
        private set

    private val current
        get() = status.at(bootTime())

    val say
        get(): String {
            val word = current.word
            return if (word == "aligned" && !currentRoom()) "" else word
        }

    @Volatile
    var devices = emptyList<Device>()
        private set

    fun newLink(): Boolean {
        ready = true
        cancelAnswer()
        return answers.newLink()
    }

    fun disconnected() {
        ready = false
        clear()
    }

    fun confirms(echo: Double?) = ready && revision > 0 && echo == revision.toDouble()

    fun deferAnswer() {
        answerDue = true
    }

    private fun cancelAnswer() {
        answerDue = false
    }

    fun publish(why: Tell, hasStations: Boolean): Boolean {
        if (hasStations && !ready) {
            deferAnswer()
            return false
        }
        answerDue = false
        answers.publish(hasStations)
        if (why == Tell.CORRECTION) status = status.corrected(bootTime())
        else {
            fits = false
            unconfirm()
        }
        return ready
    }

    // Notify Compose even when nothing else has caused a read.
    fun expire() {
        status = current
    }

    fun unconfirm(next: String = "") {
        if (status.word == "aligned") status = PCReply(next)
    }

    fun recheck() {
        if (say == "aligned") unconfirm("relook")
    }

    /** The link ended or the measured places no longer apply. */
    fun clear() {
        cancelAnswer()
        fits = false
        status = PCReply()
        devices = emptyList()
    }

    /** Only the PC knows the list and the devices, and it decides if the user sees an error. */
    val readings
        get() = current.takeIf { it.word == "aligned" && currentRoom() }

    fun state(word: String, error: Double, stationError: Double?, handError: Double?) {
        fitsPC(word)?.let { fits = it }
        status = PCReply(word, error, stationError = stationError, handError = handError)
    }

    fun receiveDevices(m: JSONObject) {
        // Clock comparisons can put a fresh sample just ahead of receipt.
        val at = min(bootTime(), m.number("at"))
        val d = m.getJSONArray("d")
        if (d.length() > 64) throw JSONException("too many devices")
        val used = BooleanArray(64)
        devices =
            List(d.length()) { k ->
                val o = d.getJSONObject(k)
                val n = o.integer("n", used.indices)
                if (used[n]) throw JSONException("duplicate device")
                used[n] = true
                val time = if (o.has("at")) min(at, o.number("at")) else at
                Device(n, o.text("kind", 32), Station.pose(o), time)
            }
    }
}
