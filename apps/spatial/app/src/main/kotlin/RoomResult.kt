package io.github.haor.overlap

import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.rings
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** The page after the measurement: what was found, if the PC agrees, and what the user can do next. */
internal class RoomResult(
    private val visit: RoomVisit,
    private val card: RoomCard,
    private val room: RoomView,
) {
    /** The PC has agreed with the present answer, and the user has heard it. */
    private var announced = visit.reason != Visit.Reason.MEASURE
    @Volatile private var stay = false

    fun keepMeasuring() {
        Hub.note("press hs.keep_measuring")
        stay = true
    }

    /** A new measurement begins. Its answer gets a sound of its own. */
    fun expect() {
        announced = false
    }

    suspend fun awaitList(world: String): Boolean {
        // The helper can use the saved sightings when the list arrives.
        visit.publishStep { Hub.progress("idle") }
        while (visit.scope.isActive && Hub.found == null && Hub.room == world) {
            delay(100)
            if (Hub.placingSweep) {
                card.say = Say.look
                continue
            }
            if (Hub.pc != null) {
                if (Hub.waking && Hub.say == "no_stations") {
                    card.say = wakingWords
                    continue
                }
                if (visit.currentList.size == 1) {
                    card.say = lockedWords(Hub.locked, R.string.wait_second)
                    continue
                }
                val compared = compareWords(Hub.say, Hub.check, Hub.slow, Hub.locked)
                if (compared != null) {
                    card.say = compared
                    continue
                }
            }
            val why = waitingFor(if (Hub.pc != null) Hub.say else null, Hub.paired)
            card.say =
                if (Hub.sweepStorage == SweepStorage.NONE)
                    Say(R.string.locked, why, Hub.locked, end = true)
                else lockedWords(Hub.locked, why, saved = Hub.saved)
        }

        return Hub.found != null
    }

    fun showAnswer(aligned: Boolean, unlisted: List<Target>, editable: Boolean = false) {
        val found = Hub.found
        found?.let(::tally)
        val h = room.head ?: return
        val frame = room.drawing
        val stage = frame.stage
        frame.picture =
            Picture(
                h,
                if (stage == null || found?.room != frame.world) emptyList()
                else found.marks(stage),
                one = aligned,
                stage = stage,
                removable =
                    if (editable && stage != null && found?.room == frame.world) {
                        val time = bootTime()
                        val inWorld = stage.back() * h
                        val gaze = room.stand?.gaze(time, inWorld)
                        room.removable(time, inWorld, stage, found.bodies + unlisted, gaze)
                    } else null,
                unlisted =
                    if (stage == null || found?.room != frame.world) emptyList()
                    else unlisted.map { it.inStage(stage) },
                joined = true,
            )
    }

    /** The points on the card, the ticks at the stations and the title all come from the answer. */
    private fun tally(found: Found) {
        if (visit.reason == Visit.Reason.MEASURE) {
            val done = found.count.done
            card.progress = Count(done, maxOf(done, visit.currentList.size), visit.currentList.isNotEmpty())
        }
    }

    /** A complete one goes first: the ring of the guide is for a first station that is not. */
    private fun Found.marks(stage: Move) =
        bodies.sortedByDescending { it.part }.map { it.inStage(stage) }

    /**
     * The result stays until the user chooses. Only the button adds one more sweep: at this moment
     * the user still looks at the station, so a look is no wish to go on. The cameras do not wait
     * longer than [OFFER]. After that only Finish is left.
     */
    suspend fun offerFinish(
        world: String,
        stations: Int,
        m: Measure,
        unlisted: List<Target>,
    ): Boolean {
        if (room.stand == null) return false
        fun current() =
            Hub.room == world &&
                Hub.found != null &&
                visit.currentList.size == stations &&
                !needsWalk(Hub.say) &&
                !Hub.lost &&
                !m.ended &&
                m.problem == null

        stay = false
        val until = bootTime() + OFFER
        while (
            visit.scope.isActive && current() && !stay && room.focus.request == null && bootTime() < until
        ) {
            // Without a Stage pose the card cannot pin. Stop the cameras.
            if (room.head == null && room.stand?.awaitingPose == false) return false
            val aligned = confirmed()
            soundWhenAligned(aligned)
            showAnswer(aligned, unlisted, editable = m is CameraMeasure)
            card.say = finishWords(aligned, card.progress)
            delay(60)
        }
        return stay && room.focus.request == null
    }

    suspend fun measured(): Boolean {
        if (Hub.found != null) return true
        if (Hub.correcting()) {
            room.empty()
            card.say = Say(R.string.look_again)
            while (visit.scope.isActive && Hub.correcting()) delay(90)
        }
        return Hub.found != null
    }

    fun confirmed() =
        Hub.pc != null && Hub.found != null && Hub.say == "aligned" && !Hub.lost

    private fun soundWhenAligned(aligned: Boolean) {
        if (!announced && aligned) {
            announced = true
            Chime.ALIGNED.play()
        }
    }

    private fun result(aligned: Boolean) =
        GuideResult(
            aligned,
            Hub.say,
            Hub.pc != null,
            Hub.paired,
            card.progress,
            Hub.check,
            Hub.slow,
            Hub.saved,
            Hub.waking,
        )

    fun doneText() {
        if (Hub.sweepStorage == SweepStorage.PREVIOUS) Hub.found?.let(::tally)
        val aligned = confirmed()
        soundWhenAligned(aligned)
        card.say = result(aligned).done()
    }

    /** The user holds the controllers and sees if SteamVR has them in the same place. */
    suspend fun check() {
        var lastStations: List<Station>? = null
        while (visit.scope.isActive) {
            delay(15)
            val h = room.head ?: continue
            if (!measured()) return
            val found = Hub.found ?: return
            val frame = room.drawing
            if (frame.world != found.room) continue
            val stage = frame.stage
            tally(found)
            val stations = found.stations
            if (stations !== lastStations) {
                visit.publishStep(found.room) { Hub.progress("check", found.shown) }
                lastStations = stations
            }
            val aligned = confirmed()
            soundWhenAligned(aligned)
            val devices = Hub.devices
            val hands =
                if (aligned && stage != null) rings(devices, stage, bootTime()) else emptyList()
            frame.picture =
                Picture(
                    h,
                    // The PC can correct its list, and the headset its world: always the newest.
                    if (stage == null) emptyList() else found.marks(stage),
                    one = aligned,
                    devices = hands,
                    stage = stage,
                )
            card.say =
                result(aligned)
                    .hands(room.stand?.marksReady != false, stage != null, hands.size, devices.size)
        }
    }

    companion object {
        /** The cameras stay open for another sweep this long after the result, s. */
        const val OFFER = 60.0
    }
}
