package io.github.haor.overlap

import io.github.haor.overlap.core.Advice
import io.github.haor.overlap.core.Aim
import io.github.haor.overlap.core.Cue
import io.github.haor.overlap.core.Hint
import io.github.haor.overlap.core.ReadingTime
import io.github.haor.overlap.core.Step
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.Way

/** What the user is told now: a title, sometimes a second text, and the numbers for both. */
data class Say(
    val title: Int,
    val more: Int? = null,
    val number: Int = 0,
    /** So many there are in all, for a title that tells it. */
    val all: Int = 0,
    val end: Boolean = false,
    /** The user can also go on measuring. */
    val offer: Boolean = false,
    val advice: Advice.Action? = null,
    /** Not the end, but what is measured is enough for one: Finish takes the place of Exit. */
    val enough: Boolean = false,
    /** The user may look for one more station. What is left of the card must not be in the way. */
    val waits: Boolean = false,
    /** The user has done what the second text asks for. It goes out of view, and the card keeps its size. */
    val heard: Boolean = false,
) {
    companion object {
        val broken = Say(R.string.broken, R.string.broken_more)
        val preparing = Say(R.string.wait, R.string.wait_more)
        val again = Say(R.string.look_again, end = true)
        /** One look at a station can bring the known place back. */
        val look = Say(R.string.look_again, R.string.look_restores)

        /** The known room is back. The window and the card say the same of an approximate place. */
        fun back(approximate: Boolean) =
            if (approximate) Say(R.string.approximate, R.string.approximate_more)
            else Say(R.string.restored)
    }

    /** The body has to move, and the ring around the station lights up behind it. */
    val sweep
        get() = title == R.string.move_sideways

    val changePlace
        get() =
            advice == Advice.Action.NEAR ||
                advice == Advice.Action.MIDDLE ||
                advice == Advice.Action.SIT
}

/**
 * A station is in the ring, so nobody has to be told to look at one. The outline is still drawn, and until it is
 * complete a step to the side does not count with a list from SteamVR: the next words wait for that. The ring
 * can check the same thing again for a moment. Only when it lets go the text comes back.
 */
internal fun Say.heard(ring: Aim.State?, old: Say?) =
    copy(
        heard =
            more == R.string.aim_ring &&
                when (ring) {
                    Aim.State.ACCEPTED -> true
                    Aim.State.HOLDING, Aim.State.CHECKING -> old?.heard == true && old.title == title
                    else -> false
                }
    )

/** Two places that do not fit together. One alone cannot disagree with anything. */
internal fun apart(c: Cue) = c.hint == Hint.UNSURE && c.targets.size >= 2

/**
 * The guide has given up. The card has only Exit, so its words tell what comes after that.
 * [listed]: the SteamVR that runs now has given the list. Only then can the user check it there.
 */
internal fun stoppedWords(cue: Cue, listed: Boolean) =
    when {
        cue.hint == Hint.CAMERA -> Say(R.string.camera_model, R.string.camera_model_more)
        cue.hint == Hint.PARALLAX -> Say(R.string.window_resume, R.string.camera_weak)
        // The pictures so far are kept.
        cue.hint == Hint.FAR -> Say(R.string.window_resume, R.string.stopped_far)
        apart(cue) && listed -> Say(R.string.apart, R.string.stopped_apart)
        else -> Say(R.string.window_resume, R.string.stopped_short)
    }

/**
 * In the window there is no light on the walls, so it still needs the directions in words.
 * [led]: points of light lead to the station that is wanted. [ring]: the ring is in the view.
 */
internal fun ReadingTime<Say>.caption(
    now: Double,
    next: Say,
    step: Step,
    stage: Boolean,
    checkingDistance: Boolean,
    led: Boolean,
    ring: Boolean = false,
): Say {
    if (
        step == Step.DONE || next.title == R.string.apart || next.advice == Advice.Action.CHECK_LIST
    )
        return show(now, next, interrupt = true)
    // A completed sweep cannot become useful again, unlike a brief loss of the outline.
    if (
        shown?.sweep == true &&
            (step == Step.OTHER ||
                next.title == R.string.measured ||
                next.title == R.string.checking)
    )
        clear()
    val old = shown
    val sweep = next.sweep
    val searching = next.title == R.string.back || next.title == R.string.find
    val aiming =
        next.title == R.string.hold && next.more == null || next.title == R.string.other_ahead
    if (stage && (aiming || sweep) && framing(now, aiming)) return Say(R.string.hold)
    // The next box may be in view already. The brackets take over without a turn prompt.
    if (stage && old != null) {
        if ((aiming || searching) && old.sweep && recent(now)) return old
        if (
            old.title == R.string.other_more ||
                old.title == R.string.find ||
                old.title == R.string.hold
        ) {
            if (aiming) return show(now, old)
            // Let the first bar appear, or the guide settle a possible change of place.
            if (sweep && old.title == R.string.find && recent(now, .24)) return old
            if (sweep && checkingDistance && recent(now, .5)) return old
        }
    }
    val text =
        if (!stage) next
        else
            when {
                next.title == R.string.walk_left || next.title == R.string.walk_right ->
                    Say(R.string.advice_lean, R.string.walk_more)
                aiming || next.title == R.string.measured -> Say(R.string.hold)
                next.title == R.string.back -> Say(R.string.back, R.string.back_light)
                next.more == R.string.other_late -> Say(R.string.other_more, R.string.other_late)
                // It is in the ring already: there is nothing more to center.
                ring && next.more == R.string.aim_box -> Say(R.string.hold)
                ring && next.title == R.string.other_more -> Say(R.string.other_more, R.string.aim_ring)
                ring && next.more == R.string.other_more -> Say(R.string.other_more, R.string.aim_ring)
                ring && next.more == R.string.find_more -> Say(R.string.find, R.string.aim_ring)
                next.more == R.string.other_more ->
                    Say(R.string.other_more, if (led) R.string.back_light else R.string.look_light)
                else -> next
            }
    if (old != null && old.title != text.title) {
        // Withdraw a cancelled move now, even if the instruction is new.
        if (
            old.advice != null ||
                old.more == R.string.walk_more ||
                old.title == R.string.checking ||
                old.title == R.string.find_far ||
                old.sweep && (next.changePlace || sweep) ||
                old.title == R.string.find && sweep
        ) {
            clear()
            if (stage && old.changePlace && !sweep && text.title != R.string.other_more)
                return show(now, Say(R.string.hold))
        }
    }
    val words = show(now, text)
    // A slide and the sideways illustration can ask for the same move.
    return if (words.title == text.title && words.advice != text.advice)
        words.copy(advice = text.advice)
    else words
}

/** No numbers: nothing in the room tells the user which station is the first. */
private fun adviceWords(a: Advice, c: Cue, listed: Int?): Say? {
    fun prompt(title: Int, more: Int? = null) = Say(title, more, advice = a.action)
    return when (a.action) {
        // The first finder box is not a reason to ask for the next station.
        Advice.Action.FIND ->
            if (c.targets.any { it.outlined }) prompt(R.string.advice_find) else null
        Advice.Action.CENTER -> prompt(R.string.advice_center)
        Advice.Action.LEAN -> prompt(R.string.advice_lean)
        // The user cannot repair a list. Another angle can still settle a doubt of the measurement.
        Advice.Action.CHECK_LIST -> prompt(R.string.advice_list, R.string.unsure_more)
        Advice.Action.NEAR ->
            if (a.atWall) Say(R.string.move_sideways)
            else prompt(R.string.advice_near, R.string.advice_near_more)
        Advice.Action.MIDDLE ->
            // The two that are farthest apart show best how the room stands, however many there are.
            prompt(R.string.advice_middle, R.string.advice_middle_more)
        Advice.Action.SIT -> prompt(R.string.advice_sit)
    }
}

internal fun cueWords(
    c: Cue,
    leanLeft: Boolean? = null,
    listed: Int? = null,
    advice: Advice? = null,
    aiming: Double? = null,
    showCount: Boolean = false,
): Say {
    if (c.step == Step.MORE)
        return lockedWords(c.targets.count { it.part >= 1 }, all = listed ?: 0)
    if (advice != null)
        adviceWords(advice, c, listed)?.let {
            return it
        }
    if (aiming != null && c.hint != Hint.UNSURE)
        return Say(R.string.hold, if (aiming >= 3) R.string.aim_box else null)
    // Every outline is complete, but there is no answer yet. Say so, or the user waits for a
    // button without a reason.
    val all = c.targets.size >= 2 && c.targets.all { it.outlined && it.part >= 1 }
    val complete = listed != null && c.targets.size >= listed
    return when {
        c.hint == Hint.STILL -> Say(R.string.check_still)
        // Only these places are forgotten when the user leaves now, see unfinished.
        apart(c) -> Say(R.string.apart, R.string.unsure_more)
        c.hint == Hint.UNSURE || all && c.hint != Hint.NONE ->
            Say(R.string.unsure, R.string.unsure_more)
        all && (c.step == Step.HOLD || c.step == Step.OTHER && complete) ->
            Say(R.string.checking, R.string.checking_more)
        c.step == Step.FIND && c.hint == Hint.FAR -> Say(R.string.find_far, R.string.find_far_more)
        c.step == Step.FIND && c.targets.isEmpty() -> Say(R.string.find, R.string.find_more)
        c.step == Step.HOLD && c.way != Way.AHEAD ->
            Say(
                R.string.back,
                when (c.way) {
                    Way.LEFT -> R.string.back_left
                    Way.BEHIND -> R.string.back_behind
                    Way.UP -> R.string.back_up
                    Way.DOWN -> R.string.back_down
                    else -> R.string.back_right
                },
            )
        c.step == Step.HOLD && c.hint == Hint.FAR ->
            if (c.targets.firstOrNull()?.reach?.full == false)
                Say(R.string.move_sideways, R.string.move_body)
            else Say(R.string.unsure, R.string.unsure_more)
        c.step == Step.FIND || c.step == Step.HOLD -> {
            val t = c.targets.firstOrNull()
            when {
                t?.outlined != true || t.outline < 1 -> Say(R.string.hold)
                t.part >= 1 -> Say(R.string.measured, R.string.measured_more)
                else -> Say(R.string.move_sideways)
            }
        }
        c.step == Step.WALK ->
            Say(
                when (leanLeft) {
                    true -> R.string.walk_left
                    false -> R.string.walk_right
                    null -> R.string.walk_face
                },
                R.string.walk_more,
            )
        showCount && c.betweenStations && c.hint == Hint.NONE ->
            Say(R.string.other_more, R.string.locked, c.targets.count { it.part >= 1 })
        c.step == Step.OTHER ->
            Say(
                when (c.way) {
                    Way.LEFT -> R.string.other_left
                    Way.RIGHT -> R.string.other_right
                    Way.AHEAD -> R.string.other_ahead
                    Way.BEHIND -> R.string.other_behind
                    Way.UP -> R.string.other_up
                    Way.DOWN -> R.string.other_down
                },
                if (c.hint == Hint.FAR) R.string.other_late else R.string.other_more,
            )
        else -> Say(R.string.found_title, R.string.done_measured)
    }
}

/** What comes after the stations are measured, with or without a list from SteamVR. */
internal fun waitingFor(status: String?, paired: Boolean = false): Int =
    when (status) {
        null -> if (paired) R.string.locked_text else R.string.locked_first
        "update_pc" -> R.string.update_pc
        "update_headset" -> R.string.update_headset
        "aligned" -> R.string.aligned_text
        "turn" -> R.string.found_turn
        "rough" -> R.string.different
        "joining",
        "looking" -> R.string.joining
        "holding" -> R.string.holding
        "asleep",
        "slept",
        "relook" -> R.string.relook
        "station_wait" -> R.string.wait_stations_more
        "moved" -> R.string.moved_text
        "which" -> R.string.which_more
        "step_farther" -> R.string.step_farther
        "carry_device" -> R.string.carry_device
        "second" -> R.string.wait_second
        "early" -> R.string.early_text
        "glance" -> R.string.glance_text
        "remeasure" -> R.string.remeasure_text
        "no_stations" -> R.string.no_stations_text
        "no_head",
        "no_steamvr" -> R.string.found_steamvr
        else -> R.string.see_pc
    }

/**
 * What the PC found when it compared the [n] places with SteamVR. Null: that is not the state now.
 * [listed]: so many stations has SteamVR now. With fewer than measured another look changes nothing.
 */
internal fun compareWords(
    status: String?,
    check: String,
    slow: Boolean,
    n: Int,
    listed: () -> Int = { Link.session.guide.size },
): Say? =
    when {
        check == "busy" && slow && listed() in 1 until n ->
            Say(R.string.some_stations, R.string.one_station_text, listed(), end = true)
        check == "busy" ->
            Say(
                R.string.compare,
                if (slow) R.string.compare_long else R.string.compare_more,
                n,
                end = true,
            )
        status != "look" -> null
        // The same measurement again would fail again, so the text tells what has to be different.
        check == "accuracy" -> Say(R.string.imprecise, R.string.imprecise_finish, end = true)
        check == "accuracy_again" -> Say(R.string.imprecise, R.string.see_pc, end = true)
        check == "failed" -> Say(R.string.apart, R.string.finish_again, end = true)
        // Two measurements agree with each other. The page of the PC tells what is left.
        check == "again" -> Say(R.string.apart, R.string.see_pc, end = true)
        else -> null
    }

internal fun trackingWords(failure: PoseFailure?) =
    when (failure) {
        null -> Say(R.string.lost, R.string.lost_more)
        PoseFailure.RETRYING -> Say(R.string.wait, R.string.wait_tracking)
        PoseFailure.REPEATED -> Say(R.string.lost)
    }

internal fun cameraWords(unavailable: Boolean, denied: Boolean, lost: Boolean): Say =
    when {
        unavailable -> Say.broken
        denied -> Say(R.string.camera_title, R.string.camera_text)
        lost -> trackingWords(null)
        else -> Say.preparing
    }

/** The stations are measured, and only SteamVR is missing. */
private val withoutSteamVR =
    setOf(R.string.locked_text, R.string.locked_first, R.string.found_steamvr)

/**
 * [all]: how many the SteamVR that runs now has listed, 0 without a list. [saved]: the measurement
 * outlasts a sleep and the end of this app. Null: it is being written.
 */
internal fun lockedWords(
    n: Int,
    more: Int = R.string.locked_more,
    all: Int = 0,
    saved: Boolean? = true,
) =
    when {
        more !in withoutSteamVR ->
            if (n < all) Say(R.string.locked_of, more, n, all, end = true)
            else Say(R.string.locked, more, n, end = true)
        saved == null -> Say(R.string.saving, R.string.saving_more, n, end = true)
        saved -> Say(R.string.saved_title, more, n, end = true)
        else ->
            Say(
                R.string.unsaved,
                if (more == R.string.found_steamvr) R.string.unsaved_more
                else R.string.unsaved_connect,
                n,
                end = true,
            )
    }

/** Without a list from SteamVR the title tells only how many are measured. */
private fun measuredWords(count: Count) =
    when {
        count.done > 0 && !count.listed -> Say(R.string.locked, number = count.done, end = true)
        count.done in 1 until count.all ->
            Say(R.string.locked_of, number = count.done, all = count.all, end = true)
        else -> Say(R.string.found_title, end = true)
    }

/** With stations left the user can go on by looking at the next one. */
internal fun finishWords(aligned: Boolean, count: Count): Say {
    val left = R.string.locked_more.takeIf { count.done in 1 until count.all }
    return (if (aligned) Say(R.string.aligned_title, end = true) else measuredWords(count))
        .copy(more = left, offer = true)
}

internal fun needsWalk(status: String?) =
    status == "which" || status == "step_farther" || status == "carry_device"

/**
 * The answer is kept a moment before the guide speaks again. The words of the last look stay until then, with
 * Finish in the capsule. Else [finishedWords] would make a page of the end out of them, for two pictures.
 */
internal fun keptWords(s: Say?) = s?.copy(enough = true)

/** The window can take over a completed visit before it has any caption of its own. */
internal fun finishedWords(s: Say?, storage: SweepStorage, locked: Int): Say {
    if (storage == SweepStorage.PREVIOUS)
        return Say(R.string.unsaved_now, R.string.previous_back, locked, end = true)
    val words = s ?: Say.preparing
    return if (words.end || words.enough) words else words.copy(end = true)
}

/** The PC wakes the stations. Until they answer nothing is wrong with their power. */
internal val wakingWords = Say(R.string.waking, R.string.compare_more, end = true)

internal class GuideResult(
    private val aligned: Boolean,
    private val status: String,
    private val connected: Boolean,
    private val paired: Boolean,
    private val count: Count,
    private val check: String = "",
    private val slow: Boolean = false,
    private val saved: Boolean? = true,
    private val waking: Boolean = false,
) {
    fun done(): Say =
        if (aligned) Say(R.string.aligned_title, R.string.aligned_text, end = true)
        else if (needsWalk(status)) Say(R.string.which, waitingFor(status), end = true)
        else if (connected && status == "no_stations" && waking) wakingWords
        else {
            val more = waitingFor(status.takeIf { connected }, paired)
            compareWords(status.takeIf { connected }, check, slow, count.done)
                ?: if (more in withoutSteamVR) lockedWords(count.done, more, saved = saved)
                else measuredWords(count).copy(more = more)
        }

    fun hands(ready: Boolean, stage: Boolean, visible: Int, devices: Int): Say =
        when {
            !ready -> Say(R.string.wait, R.string.stage_wait)
            needsWalk(status) -> Say(R.string.which, waitingFor(status), end = true)
            !aligned -> done()
            !stage -> Say(R.string.aligned_title, R.string.stage_wait, end = true)
            visible < devices ->
                Say(
                    if (visible == 0) R.string.reach_paused else R.string.reach_partly,
                    R.string.reach_power,
                    end = true,
                )
            visible == 0 -> Say(R.string.aligned_title, R.string.reach_wait, end = true)
            else -> Say(R.string.reach, R.string.reach_more, end = true)
        }
}

/** Null starts the timer of [preparingWords]. Any other message removes it. */
internal fun immediateWords(
    s: Say?,
    lost: Boolean,
    awaitingPose: Boolean,
    failure: PoseFailure? = null,
): Say? {
    // The first pose of a new Stage can be late even if tracking never stopped.
    if (awaitingPose && (lost || s == null || s.title == R.string.lost))
        return null
    if (lost || failure == PoseFailure.REPEATED) {
        // Between two looks the user can finish, but a large button must not cover the view.
        val looks = s != null && (s.enough || s.waits)
        return trackingWords(failure).copy(end = s?.end == true && !looks, enough = looks)
    }
    // Streaming can take over Full Space. Leave the guide before switching apps.
    if (s?.end == true && s.more == R.string.locked_text) return s.copy(more = R.string.finish_open)
    if (s?.end == true && s.more == R.string.found_steamvr)
        return s.copy(more = R.string.finish_stream)
    if (s != null && (s.title != R.string.wait || s.more == R.string.stage_wait)) return s
    return null
}

/** [awaitingPose]: the headset has not told yet where it is. Otherwise the cameras start. */
internal fun preparingWords(s: Say?, awaitingPose: Boolean, slow: Boolean) =
    Say(
        R.string.wait,
        when {
            awaitingPose -> if (slow) R.string.wait_pose else R.string.wait_tracking
            slow -> R.string.wait_late
            s == null -> null
            else -> R.string.wait_more
        },
        end = s?.end == true,
    )

/**
 * Joins the signs of each phrase of Chinese that fits in a line of [wide] signs. A longer phrase
 * can end between two of its [words].
 */
internal fun inPhrases(text: String, wide: Int, words: (String) -> List<String>): String {
    fun width(s: String) = s.sumOf { if (it.code < 0x2E80) .55 else 1.0 }
    if (width(text) <= wide) return text
    return text.split(Regex("(?<=[，。！？；：\n])")).joinToString("") { phrase ->
        val whole = if (width(phrase) > wide) words(phrase) else listOf(phrase)
        whole
            .joinToString("") {
                it.replace(Regex("(?<=[\u2E80-\uFFEF])(?=[\u2E80-\uFFEF])"), "\u2060")
            }
            // The dictionary of the system does not know these words.
            .replace(Regex("基站|串流|头显|手柄|追踪器|下一座|下一個|基地台|頭戴式裝置|控制器|追蹤器|應用程式|“[^”]{1,16}”|「[^」]{1,16}」")) {
                it.value.replace("\u2060", "").toList().joinToString("\u2060")
            }
            // The small word that ends a description belongs to what is before it.
            .replace(Regex("(?<=[\u2E80-\uFFEF])的"), "\u2060的")
            // A number stays with what it counts.
            .replace(Regex("(?<=[0-9]) (?=[\u2E80-\uFFEF])"), "\u00a0")
    }
}

/** Each sentence begins a line of its own: in the middle of a card its first word would get lost. */
internal fun inSentences(text: String) =
    text.replace(Regex("(?<=[。！？])(?=[^\n])|(?<=[.!?])\\s+(?=\\S)"), "\n")

/** One sentence alone ends without a full stop, like a title. Two or more keep theirs. */
internal fun single(text: String): String {
    if (!text.endsWith('.') && !text.endsWith('。')) return text
    val rest = text.dropLast(1)
    return if (Regex("[。！？]|[.!?]\\s").containsMatchIn(rest)) text else rest
}
