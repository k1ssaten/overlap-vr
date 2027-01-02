package io.github.haor.overlap

import io.github.haor.overlap.core.*
import java.lang.management.ManagementFactory
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.system.exitProcess
import org.json.JSONArray
import org.json.JSONObject

const val TAG = "chain"
/** Tells run.py that the runner gave this process no time. The app would treat this as sleep. */
private const val STOPPED = 3
/** Only the main thread waited. That is a fault of the code and never of the runner. */
private const val WAITED = 4
val afterSleep = Move(rot(.0, -.45, .0), vec(.27, .0, -.21))
private val started = System.nanoTime()

// Give the headset a different time origin. Host and the PC must still compare clocks.
fun bootTime() = 300.0 + (System.nanoTime() - started) * 1e-9

private fun head(t: Double): Move {
    val yaw = .57 * sin(1.8 * t) + .16 * sin(3.1 * t)
    val pitch = .31 * sin(2.3 * t)
    return Move(
        mm(rot(.0, yaw, .0), rot(pitch, .0, .0)),
        vec(.16 * sin(1.6 * t), .08 * sin(1.9 * t), .11 * sin(2.7 * t)),
    )
}

private class Link : Host.Keys, Host.Events {
    val inbox = ConcurrentLinkedQueue<JSONObject>()
    private val keys = mutableMapOf<String, String>()
    val allowed = Semaphore(0)

    override fun key(pc: String) = keys[pc]

    override fun keep(pc: String, name: String, key: String) {
        keys[pc] = key
    }

    override fun forget(pc: String) = keys.remove(pc) != null

    override fun outdated(app: Host.Old) = println("old ${app.app}")

    /** run.py says "allow" when the page of the PC shows the same code. */
    override fun allow(code: String, deadline: Double): String? {
        println("code $code")
        allowed.acquire()
        return null
    }

    override fun connected(id: String, pc: String, app: String?) {
        check(!app.isNullOrBlank())
        command("connected")
    }

    override fun closed() = command("closed")

    override fun message(type: String, m: JSONObject) {
        if (type == "s") println("say ${m.optString("say")}")
        if (type == "layout") inbox.add(m)
    }

    fun command(name: String) {
        inbox.add(JSONObject().put("t", name))
    }
}

private class Headset(val host: Host, val early: Boolean, val watch: Watch) {
    private val wake = Wake(CameraRest(display = 2.5, poses = 1.0))
    private var world = Move.NONE
    private val room
        get() = "test-${wake.epoch}"

    private var on = true
    private var linked = false
    private var layout = emptyList<Station>()
    private var sight: Sightings? = null
    private var found: Found? = null
    private var keep: DriftTracker? = null
    private var attempted = false
    private var solving: FutureTask<Progress?>? = null
    private var offline = false
    private var revision = 0L
    private var nextState = .0
    private var rows = JSONArray()
    private var since = .0
    private val zero = System.getenv("CHAIN_ZERO").toDouble()
    private val offset = Instant.now().let { it.epochSecond + it.nano * 1e-9 - zero - bootTime() }

    fun event(m: JSONObject) {
        when (m.optString("t")) {
            "connected",
            "closed" -> {
                linked = m.optString("t") == "connected"
                println(if (linked) "linked" else "closed")
                layout = emptyList()
                revision = 0
                since = .0
                rows = JSONArray()
            }
            "sleep" -> {
                on = false
                wake.look(bootTime(), false, .0)
                rows = JSONArray()
                since = .0
                found = null
                keep = null
                sight = null
                offline = false
                attempted = false
            }
            "wake" -> {
                world = afterSleep
                on = true
            }
            "layout" -> {
                check(m.optString("from") == "steamvr")
                val list = Station.list(m.getJSONArray("stations"))
                val first = layout.isEmpty()
                if (!sameLayout(layout, list)) attempted = false
                layout = list
                println("layout ${list.size}")
                found?.let {
                    if (!it.fits(list)) {
                        found = null
                        keep = null
                        tell(Found(room, emptyList(), at = bootTime()))
                    } else if (first) tell(it)
                }
            }
        }
        nextState = .0
    }

    private fun tell(f: Found) {
        val now = bootTime()
        val trackingSD = keep?.error(now, (world * head(now + offset)).p)
        host.send(f.message(++revision, trackingSD))
        println("answer ${f.stations.size}")
    }

    private fun state(now: Double, p: DoubleArray) {
        val step =
            when {
                !on -> "idle"
                found != null && layout.isNotEmpty() -> "done"
                world === afterSleep -> "quiet"
                !offline && sight != null && !attempted -> "hold"
                !offline && solving != null -> "hold"
                else -> "idle"
            }
        val stations = JSONArray()
        if (step == "done") {
            for (station in layout) stations.put(
                JSONObject().put("id", station.id).put("part", 1.0)
            )
        }
        val s =
            JSONObject()
                .put("t", "s")
                .put("room", room)
                .put("revision", revision)
                .put("awake", on)
                .put("hint", "")
                .put("pauses", false)
                .put("step", step)
                .put("locked", if (offline || found != null) 2 else 0)
                .put("floor", -1.6)
                .put("stations", stations)
                .put("places", Station.json(found?.stations.orEmpty()))
        keep?.let { s.put("sd", it.error(now, p)).put("checked", now - it.seen) }
        host.send(s)
    }

    fun tick() {
        val now = bootTime()
        val epoch = wake.epoch
        wake.look(now, on, .0)
        if (wake.epoch != epoch) {
            Thread.sleep(200) // let the watch wake up and tell its side
            System.err.println("The replay stopped polling the display")
            exitProcess(if (watch.stood >= .8) STOPPED else WAITED)
        }
        val h = world * head(now + offset)
        if (on) {
            wake.pose(now)
            if (linked) {
                rows.put(json(doubleArrayOf(now) + h.p + wxyz(h.r)))
                if (rows.length() >= 5) {
                    val m = JSONObject().put("t", "p").put("room", room).put("s", rows)
                    if (since == .0) {
                        since = (rows.data[0].asJsonArray[0]).asDouble
                        m.put("local", json(Move.NONE.p + wxyz(Move.NONE.r)))
                    }
                    host.send(m.put("since", since))
                    rows = JSONArray()
                }
            }
            if (sight == null && (early || linked) && wake.mayOpen(now)) {
                offline = layout.size < 2
                sight = pictures(world)
                println("measured $room")
                nextState = .0
            }
        }
        if (linked && now >= nextState) {
            state(now, h.p)
            nextState = now + 1
        }
        // As in Hub.help, continue to poll Wake and send head poses during the fit.
        val pending = solving
        if (pending != null) {
            if (!pending.isDone) return
            solving = null
            val p = pending.get() ?: return
            if (!linked || !attempted || !on) return // sleep or a different layout
            val sd = sqrt(p.known?.initialVariance ?: 0.0)
            val f =
                Found(
                    room,
                    answerOf(layout, p),
                    othersOf(layout, p),
                    p.margin,
                    layout,
                    sd,
                    bodies = bodiesOf(p),
                    at = bootTime(),
                )
            keep = p.known?.let { DriftTracker(it, f.at, h.p) }
            found = f
            tell(f)
            nextState = .0
        } else if (linked && !attempted && layout.size >= 2 && found == null) {
            val saved = sight ?: return
            val list = layout
            attempted = true
            val task = FutureTask { solve(saved, list) }
            solving = task
            thread(isDaemon = true, name = "solve") { task.run() }
        }
    }
}

/** Tells what the replay waited for: all of Java stood still, or one line of the main thread. */
private class Watch(private val main: Thread) {
    @Volatile private var ticked = System.nanoTime()
    /** The last time that no thread of this process ran, s. */
    @Volatile
    var stood = .0
        private set

    fun tick() {
        stood = .0
        ticked = System.nanoTime()
    }

    fun start() =
        thread(isDaemon = true, name = "watch") {
            var last = System.nanoTime()
            var told = 0L
            while (true) {
                Thread.sleep(50)
                val now = System.nanoTime()
                val own = (now - last - 50_000_000) * 1e-9
                last = now
                if (own > .3) {
                    stood = own
                    val gc =
                        ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionTime }
                    System.err.println(
                        "all of Java stood still for %.2f s, %d ms of GC so far".format(own, gc)
                    )
                } else if (now - ticked > 300_000_000 && told != ticked) {
                    told = ticked
                    System.err.println("the replay waits here:")
                    main.stackTrace.take(12).forEach { System.err.println("    $it") }
                }
            }
        }
}

fun main(args: Array<String>) {
    if (args.single() == "check") return checkPictures()
    val link = Link()
    val host = Host(Host.secret(8), "JVM", HEADSET_VERSION, link, link, ::bootTime)
    val watch = Watch(Thread.currentThread())
    val headset = Headset(host, args.single() == "early", watch)
    thread(isDaemon = true) {
        for (word in generateSequence(::readlnOrNull)) if (word == "allow") link.allowed.release()
        else link.command(word)
    }
    host.start()
    watch.start()
    try {
        println("ready")
        while (true) {
            while (true) {
                val m = link.inbox.poll() ?: break
                if (m.optString("t") == "stop") return
                headset.event(m)
            }
            headset.tick()
            watch.tick()
            Thread.sleep(10)
        }
    } finally {
        host.stop()
    }
}
