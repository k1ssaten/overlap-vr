package io.github.haor.overlap

import android.app.ActivityManager
import android.os.Build
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.haor.overlap.core.AskedLook
import io.github.haor.overlap.core.Cue
import io.github.haor.overlap.core.Hint
import io.github.haor.overlap.core.Progress
import io.github.haor.overlap.core.Step
import io.github.haor.overlap.Foreground.visible
import io.github.haor.overlap.Hub.host
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/** The question for the user if a PC may connect. The PC shows the same code. */
class Ask(val code: String) {
    private val answered = CountDownLatch(1)
    private var yes = false

    fun answer(v: Boolean) {
        yes = v
        answered.countDown()
    }

    /** null: no answer in time. */
    fun wait(ms: Long): Boolean? = if (answered.await(ms, TimeUnit.MILLISECONDS)) yes else null
}

private class Note(val t: Double, val text: String)

/** Lines for the log of the PC. The newest wait here while no PC is connected. */
private val notes = ArrayDeque<Note>()

/** One line for the log of the PC, without serial numbers and names. */
fun Hub.note(text: String) {
    Log.i(TAG, text)
    Diagnostics.note(text)
    synchronized(notes) {
        notes += Note(bootTime(), text)
        if (notes.size > 40) notes.removeFirst()
    }
}

private fun sendNotes() {
    val list = synchronized(notes) { notes.toList().also { notes.clear() } }
    for (n in list) {
        val age = bootTime() - n.t
        val text = if (age > 2) "%.0f s ago: ".format(age) + n.text else n.text
        host.send(JSONObject().put("t", "n").put("text", text.take(400)))
    }
}

/** What this app is, and how its last processes ended. */
internal fun Hub.introduce() {
    note(
        "app ${BuildConfig.VERSION_NAME}, system ${Build.DISPLAY}, world $room, " +
            if (staysAwake) "may stay awake" else "may be frozen"
    )
    kotlin.concurrent.thread(
        name = "exit traces",
        isDaemon = true,
        priority = Thread.MIN_PRIORITY,
    ) {
        Diagnostics.exits(context)
    }
    val ends =
        context
            .getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(null, 0, 3)
    for (e in ends) {
        val ago = (System.currentTimeMillis() - e.timestamp) / 1000
        val process = e.processName.substringAfter(':', "main")
        note("$process ended $ago s ago: reason ${e.reason} ${e.description ?: ""}".take(200))
    }
}

internal data class GuideState(
    val step: String = "idle",
    val parts: List<Pair<String, Double>> = emptyList(),
    val hint: String = "",
    val places: List<Station> = emptyList(),
) {
    /** Recovery has no guide. Until a live list arrives, send only a picture of observed places. */
    fun forPC(room: String?, session: StationSession, fit: Found?): GuideState {
        if (room == null || fit != null && fit.room != room) return GuideState()
        if (session.live.isNotEmpty() || fit == null) return this
        when (step) {
            "idle",
            "done",
            "quiet",
            "check" -> Unit
            else -> return this
        }
        val restored =
            fit.shown.mapNotNull { station ->
                if (station.seen == 0) return@mapNotNull null
                // Keep a number from this visit, without sending IDs from an earlier PC session.
                val number = places.firstOrNull { near(it.at, station.at) }?.number ?: 0
                Station("", 0, station.at, number = number)
            }
        return copy(places = restored)
    }
}

internal fun Cue.finishedPlaces(list: List<Station>? = null, p: Progress? = null) =
    targets.mapNotNull { t ->
        if (t.known && t.part >= 1) {
            // A better lens can move the outline a little after the guide has ended.
            val k = p?.stations?.indexOfFirst { near(it.body, t.at) } ?: -1
            Station(list?.getOrNull(k)?.id ?: "", 0, t.at, number = Numbers.of(t.at.p))
        } else null
    }

fun Hub.progress(cue: Cue, list: List<Station>?, p: Progress): List<Pair<String, Double>> {
    val bars = partsOf(cue, list, p)
    val places = cue.finishedPlaces(list, p)
    // The PC must receive the answer before the guide can report "done".
    val step = cue.step.takeUnless { it == Step.DONE }?.name?.lowercase()
    val hint = if (cue.hint == Hint.NONE) "" else cue.hint.name.lowercase()
    Link.progress(step, bars, hint, places)
    return bars
}

/**
 * The stations get their numbers in the order in which the user has found them. The PC shows the
 * same ones, so both take them from here. The places are in the headset's world.
 */
internal object Numbers {
    private val places = ArrayList<DoubleArray>()

    /** Another visit, or another world. */
    @Synchronized fun clear() = places.clear()

    @Synchronized fun snapshot() = places.toList()

    @Synchronized
    fun restore(saved: List<DoubleArray>) {
        places.clear()
        places.addAll(saved)
    }

    @Synchronized
    fun of(p: DoubleArray): Int {
        val old = places.indexOfFirst { distance2(it, p) < .25 }
        if (old >= 0) return old + 1
        places += p
        return places.size
    }
}

/** A finished fit places every station, including ones with no pictures. */
internal fun completedParts(stations: List<Station>) =
    stations.map { it.id to if (it.seen > 0) 1.0 else .0 }

fun Hub.progress(step: String, stations: List<Station>? = null) =
    synchronized(outgoing) {
        // At DONE the caller still has the original PC list, without the picture counts.
        val measured = if (step == "done") usableFit?.shown else stations
        Link.progress(step, completedParts(measured.orEmpty()))
    }

internal object Link : Host.Events {
    private var peer by mutableStateOf<AllowedPC?>(null)
    val pc
        get() = peer?.name

    val currentPCId
        get() = peer?.id

    var disconnected by mutableStateOf(false)
        private set

    var ask by mutableStateOf<Ask?>(null)
        private set

    var session by mutableStateOf(StationSession())
        private set

    var marks by mutableStateOf(StationMarks())
        private set

    // A new list, tracking world or connection must not replenish the camera budget.
    val looks = StationLooks {
        requireOutgoing()
        marks = it
        changed()
    }

    val layout
        get() = session.live

    val listed
        get() = layout.isNotEmpty()

    fun prepare(id: String, memory: Memory) =
        Host(id, Build.MODEL, BuildConfig.VERSION_NAME, memory, this, ::bootTime)

    var checkingStations by mutableStateOf(false)
        private set

    var failedChecks by mutableStateOf(false)
        private set

    var measuredAgain by mutableStateOf(false)
        private set

    var waking by mutableStateOf(false)
        private set

    var power by mutableStateOf(false)
        private set

    private var sweep = 0L
    private var listID = 0L

    fun completedSweep() {
        requireOutgoing()
        sweep++
        changed()
    }

    private fun clearChecks(keepChecking: Boolean = false) {
        measuredAgain = false
        if (!keepChecking) checkingStations = false
        failedChecks = false
    }

    val replies = Replies(::currentRoom)
    @Volatile private var guide = GuideState()
    private var tellNow = false

    fun changed(recheck: Boolean = false) {
        requireOutgoing()
        tellNow = true
        if (recheck) replies.recheck()
    }

    val places
        get() = guide.places

    fun progress(
        step: String?,
        parts: List<Pair<String, Double>>,
        hint: String = "",
        places: List<Station>? = null,
    ) =
        synchronized(outgoing) {
            val old = guide
            guide =
                if (step == null) old.copy(places = checkNotNull(places))
                else GuideState(step, parts, hint, places ?: old.places)
            if (guide.step != old.step || guide.hint != old.hint) changed()
            // Bars can change order. Compare only the stable numbers that the user sees.
            if (
                places != null &&
                    (places.size != old.places.size ||
                        places.indices.any { places[it].number != old.places[it].number })
            ) {
                val numbers = places.joinToString("/") { it.number.toString() }
                Hub.note("guide stations=$numbers step=${guide.step}")
            }
        }

    fun restorePoint(): () -> Unit {
        requireOutgoing()
        val saved = guide
        val source = session
        return {
            requireOutgoing()
            if (source === session) guide = saved
        }
    }

    fun invalidate(withdraw: Boolean = false) {
        requireOutgoing()
        replies.clear()
        clearChecks()
        Numbers.clear()
        progress("idle", emptyList(), places = emptyList())
        if (withdraw) tell(Found(Hub.room, emptyList(), at = bootTime()))
    }

    fun sendHeads() = outgoing.send(host, Hub.room, Hub.rechecking)

    fun update(now: Double, told: Double): Double {
        sendNotes()
        synchronized(outgoing) {
            if (currentRoom()) sendHeads()
            if (!tellNow && now - told <= 1) return told
            tellNow = false
        }
        val on = Hub.awake() // The display query can block. Keep it outside the lock.
        synchronized(outgoing) {
            // The link can close during the display query.
            if (!replies.ready) return now
            // A cancelled guide can restore its answer before head tracking returns.
            if (replies.answerDue && !Hub.lost) sendDue()
            // The old frame has no usable station positions in this one.
            val placing = Hub.placingSweep
            val rejection = Hub.rejection
            val fit = Hub.usableFit
            val frame =
                Hub.room.takeIf {
                    !placing && currentRoom() && (listed || fit != null || Hub.found == null)
                }
            val snapshot = guide.forPC(frame, session, fit)
            val stations = JSONArray()
            for ((id, part) in snapshot.parts) stations.put(
                JSONObject().put("id", id).put("part", part)
            )
            host.send(
                JSONObject()
                    .put("t", "s")
                    .put("room", Hub.room)
                    .put("revision", replies.revision)
                    .put("awake", on)
                    .put(
                        "step",
                        if (snapshot.step == "done" && (!listed || replies.answerDue)) "idle"
                        else snapshot.step,
                    )
                    .put("stations", stations)
                    .put("hint", if (rejection == Rejection.ACCURACY) "accuracy" else snapshot.hint)
                    .put("locked", if (placing) 0 else Hub.locked)
                    .apply {
                        // These marks never enter the PC's placement or change its revision.
                        if (fit == null) return@apply
                        val extra = marks.forFit(fit)
                        val confirmed = fit.confirmed.keys + extra.confirmed
                        if (confirmed.isNotEmpty()) put("confirmed", JSONArray(confirmed))
                        if (extra.mismatched.isNotEmpty()) put("mismatched", JSONArray(extra.mismatched))
                    }
                    .put("sweep", sweep)
                    .apply { if (rejection != null) put("rejectedList", listID) }
                    .put("known", Hub.recalling)
                    .apply {
                        if (on && Hub.recallStation.isNotEmpty()) put("recallSight", Hub.recallStation)
                    }
                    .apply { Hub.floor.takeIf(Double::isFinite)?.let { put("floor", it) } }
                    .apply {
                        val estimate = Hub.estimate() ?: return@apply
                        put("sd", estimate.error.sd).put("checked", estimate.age)
                        Hub.unseen().takeIf { it.isNotEmpty() }?.let { put("unseen", JSONArray(it)) }
                        put("placementSD", estimate.error.placementSD)
                        errors(estimate.accuracy)
                    }
                    .put("pauses", !Hub.staysAwake)
                    .put("places", Station.json(snapshot.places))
                    .apply {
                        val asked = answers.search.requestStatus()
                        if (!asked.on && asked.end == AskedLook.End.NOT_YET) return@apply
                        val look = JSONObject().put("on", asked.on).put("seen", asked.seen)
                        put("look", look.put("ended", asked.end.word))
                    }
            )
        }

        return now
    }

    fun tell(f: Found, why: Tell = Tell.MEASURED) {
        requireOutgoing()
        // SteamVR can report an unrelated station before either of the measured ones.
        if (f.stations.isNotEmpty() && layout.none { n -> f.stations.any { it.id == n.id } }) {
            replies.deferAnswer()
            return
        }
        if (!replies.publish(why, f.stations.isNotEmpty())) return
        val estimate = Hub.estimate()
        host.send(
            f.message(
                    replies.revision,
                    estimate?.error?.sd,
                    why == Tell.ROLLBACK,
                    estimate?.accuracy,
                )
                .apply {
                    if (estimate != null) {
                        put("surveySD", estimate.surveySD)
                        put("placementSD", estimate.error.placementSD)
                    }
                }
        )
    }

    fun sendDue() {
        requireOutgoing()
        if (!listed || !currentRoom() || Hub.growAnswer(session)) return
        if (replies.answerDue) Hub.usableFit?.let { tell(it) }
    }

    private fun onState(m: JSONObject) {
        val state = m.text("say", 64)
        val error = if (m.has("near")) m.number("near") else 0.0
        synchronized(outgoing) {
            if (!replies.ready) return
            if (state == "no_steamvr" || m.optBoolean("noLayout")) endSession()
            waking = m.optBoolean("waking")
            power = m.optBoolean("power")
            val echo = if (m.has("revision")) m.number("revision") else null
            if (state == "aligned") {
                if (!listed || Hub.usableFit == null || !currentRoom()) return
                if (Hub.rechecking) return
                if (!replies.confirms(echo)) return
            }
            fun radius(key: String) = if (m.isNull(key)) null else m.number(key).takeIf { it > 0 }
            measuredAgain = listed && m.optBoolean("measuredAgain")
            failedChecks = session.guide.size >= 2 && m.optBoolean("failedChecks")
            checkingStations = listed && !failedChecks && m.optBoolean("checkingStations")
            replies.state(state, error, radius("stationError"), radius("handError"))
        }
    }

    private fun endSession() {
        requireOutgoing()
        if (listed) changed()
        clearChecks()
        if (session.provisional) Hub.withdrawProvisional()
        looks.listChanged(emptyList())
        session = session.ended()
        replies.unconfirm()
    }

    private fun onLayout(l: List<Station>, pending: Boolean, id: Long, from: String) {
        synchronized(outgoing) {
            if (!replies.ready) return
            if (l.isEmpty() || id <= 0) return endSession()
            listID = id
            val next = session.received(l, pending, from, bootTime())
            if (Hub.reconcile(l, next !== session)) {
                invalidate(withdraw = true)
            } else if (!listed && Hub.usableFit != null) {
                replies.deferAnswer()
            }
            // A correction invalidates a failure. The PC need not repeat an unchanged busy state.
            if (session !== next) {
                looks.listChanged(next.guide)
                clearChecks(keepChecking = l.size >= 2)
            }
            session = next
            sendDue()
            changed()
        }
    }

    override fun allow(code: String, deadline: Double): String? {
        if (!visible || !Hub.awake()) return Host.HIDDEN
        val a = Ask(code)
        ask = a
        try {
            while (true) {
                val left = ((deadline - bootTime()) * 1000).toLong()
                if (left <= 0) return Host.HIDDEN
                val yes = a.wait(minOf(1000L, left))
                if (yes != null) return if (yes) null else Host.BY_USER
                if (!visible || !Hub.awake()) return Host.HIDDEN
            }
        } finally {
            if (ask === a) ask = null
        }
    }

    override fun connected(id: String, pc: String, app: String?) {
        disconnected = false
        synchronized(outgoing) {
            waking = false
            power = false
            endSession()
            val empty = replies.newLink()
            outgoing.newLink()
            peer = AllowedPC(id, pc.ifEmpty { "PC" })
            if (empty) tell(Found(Hub.room, emptyList(), at = bootTime()))
            changed()
        }
    }

    private var report: ReportSender? = null

    override fun closed() {
        report?.cancel()
        report = null
        disconnected = true
        peer = null
        synchronized(outgoing) {
            endSession()
            waking = false
            power = false
            replies.disconnected()
        }
    }

    override fun message(type: String, m: JSONObject) {
        when (type) {
            "s" -> onState(m)
            "layout" ->
                onLayout(
                    Station.list(m.getJSONArray("stations")),
                    m.optBoolean("provisional"),
                    m.optLong("listID"),
                    m.optString("from"),
                )
            "d" -> if (replies.ready) replies.receiveDevices(m)
            "look" -> if (replies.ready) Hub.lookNow()
            "report" -> {
                val id = m.optString("id")
                val n = m.optInt("n", -1)
                if (id.length != 16 || n !in 0..4095) return
                if (n == 0 && report?.running != true) {
                    report = ReportSender(id, host.reportSender()).also { it.start() }
                } else report?.next(id, n)
            }
        }
    }
}
