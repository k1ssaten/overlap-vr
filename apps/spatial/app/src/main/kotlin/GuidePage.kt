package io.github.haor.overlap

import io.github.haor.overlap.core.Advice
import io.github.haor.overlap.core.Aim
import io.github.haor.overlap.core.Cue
import io.github.haor.overlap.core.Gaze
import io.github.haor.overlap.core.Guide
import io.github.haor.overlap.core.Hint
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.ReadingTime
import io.github.haor.overlap.core.Step
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.Way

/** What the user sees while one session of the cameras measures: the picture in the room and the words for a cue. */
internal class GuidePage(
    private val card: RoomCard,
    private val room: RoomView,
    private val world: String,
    private val resumed: Boolean,
) {
    /** The stations of the last cue. A tap means one of these. */
    var shown = emptyList<Target>()
        private set

    private val reading = ReadingTime<Say>()
    private var aiming = Double.NaN
    private var released = Double.NaN
    private var standing = Double.NaN
    private var advice: Advice.Action? = null
    private var found = 0
    private var lastLean: Lean? = null

    /** The present words have done their work. The next ones come at once. */
    fun turn() = reading.clear()

    /** The user has taken a station away. Only [left] are there, and nothing was told of them yet. */
    fun keep(left: List<Target>) {
        shown = left
        found = left.count { it.outlined }
        advice = null
        aiming = Double.NaN
        standing = Double.NaN
        lastLean = null
    }

    /**
     * [listed]: so many stations SteamVR has told, or null. [closing]: the last calculation goes on
     * without the cameras.
     */
    fun show(
        guide: Guide,
        requested: Cue,
        inWorld: Move,
        gaze: Gaze?,
        listed: Int?,
        unlisted: List<Target>,
        editable: Boolean,
        closing: Boolean,
    ) {
        val view = room.drawing
        val stage = view.stage
        val h = room.head
        shown = requested.targets
        val safe = requested.forDisplay(inWorld)
        if (guide.aim.state == Aim.State.LET_GO) released = bootTime()
        val cue = guide.display(safe, inWorld).afterRelease(bootTime() - released)
        val ring =
            guide.aim.takeIf {
                safe === requested &&
                    cue.step != Step.WALK &&
                    cue.step != Step.DONE &&
                    !closing
            }
        val lean =
            cue.walk?.let { goal ->
                lastLean?.takeIf { it.goal === goal }
                    ?: Lean(inWorld.p, goal).also { lastLean = it }
            }
        val prompt =
            guide.advice?.takeUnless {
                safe !== requested ||
                    it.atWall && cue.step == Step.OTHER ||
                    ring?.state != Aim.State.ACCEPTED &&
                        (it.action == Advice.Action.CENTER || it.action == Advice.Action.LEAN)
            }
        if (
            ring?.state == Aim.State.READ ||
                cue !== safe && (ring?.state == Aim.State.FREE || ring?.state == Aim.State.LET_GO)
        )
            reading.clear()
        val first = cue.targets.firstOrNull()
        val acquiring =
            first != null &&
                first.part < 1 &&
                cue.way == Way.AHEAD &&
                (cue.step == Step.FIND || cue.step == Step.HOLD)
        if (h != null && view.world == world) {
            val frame = stage ?: if (resumed) cue.resumedFrame(h, inWorld) else null
            val marks =
                when {
                    frame != null -> cue.targets.map { it.inStage(frame) }
                    acquiring ->
                        listOf(Target(h * inWorld.back() * first.at, .0, false))
                    else -> emptyList()
                }
            view.picture =
                Picture(
                    h,
                    marks,
                    displayWay(cue.way, prompt),
                    stage?.let { lean?.inStage(it) },
                    stage = frame,
                    search = searching(cue),
                    aim = ring?.inStage(frame ?: h * inWorld.back()),
                    removable =
                        if (stage != null && editable)
                            room.removable(
                                bootTime(),
                                inWorld,
                                stage,
                                if (ring?.state == Aim.State.READ) emptyList()
                                else cue.targets + unlisted,
                                gaze,
                            )
                        else null,
                    joined = cue.step == Step.DONE || cue.canFinish,
                    unlisted =
                        if (frame == null) emptyList() else unlisted.map { it.inStage(frame) },
                    come =
                        prompt?.action == Advice.Action.NEAR ||
                            prompt?.action == Advice.Action.MIDDLE,
                )
        }
        val known = cue.targets.count { it.outlined }
        if (
            known > found &&
                first?.outlined == true &&
                cue.way == Way.AHEAD &&
                (stage != null || room.stand == null)
        ) {
            found = known
            if (first.part < 1) Chime.FOUND.play()
        }
        val waiting = acquiring && (first?.outlined != true || stage == null && room.stand != null)
        if (!waiting) aiming = Double.NaN else if (aiming.isNaN()) aiming = bootTime()
        if (guide.advice?.action != advice) {
            advice = guide.advice?.action
            Hub.note("advice: ${advice ?: "none"}")
        }

        if (cue.step == Step.MORE) {
            reading.clear()
            card.say = lockedWords(Hub.locked, all = listed ?: 0).copy(waits = true)
        } else {
            val words =
                cueWords(
                    cue,
                    lean?.left(inWorld),
                    listed,
                    prompt,
                    if (waiting && cue.hint != Hint.UNSURE) bootTime() - aiming else null,
                    showCount = resumed || cue !== requested,
                )
            // Somebody who only turns the head has not understood what shall move.
            val stays = words.sweep && first?.reach?.let { it.width < .03 } == true
            if (!stays) standing = Double.NaN else if (standing.isNaN()) standing = bootTime()
            val next =
                // Keep the reason for discarding the pictures visible with the advice.
                if (apart(cue) && prompt != null)
                    words.copy(title = R.string.apart, more = words.title)
                else if (room.stand != null && bootTime() - standing > 1.6)
                    words.copy(more = R.string.move_body)
                else words
            card.say =
                reading.caption(
                    bootTime(),
                    next,
                    cue.step,
                    room.stand != null,
                    guide.checkingDistance,
                    led = searching(cue) == Search.NONE,
                    ring = ring != null && room.stand != null,
                )
                    .copy(enough = cue.canFinish)
                    .heard(ring?.state, card.say)
            if (Hub.ask != null) reading.clear()
        }
    }

    // The edge arrow asks for a head turn. Do not show it during a different action.
    private fun displayWay(way: Way, advice: Advice?) =
        when (advice?.action) {
            null,
            Advice.Action.FIND,
            Advice.Action.CENTER -> way
            else -> Way.AHEAD
        }
}
