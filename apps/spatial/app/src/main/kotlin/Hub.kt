package io.github.haor.overlap

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import io.github.haor.overlap.core.Openings
import io.github.haor.overlap.core.Progress
import io.github.haor.overlap.Foreground.visible
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Now on the clock of the head poses, s. */
fun bootTime() = AndroidSystem.bootNanos() * 1e-9

/** Stands still while the headset sleeps, s. */
fun awakeTime() = AndroidSystem.awakeNanos() * 1e-9

/**
 * Hub serializes service starts and stops. The display query takes displayRead, then Wake. The pose
 * reader, worker, solver and link take outgoing for changes of world, queued poses, fits and
 * numbered replies. They may take Wake and notes inside it, never displayRead. The screen-off
 * receiver only needs Wake. Drain notes before sending, outside its lock.
 */
internal val outgoing = Batches()

internal fun requireOutgoing() =
    check(Thread.holdsLock(outgoing)) { "Hold outgoing while publishing the room, poses or fit" }

/** What all parts of the app share. The service keeps it at work while another app is in front. */
@SuppressLint("StaticFieldLeak") // the application context
object Hub {
    internal lateinit var context: Context
        private set

    internal lateinit var memory: Memory
        private set

    internal lateinit var host: Host
        private set

    private lateinit var poses: PoseSource
    internal val poseFailure
        get() = poses.failure

    private var multicast: WifiManager.MulticastLock? = null
    @Volatile private var worker: Thread? = null

    val places by Link::places
    val layout by Link::layout
    val currentPCId by Link::currentPCId
    val pc by Link::pc
    val disconnected by Link::disconnected
    val ask by Link::ask
    val waking by Link::waking
    val power by Link::power
    val failedChecks by Link::failedChecks
    val measuredAgain by Link::measuredAgain

    val checkingStations
        get() =
            Link.checkingStations || (!failedChecks && Link.replies.say == "look" && locked >= 2)

    val check
        get() = stationCheck(checkingStations, failedChecks, measuredAgain, rejection)

    /** The comparison takes longer than usual: a look at each station helps. */
    val slow
        get() = Link.replies.say == "station_wait"

    val say
        get() = if (checkingStations) "joining" else Link.session.status(Link.replies.say)

    val devices
        get() = Link.replies.devices

    internal val safety =
        CameraPolicy(AndroidSystem, wake, this, outgoing, ::currentRoom, { measuringStations }, this::note)
    internal val openings = Openings()
    private val visionHost =
        VisionHost(
            bootTime = ::bootTime,
            openings = openings,
            epoch = { epoch },
            cameraReady = this::cameraReady,
            poseReady = this::poseReady,
            mayUseCamera = this::mayUseCamera,
            networksMayLoad = this::networksMayLoad,
            lost = { lost },
            visible = { visible },
            wallsMayFind = this::wallsMayFind,
            note = this::note,
        )
    val kit by lazy { Kit(context, this::note) }
    val brain by lazy { Brain(context, visionHost) }

    val allowedPCs: List<AllowedPC>
        get() = memory.allowedPCs

    suspend fun forgetPC(id: String): Boolean = withContext(Dispatchers.IO) { host.forget(id) }

    @Volatile
    var idleSince = 0.0
        private set

    /** Short label for the window, from the same ID as the discovery reply. */
    lateinit var headsetCode: String
        private set

    val inRoom by Foreground::inRoom

    /** The room is open only to show how the known place comes back. It measures nothing itself. */
    @Volatile var recallRoom = false

    /** What the present look for the known place sees, for the marks. Null: no look runs. */
    @Volatile internal var recallSight: Progress? = null

    fun prepare(c: Context) {
        context = c
        Updates.prepare()
        safety.watchDisplay { Visit.displayOff() }
        memory = Memory(c)
        val id = memory.id
        headsetCode = id.takeLast(4).uppercase()
        host = Link.prepare(id, memory)
        poses = prepareTracking { take, note -> HeadPoses(context, take, note) }
        lookAtPower()
        // A page cannot read a state that another thread creates while the page is composed.
        // This loads the files that hold states before the threads start.
        check(
            found == null && !Visit.seen && sweepStorage == SweepStorage.NONE && recallStation.isEmpty()
        )
        remember()
    }

    @Synchronized
    fun start(camera: Boolean) {
        val starting = safety.startService(camera)
        if (starting) {
            idleSince = awakeTime()
            world()
        }
        // The emulator supplies its own poses and has no native tracking library.
        if (BuildConfig.FLAVOR != "emulator") poses.start()
        if (!starting) return
        host.start()
        multicast =
            context.getSystemService(WifiManager::class.java).createMulticastLock("search").apply {
                setReferenceCounted(false)
                acquire()
            }
        val thread = Thread(::work, "hub")
        worker = thread
        thread.start()
    }

    @Synchronized
    fun stop() {
        if (!alive) return
        safety.stopService()
        synchronized(outgoing) { updateRecallStation() }
        worker = null
        poses.stop()
        host.stop()
        multicast?.release()
    }

    /** A PC has connected before: the next time nobody needs to answer a question. */
    val paired
        get() = allowedPCs.isNotEmpty()

    private fun work() {
        introduce()
        var told = 0.0
        var minded = 0.0
        var looked = bootTime()
        var lastSleep = slept()
        while (worker === Thread.currentThread()) {
            Thread.sleep(45)
            if (worker !== Thread.currentThread()) return
            val gap = bootTime() - looked
            val sleep = slept()
            if (gap > 2) {
                val detail =
                    if (sleep != null && lastSleep != null)
                        "%.0f s of it asleep".format(sleep - lastSleep)
                    else "sleep unknown"
                note("this app stood still for %.0f s, $detail".format(gap))
            }
            looked += gap
            lastSleep = sleep
            awake()
            world()
            val now = bootTime()
            if (pc != null || visible) idleSince = awakeTime()
            if (now - minded > (if (seeking) .08 else .5)) {
                minded = now
                safety.checkPermission()
                scheduleBackgroundWork()
            }

            if (pc != null) told = Link.update(now, told)
        }
    }
}

internal fun Hub.eyes(context: Context): GazeSource = EyeReader(context, this::note)
