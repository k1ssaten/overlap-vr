@file:JvmName("World")

package io.github.haor.overlap

import io.github.haor.overlap.Link.replies
import io.github.haor.overlap.core.Leap
import io.github.haor.overlap.core.MapFrame
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Pause
import io.github.haor.overlap.core.PoseTrack
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.quatMatrix
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.turnOf
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.min
import kotlin.math.roundToLong

private val leap = Leap()
private val pause = Pause()
// A worker tick consumes a pause. A measurement needs the whole chain of map comparisons.
internal val sinceFit = Pause()
@Volatile private var stationary = false
internal val Hub.mapStill
    get() = stationary

/**
 * From the current world to the stationary frame. The native reader asks after each break of the
 * poses and goes on asking. An answer holds until another one or the next break, however late it is
 * read here. Another name of the world is no break.
 */
@Volatile
internal var mapFrame: MapFrame? = null
    private set
internal var frameSince = .0
    private set
private var streamed: HeadPose? = null

private fun forgetFrame(at: Double) {
    mapFrame = null
    frameSince = at
}

@Volatile private var worldEpoch = 0L

internal fun currentRoom() = wake.current(worldEpoch, bootTime())

@Volatile private var trajectory = PoseTrack()
val Hub.track
    get() = trajectory

private val process = Host.secret(8)
private var jumps = 0
private var worldSleep = Double.NaN
private var last: HeadPose? = null
private var reportedDisplay = Double.NEGATIVE_INFINITY
private var notedLocal: Move? = null
private var readerLocal: Move? = null

internal fun anchorHead(world: String): HeadPose? =
    synchronized(outgoing) { last?.takeIf { world == Hub.room && alive && currentRoom() } }

@Volatile private var name = ""
val Hub.room
    get() = name

internal val Hub.head: DoubleArray?
    get() {
        requireOutgoing()
        return last?.p
    }

@Volatile private var ground = Double.NaN
val Hub.floor
    get() = ground

internal fun Hub.prepareTracking(): HeadPoses {
    worldSleep = slept() ?: Double.NaN
    name = worldName()
    return HeadPoses(context, this::take)
}

fun Hub.stageFloor(world: String, headY: Double, height: Double) {
    if (height in .7..2.3) synchronized(outgoing) { if (world == room) ground = headY - height }
}

// A short sleep while the process was dead need not advance the sleep clock.
private fun worldName() = "$process-${jumps++}"

private fun awakeInWorld() = slept()?.let { abs(it - worldSleep) <= .02 } == true

/** A recognized room brings its floor along until a Stage tells it anew. */
internal fun Hub.floorAgain(y: Double) {
    requireOutgoing()
    if (!ground.isFinite()) ground = y
}

fun Hub.take(p: HeadPose) {
    synchronized(outgoing) {
        if (p.firstInStream) sinceFit.disconnected()
        val relocated = p.local != null && last?.local !== p.local
        if (!pause.pose(p.t, relocated, p.map)) return
        // Clearing the app's pose queue is not a relocation in the native stream.
        sinceFit.pose(p.t, p.local != null && p.local !== readerLocal, p.map)
        readerLocal = p.local
        if (relocated || last?.let { p.t - it.t > .3 } == true) stationary = false
        p.map?.let { stationary = it.still }
        wake.pose(p.t)
        val on = displaySince
        if (p.t >= on && on != reportedDisplay) {
            reportedDisplay = on
            // A gap already reports the first pose that follows it.
            if (last?.let { p.t - it.t > .3 } != true) note("first pose")
        }
        val jump = leap.add(p.t, Move(quatMatrix(xyzw(p.q)), p.p))
        val before = streamed
        streamed = p
        if (
            before == null ||
                p.firstInStream ||
                before.local !== p.local ||
                p.t - before.t > .3 ||
                jump != null
        )
            forgetFrame(p.t)
        p.frame?.stationary?.let {
            // A look can be on its way with the present one.
            if (mapFrame?.tells(it) != true) mapFrame = MapFrame(frameSince, it, Device.mapError)
        }
        last?.let {
            val gap = p.t - it.t
            val turn = 2 * acos(min(1.0, abs(it.q.indices.sumOf { k -> it.q[k] * p.q[k] })))
            val moved = norm(sub(p.p, it.p)) > .15 || turn > .35
            if (gap > .3) note("head poses missing for %.3f s".format(gap))
            if (gap > .3 && currentRoom()) {
                // Leap cannot tell a change of world from motion across a gap.
                if (displaced()) {
                    // Only a small gap within the same awake pose stream can be checked later.
                    val brief =
                        gap <= .5 && !moved && !p.firstInStream && jump == null && awakeInWorld()
                    newWorld(epoch, "gap", gapAt = p.t.takeIf { brief })
                }
            }
            if (p.local != null && it.local !== p.local) {
                val change = notedLocal?.let { l -> l.back() * p.local }
                val mm = if (change == null) 0.0 else 1e3 * norm(sub(change.at(p.p), p.p))
                val turned = if (change == null) 0.0 else degrees(norm(turnOf(change.r)))
                // The system can also move the frame in many small steps. Tell only their sum.
                if (mm > 3 || turned > .1)
                    note(
                        "local frame changed %.1f mm %.2f deg, pose gap %.3f s"
                            .format(mm, turned, gap)
                    )
                if (change == null || mm > 3 || turned > .1) notedLocal = p.local
            }
            if (gap < .15 && moved) {
                note("the world has jumped")
                forgetFrame(p.t)
                wake.pose(p.t, jumped = true)
                newWorld(epoch, "jump", p.t)
            }
        }
        if ((p.firstInStream || p.map?.still == false) && relyingOnMap)
            newWorld(epoch, if (p.firstInStream) "reader" else "map")
        last = p
        outgoing.add(p)
        track.add(p.t, p.p, xyzw(p.q))
        if (jump != null) {
            if (!currentRoom()) newWorld(epoch, "blind")
            else if (displaced(jump)) newWorld(epoch, "leap")
        }
        if (p.map != null && currentRoom() && awakeInWorld()) resumeFit()
        if (pc != null && outgoing.changed(p) && currentRoom() && awakeInWorld()) Link.sendHeads()
    }
}

private fun xyzw(q: DoubleArray) = doubleArrayOf(q[1], q[2], q[3], q[0])

internal fun Hub.world() =
    synchronized(outgoing) {
        val current = epoch
        val sample = slept() ?: return@synchronized
        if (worldSleep.isNaN()) worldSleep = sample
        val clock = abs(sample - worldSleep) > .02
        if (!clock) {
            if (worldEpoch == current) {
                if (currentRoom()) {
                    pause.watched()
                    resumeFit()
                }
                return@synchronized
            }
            val same = if (wake.paused(worldEpoch)) pause.room(bootTime()) else Pause.Room.OTHER
            if (same == Pause.Room.UNKNOWN) {
                replies.unconfirm("relook")
                return@synchronized
            }
            if (same != Pause.Room.OTHER) {
                note("the room $room is still the same after a pause: $same")
                pause.watched()
                if (same == Pause.Room.FOUND) {
                    replies.unconfirm("relook")
                    recheck()
                }
                worldEpoch = current
                Link.sendDue()
                Link.changed()
                return@synchronized
            }
        }
        val display = !wake.paused(worldEpoch)
        val reason = if (clock) "clock" else if (display) "display" else "pause"
        newWorld(current, reason, sleep = clock || display, sample = sample)
    }

private fun Hub.newWorld(
    current: Long,
    reason: String,
    at: Double? = null,
    sleep: Boolean = false,
    gapAt: Double? = null,
    sample: Double? = slept(),
) {
    requireOutgoing()
    last = null
    trajectory = PoseTrack()
    discardFit(at, sleep, gapAt)
    rename(reason, sample)
    worldEpoch = current
}

/**
 * A jump found later by the cameras already has good poses in the new frame. Keep them locally for
 * the next picture, but never send a batch across that boundary.
 */
internal fun Hub.renameWorld(reason: String) {
    requireOutgoing()
    forgetFrame(bootTime())
    rename(reason, slept())
}

private fun Hub.rename(reason: String, sample: Double?) {
    val now = worldName()
    val delta = sample?.let { it - worldSleep }?.takeIf { it.isFinite() }
    if (sample != null) worldSleep = sample
    pause.watched()
    stationary = false
    outgoing.newWorld()
    note(
        "world $room -> $now reason=$reason sleepMs=${delta?.let { (it * 1000).roundToLong() } ?: "unknown"}"
    )
    Link.invalidate()
    ground = Double.NaN
    name = now
    Link.changed()
    AnchorLog.world(now)
}
