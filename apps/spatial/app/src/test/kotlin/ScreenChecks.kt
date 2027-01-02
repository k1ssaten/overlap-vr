package io.github.haor.overlap

import io.github.haor.overlap.core.Advice
import io.github.haor.overlap.core.Advice.Action
import io.github.haor.overlap.core.Aim
import io.github.haor.overlap.core.Cue
import io.github.haor.overlap.core.Guide
import io.github.haor.overlap.core.Hint
import io.github.haor.overlap.core.ImageSize
import io.github.haor.overlap.core.Live
import io.github.haor.overlap.core.Rig
import io.github.haor.overlap.core.Measured
import io.github.haor.overlap.core.Listed
import io.github.haor.overlap.core.Layout
import io.github.haor.overlap.core.Known
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Progress
import io.github.haor.overlap.core.Reach
import io.github.haor.overlap.core.ReadingTime
import io.github.haor.overlap.core.Shape
import io.github.haor.overlap.core.Spotted
import io.github.haor.overlap.core.Step
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.UpdateProblem
import io.github.haor.overlap.core.Way
import io.github.haor.overlap.core.add
import io.github.haor.overlap.core.mm
import io.github.haor.overlap.core.mul
import io.github.haor.overlap.core.mv
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.rot
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.tv
import io.github.haor.overlap.core.vec
import io.github.haor.overlap.R.string as S
import io.github.haor.overlap.WindowAction.*
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

/** Each page of the window that a check has seen. */
private val pages = mutableSetOf<WindowPage>()

/** Plain JVM entry point. The only app resources needed here are the names in R.jar. */
fun main() {
    installTimeouts()
    updateResults()
    updateOrderChecks()
    cameraTurnChecks()
    poseRetries()
    prompts()
    reading()
    ringWords()
    connection()
    bothEnds()
    resuming()
    counts()
    results()
    window()
    placement()
    finishBar()
    steadyPage()
    roomPicture()
    clearHeadset()
    liftedRoom()
    targetRange()
    lensRevision()
    returningLight()
    titles()
    centred()
    sides()
    stationMarks()
    turning()
    steadyCount()
    leading()
    ringLook()
    lineChecks()
    println("Screen checks passed")
}

private fun expect(actual: Any?, expected: Any?) {
    check(actual == expected) { "Expected $expected, got $actual" }
}

/** The main thread can receive another start or a stop while a retry is queued. */
private fun poseRetries() {
    var starts = 0
    val queue = ArrayDeque<Pair<Long, Runnable>>()
    val reader = PoseRetry({ starts++ }) { ms, work -> queue.addLast(ms to work) }
    reader.start()
    reader.start()
    check(starts == 1 && queue.isEmpty())
    reader.ended()
    reader.start()
    check(starts == 1 && reader.failure == PoseFailure.RETRYING)
    expect(immediateWords(null, true, false, reader.failure), Say(S.wait, S.wait_tracking))
    var delay = 0L
    repeat(10) {
        val (ms, retry) = queue.removeFirst()
        check(ms in 1..30_000L && ms >= delay && queue.isEmpty())
        delay = ms
        retry.run()
        check(starts == it + 2)
        reader.ended()
        check(reader.failure == PoseFailure.REPEATED)
    }
    expect(immediateWords(null, true, false, reader.failure), Say(S.lost))
    queue.removeFirst().second.run()
    reader.received()
    check(reader.failure == null)
    expect(immediateWords(null, true, false, reader.failure), Say(S.lost, S.lost_more))
    reader.ended(reconnecting = true)
    reader.start()
    check(queue.isEmpty() && starts == 12) { "Android owns the reconnect" }
    reader.received()
    reader.ended()
    val (ms, stale) = queue.removeFirst()
    check(ms == 1000L && reader.failure == PoseFailure.RETRYING)
    reader.stop()
    stale.run()
    check(starts == 12 && reader.failure == null)
    reader.start()
    check(starts == 13)
}

private fun installTimeouts() {
    val waiting = InstallWait(0)
    expect(waiting.decide(29999) { error("queried too soon") }, InstallWait.Decision.WAIT)
    expect(waiting.decide(500, measure = true) { true }, InstallWait.Decision.ABANDON)
    expect(waiting.decide(30000) { false }, InstallWait.Decision.ABANDON)
    expect(waiting.decide(30000) { null }, InstallWait.Decision.RELEASE)
    val confirm = InstallWait(0)
    confirm.presented(1000)
    confirm.focus(1200, true)
    expect(confirm.decide(32000) { false }, InstallWait.Decision.WAIT)
    confirm.focus(34000, false)
    confirm.focus(36000, true)
    expect(confirm.decide(39999) { false }, InstallWait.Decision.WAIT)
    expect(confirm.decide(39999, measure = true) { false }, InstallWait.Decision.ABANDON)
    expect(confirm.decide(40000) { true }, InstallWait.Decision.WAIT)
    expect(confirm.decide(40000, measure = true) { true }, InstallWait.Decision.WAIT)
    expect(confirm.decide(40000) { false }, InstallWait.Decision.ABANDON)
    confirm.focus(41000, false)
    expect(confirm.decide(42000) { false }, InstallWait.Decision.WAIT)
    expect(confirm.decide(181000) { false }, InstallWait.Decision.ABANDON)
    expect(confirm.decide(181000) { true }, InstallWait.Decision.WAIT)
    expect(confirm.decide(481000) { true }, InstallWait.Decision.RELEASE)
}

private fun updateResults() {
    val prompt = AppUpdate("1.2.3", AppUpdate.Stage.PERMISSION)
    expect(prompt.afterSettings(true), prompt.copy(stage = AppUpdate.Stage.CHECKING))
    expect(prompt.afterSettings(false), prompt)
    expect(
        updateResult(prompt.version, UpdateProblem.CANCELLED),
        prompt.copy(stage = AppUpdate.Stage.READY),
    )
    expect(updateResult(prompt.version, UpdateProblem.SPACE).failure, AppUpdate.Failure.SPACE)
    // Each failure tells its own reason.
    for (failure in AppUpdate.Failure.entries) {
        val words = prompt.copy(stage = AppUpdate.Stage.FAILED, failure = failure).words()
        check(words.more != null) { "$failure has no reason" }
    }
    val loading = AppUpdate("1.2.3", AppUpdate.Stage.DOWNLOADING)
    expect(loading.part, 0f)
    expect(loading.copy(done = 25, total = 100).part, .25f)
    expect(prompt.part, null)
    updateSheet(prompt)
}

private fun updateSheet(prompt: AppUpdate) {
    expect(sheetOpen(true, null), false)
    for (stage in AppUpdate.Stage.entries) {
        val update = prompt.copy(stage = stage)
        // Nobody is held in the sheet, and at most one button is the way on.
        val all = update.actions()
        val out = setOf(WindowAction.LATER_UPDATE, WindowAction.HIDE_UPDATE, WindowAction.STOP_UPDATE)
        expect(all.count { it in out }, 1)
        expect(all.count { it.urgent }, if (update.part != null || stage == AppUpdate.Stage.CONFIRMING) 0 else 1)
        // Only the question for the permission opens it without a press.
        expect(sheetOpen(false, update), stage == AppUpdate.Stage.PERMISSION)
        expect(sheetOpen(true, update), true)
    }
}

private fun prompts() {
    val shape = Shape("box", DoubleArray(0))
    val glimpse = Target(Move.NONE, .0, false)
    val partial = Target(Move.NONE, .5, true, shape)
    val full = Target(Move.NONE, 1.0, true, shape)
    val both = listOf(full, full)
    fun cue(
        step: Step,
        targets: List<Target> = emptyList(),
        way: Way = Way.AHEAD,
        hint: Hint = Hint.NONE,
    ) = Cue(step, targets, way, null, hint)
    val find = cue(Step.FIND)
    val hold = cue(Step.HOLD, listOf(glimpse))
    val sweep = cue(Step.HOLD, listOf(partial))
    expect(cueWords(find), Say(S.find, S.find_more))
    expect(cueWords(cue(Step.FIND, hint = Hint.FAR)), Say(S.find_far, S.find_far_more))
    expect(cueWords(hold), Say(S.hold))
    expect(cueWords(hold, aiming = 2.99), Say(S.hold))
    expect(cueWords(hold, aiming = 3.0), Say(S.hold, S.aim_box))
    expect(cueWords(sweep), Say(S.move_sideways))
    expect(cueWords(cue(Step.HOLD, listOf(full))), Say(S.measured, S.measured_more))
    expect(cueWords(cue(Step.HOLD, both)), Say(S.checking, S.checking_more))
    expect(cueWords(cue(Step.OTHER, both), listed = 2), Say(S.checking, S.checking_more))
    expect(cueWords(cue(Step.OTHER, both), listed = 3), Say(S.other_ahead, S.other_more))
    expect(cueWords(cue(Step.HOLD, hint = Hint.FAR)), Say(S.unsure, S.unsure_more))
    // Either side will do. The ring waits for the user here, and there for a better place.
    for ((ends, late) in
        listOf(
            (.0 to .0) to Say(S.move_sideways, S.move_body),
            (-.24 to .0) to Say(S.move_sideways, S.move_body),
            (-.15 to .15) to Say(S.unsure, S.unsure_more),
        )) {
        val reach = Reach(vec(1.0, .0, .0), .0, ends.first, ends.second, .3)
        val moving = listOf(Target(Move.NONE, .5, true, shape, reach))
        expect(cueWords(cue(Step.HOLD, moving)), Say(S.move_sideways))
        expect(cueWords(cue(Step.HOLD, moving, hint = Hint.FAR)), late)
    }
    // The outline fills before anything moves.
    val filling = Target(Move.NONE, .2, true, shape, outline = .5)
    expect(cueWords(cue(Step.HOLD, listOf(filling))), Say(S.hold))
    val lean = inPhrases("看着基站，身体缓慢侧移", 10, ::listOf)
    expect(lean.replace("\u2060", ""), "看着基站，身体缓慢侧移")
    expect(lean.split("，")[1].count { it == '\u2060' }, 5)
    expect(inPhrases("看着基站", 10, ::listOf), "看着基站")
    val pause = inPhrases("允许后台运行可继续向电脑发送位置。否则切换应用约 30 秒后，可能暂停发送。", 17, ::listOf)
    expect("30\u00a0秒" in pause, true)
    // A phrase that is longer than the line ends between two words.
    val long = inPhrases("请确认串流连接的头显", 5) { listOf("请", "确认", "串", "流", "连接", "的", "头显") }
    expect(long.replace("\u2060", "|"), "请确|认串|流连|接|的头|显")
    expect(inSentences("位置粗略。请看一眼。"), "位置粗略。\n请看一眼。")
    expect(inSentences("Measured. Keep Overlap 0.11 open."), "Measured.\nKeep Overlap 0.11 open.")
    expect(single("固定基站后，请重新测量。"), "固定基站后，请重新测量")
    expect(single("先退出串流。基站在高处。"), "先退出串流。基站在高处。")
    expect(single("Turn on the light. Look again."), "Turn on the light. Look again.")
    expect(single("Open Overlap on the PC."), "Open Overlap on the PC")
    expect(
        cueWords(cue(Step.HOLD, listOf(glimpse), hint = Hint.UNSURE), aiming = 4.0),
        Say(S.unsure, S.unsure_more),
    )
    expect(cueWords(cue(Step.HOLD, both, hint = Hint.UNSURE)), Say(S.apart, S.unsure_more))
    val unlike = cue(Step.RETRY, both, hint = Hint.UNSURE)
    expect(stoppedWords(unlike, true), Say(S.apart, S.stopped_apart))
    // Without a list from the SteamVR that runs now there is nothing to check in it.
    expect(stoppedWords(unlike, false), Say(S.window_resume, S.stopped_short))
    expect(
        stoppedWords(cue(Step.RETRY, hint = Hint.FAR), true),
        Say(S.window_resume, S.stopped_far),
    )
    expect(cueWords(cue(Step.MORE, both + partial)), Say(S.locked, S.locked_more, 2, end = true))
    expect(
        cueWords(cue(Step.MORE, both + partial), listed = 4),
        Say(S.locked_of, S.locked_more, 2, 4, end = true),
    )
    expect(cueWords(cue(Step.DONE, both)), Say(S.found_title, S.done_measured))
    expect(
        stoppedWords(cue(Step.RETRY, hint = Hint.CAMERA), true),
        Say(S.camera_model, S.camera_model_more),
    )
    expect(
        stoppedWords(cue(Step.RETRY, hint = Hint.PARALLAX), true),
        Say(S.window_resume, S.camera_weak),
    )
    expect(keepPictures(cue(Step.RETRY, both, hint = Hint.PARALLAX)), false)
    expect(keepPictures(cue(Step.OTHER, both)), true)
    expect(keepPictures(cue(Step.RETRY, listOf(partial), hint = Hint.FAR)), true)
    expect(keepPictures(cue(Step.RETRY, both, hint = Hint.UNSURE)), false)
    expect(awaitingCorrection(cue(Step.RETRY, both, hint = Hint.UNSURE)), 2)
    expect(awaitingCorrection(cue(Step.RETRY, both, hint = Hint.PARALLAX)), 0)
    expect(awaitingCorrection(cue(Step.RETRY, both, hint = Hint.CAMERA)), 0)
    expect(keepPictures(cue(Step.DONE, both)), false)
    expect(keepPictures(cue(Step.RETRY, hint = Hint.CAMERA)), false)
    val walk = cue(Step.WALK)
    expect(cueWords(walk, true), Say(S.walk_left, S.walk_more))
    expect(cueWords(walk, false), Say(S.walk_right, S.walk_more))
    expect(cueWords(walk, null), Say(S.walk_face, S.walk_more))
    for (way in Way.entries) {
        val (back, other) =
            when (way) {
                Way.AHEAD -> null to S.other_ahead
                Way.LEFT -> S.back_left to S.other_left
                Way.RIGHT -> S.back_right to S.other_right
                Way.BEHIND -> S.back_behind to S.other_behind
                Way.UP -> S.back_up to S.other_up
                Way.DOWN -> S.back_down to S.other_down
            }
        if (back != null) expect(cueWords(cue(Step.HOLD, listOf(partial), way)), Say(S.back, back))
        expect(cueWords(cue(Step.OTHER, way = way)), Say(other, S.other_more))
        expect(cueWords(cue(Step.OTHER, way = way, hint = Hint.FAR)), Say(other, S.other_late))
    }
    for (action in Action.entries) {
        val (title, more) =
            when (action) {
                Action.FIND -> S.advice_find to null
                Action.CENTER -> S.advice_center to null
                Action.CHECK_LIST -> S.advice_list to S.unsure_more
                Action.LEAN -> S.advice_lean to null
                Action.NEAR -> S.advice_near to S.advice_near_more
                Action.MIDDLE -> S.advice_middle to S.advice_middle_more
                Action.SIT -> S.advice_sit to null
            }
        expect(
            cueWords(sweep, advice = Advice(action), aiming = 4.0),
            Say(title, more, advice = action),
        )
    }
    // The same words for any number of stations.
    for (listed in listOf(null, 2, 3, 4))
        expect(
            cueWords(hold, listed = listed, advice = Advice(Action.MIDDLE)),
            Say(S.advice_middle, S.advice_middle_more, advice = Action.MIDDLE),
        )
    expect(cueWords(find, advice = Advice(Action.FIND)), Say(S.find, S.find_more))
    expect(cueWords(hold, advice = Advice(Action.FIND), aiming = .0), Say(S.hold))
    expect(
        cueWords(cue(Step.FIND, listOf(glimpse)), advice = Advice(Action.FIND)),
        Say(S.hold),
    )
    expect(cueWords(hold, advice = Advice(Action.NEAR, atWall = true)), Say(S.move_sideways))
}

private fun reading() {
    val sweep = Say(S.move_sideways)
    val other = Say(S.other_right, S.other_more)
    val hold = Say(S.hold)
    for (stage in listOf(false, true)) {
        val timer = ReadingTime<Say>()
        fun show(time: Double, s: Say, step: Step = Step.HOLD, led: Boolean = false) =
            timer.caption(time, s, step, stage, false, led)
        expect(show(.0, sweep), sweep)
        expect(show(1.19, hold), sweep)
        expect(show(1.2, other, Step.OTHER), if (stage) Say(S.other_more, S.look_light) else other)
        timer.clear()
        expect(show(2.0, sweep), sweep)
        expect(show(2.09, other, Step.OTHER), if (stage) Say(S.other_more, S.look_light) else other)
        // The points of light lead to a place that is known already.
        timer.clear()
        expect(show(2.5, other, Step.OTHER, true), if (stage) Say(S.other_more, S.back_light) else other)
        timer.clear()
        expect(show(3.0, hold), hold)
        expect(show(3.2, sweep), hold)
        expect(show(3.25, sweep), if (stage) sweep else hold)
        val done = Say(S.found_title, S.done_measured)
        expect(show(3.3, done, Step.DONE), done)
    }
}

/** The words beside the ring. Without one, nobody is told to use it. */
private fun ringWords() {
    fun shown(ring: Boolean, next: Say, step: Step) = ReadingTime<Say>().caption(.0, next, step, stage = true, checkingDistance = false, led = true, ring = ring)
    val find = Say(S.find, S.find_more)
    expect(shown(true, find, Step.FIND), Say(S.find, S.aim_ring))
    expect(shown(false, find, Step.FIND), find)
    expect(shown(true, Say(S.other_right, S.other_more), Step.OTHER), Say(S.other_more, S.aim_ring))
    // The thing is in the ring: nothing is left to center.
    val center = Say(S.hold, S.aim_box)
    expect(shown(true, center, Step.HOLD), Say(S.hold))
    expect(shown(false, center, Step.HOLD), center)
    // The ring has a station: nobody is told any more to look at one. The words of the outline come with the ticks.
    for (words in listOf(Say(S.find, S.aim_ring), Say(S.other_more, S.aim_ring))) {
        fun told(ring: Aim.State?, old: Say?) = !words.heard(ring, old).heard
        val before = listOf(null, Aim.State.FREE, Aim.State.HOLDING, Aim.State.CHECKING, Aim.State.LET_GO)
        for (state in before) check(told(state, words)) { "the text goes before there is a station: $state" }
        val heard = words.heard(Aim.State.ACCEPTED, words)
        expect(heard, words.copy(heard = true))
        // A second look at the same thing does not bring it back. The next search does.
        check(!told(Aim.State.CHECKING, heard) && told(Aim.State.FREE, heard) && told(Aim.State.LET_GO, heard))
        check(told(Aim.State.CHECKING, Say(S.move_sideways)))
    }
    check(!Say(S.move_sideways, S.move_body).heard(Aim.State.ACCEPTED, null).heard) { "another text goes out of view" }
    // The search has taken long when the ring lets go of a thing. That comes later, or it looks like the answer.
    for (step in listOf(Step.FIND, Step.OTHER)) {
        val late = Cue(step, emptyList(), Way.AHEAD, null, Hint.FAR)
        expect(late.afterRelease(.0).hint, Hint.NONE)
        expect(late.afterRelease(2.9).hint, Hint.NONE)
        check(late.afterRelease(3.0) === late && late.afterRelease(Double.NaN) === late)
    }
    expect(cueWords(Cue(Step.FIND, emptyList(), Way.AHEAD, null, Hint.FAR).afterRelease(1.0)), find)
    // Other hints and other steps answer what the user does. They come at once.
    for (cue in listOf(Cue(Step.HOLD, emptyList(), Way.AHEAD, null, Hint.FAR), Cue(Step.FIND, emptyList(), Way.AHEAD, null, Hint.UNSURE)))
        check(cue.afterRelease(.5) === cue)
}

private fun connection() {
    expect(waitingFor(null), S.locked_first)
    expect(waitingFor(null, paired = true), S.locked_text)
    for ((status, body) in
        listOf(
            "update_pc" to S.update_pc,
            "update_headset" to S.update_headset,
            "aligned" to S.aligned_text,
            "turn" to S.found_turn,
            "rough" to S.different,
            "joining" to S.joining,
            "looking" to S.joining,
            "holding" to S.holding,
            "asleep" to S.relook,
            "relook" to S.relook,
            "look" to S.see_pc,
            "station_wait" to S.wait_stations_more,
            "slept" to S.relook,
            "moved" to S.moved_text,
            "which" to S.which_more,
            "step_farther" to S.step_farther,
            "carry_device" to S.carry_device,
            "second" to S.wait_second,
            "early" to S.early_text,
            "glance" to S.glance_text,
            "remeasure" to S.remeasure_text,
            "no_stations" to S.no_stations_text,
            "no_head" to S.found_steamvr,
            "no_steamvr" to S.found_steamvr,
            "" to S.see_pc,
        )) expect(waitingFor(status), body)
}

/** A cancelled measurement changes one button and nothing else. */
private fun resuming() {
    for (status in listOf("aligned", "no_steamvr", "joining")) {
        val page = WindowState(status = status, found = true, interrupted = true).page()
        expect(page.withResume(true), page.copy(more = RESUME))
        expect(page.withResume(false), page)
    }
    // A page that asks for a new measurement has the button for one.
    for (state in listOf(WindowState(status = "moved"), WindowState(status = "remeasure"), WindowState(status = "look", compare = "failed"))) {
        val page = state.copy(found = true, interrupted = true).page()
        check(AGAIN in listOf(page.main, page.more)) { "$state has $page" }
        expect(page.withResume(true), page)
    }
    val one = WindowState(status = "no_stations", stations = 1, interrupted = true).page()
    expect(listOf(one.main, one.more), listOf(RESUME, AGAIN))
}

/** What the page asks for, in the words of the table that the PC has too. */
private fun asked(p: WindowPage): String =
    when {
        p.title == S.aligned_title -> "ok"
        p.title == S.which -> "walk"
        p.title == S.window_turn -> "turn"
        p.title == S.old_pc || p.title == S.old_app -> "update"
        p.main == START -> "measure"
        p.main == AGAIN || p.text == S.moved_text || p.text == S.remeasure_text -> "again"
        p.text == S.see_pc -> "pc"
        p.title == S.window_stream || p.text in setOf(S.window_stream_only, S.different) -> "stream"
        p.text in setOf(S.window_around, S.window_recall_none, S.window_recall_seen, S.relook, S.glance_text, S.compare_long) -> "look"
        p.text == S.no_stations_text || p.text == S.one_station_text -> "power"
        p.text == S.early_text -> "waist"
        p.title == S.window_check_pc -> "pc"
        else -> "wait"
    }

/**
 * Each state of the PC against ../pages.txt. The PC once told the user to wait while the headset
 * asked for another measurement.
 */
private fun bothEnds() {
    val table = File("../pages.txt").takeIf { it.exists() } ?: return
    val lines = table.readLines().filter { it.isNotBlank() && !it.startsWith("#") }
    check(lines.size > 30)
    for (line in lines) {
        val (say, flags, _, kind) = line.trim().split(Regex(" +"))
        val on = flags.split("+")
        val measured = "measured" in on
        val state =
            WindowState(
                status = if ("checking" in on) "joining" else say,
                found = measured && say !in setOf("look", "no_steamvr", "no_head"),
                locked = if ("short" in on) 4 else if (measured) 2 else 0,
                stations =
                    when {
                        "one" in on -> 1
                        say == "no_stations" -> 0
                        else -> 2
                    },
                byMap = "map" in on,
                compare =
                    listOf("checking" to "busy", "failed" to "failed", "again" to "again")
                        .firstOrNull { it.first in on }
                        ?.second
                        .orEmpty()
                        .let {
                            if ("weak" !in on) it
                            else if (it == "again") "accuracy_again" else "accuracy"
                        },
                slow = "slow" in on,
                waking = "waking" in on,
                // The guide is open then.
                guide = Say(S.hold).takeIf { say == "looking" },
            )
        val page = state.page()
        pages += page
        check(asked(page) == kind) { "$say $flags asks for ${asked(page)}, not $kind: $page" }
        // A blue button must be of use now. Nobody presses it to wait.
        check(kind != "wait" || page.main == null) { "$say $flags: a button on a page that waits" }
    }
}

/** The number on the card, the ticks at the stations and the words tell the same thing. */
private fun counts() {
    val shape = Shape("box", DoubleArray(0))
    fun at(x: Double) = Move(Move.NONE.r, vec(x, 2.0, -2.0))
    fun mark(x: Double, part: Double) = Target(at(x), part, true, shape)
    val pair = listOf(mark(-2.0, 1.0), mark(2.0, 1.0))
    val begun = pair + mark(.0, .5)
    expect(countOf(emptyList(), 2), Count(0, 2, true))
    expect(countOf(listOf(mark(.0, .5)), 2), Count(0, 2, true))
    expect(countOf(pair, 4), Count(2, 4, true))
    expect(countOf(begun, 3), Count(2, 3, true))
    // Nobody knows how many there are before SteamVR has told it: only what is seen counts.
    expect(countOf(emptyList(), null), Count(0, 0))
    expect(countOf(listOf(mark(.0, .5)), null), Count(0, 1))
    expect(countOf(pair.take(1), null), Count(1, 1))
    expect(countOf(pair, null), Count(2, 2))
    // A new outline must not displace an earlier one from the saved measurement.
    val guide = Guide(null)
    val all = List(16) { at(it - 8.0) }
    for (n in 2..all.size) {
        val seen = all.take(n).map { Spotted(it.p, 8.0, .4, n.toDouble(), it, shape, full = true) }
        val p = Progress(Live.Phase.LOOKING, seen, emptyList(), false)
        val cue = guide.next(n.toDouble(), Move.NONE, p)
        check(cue.canFinish)
        expect(countOf(cue.targets, null), Count(n, n))
        expect(cue.finishedPlaces().map { it.at }.toSet(), all.take(n).toSet())
        expect(lockedWords(n, S.found_steamvr), Say(S.saved_title, S.found_steamvr, n, end = true))
    }
    Numbers.clear()
    val again =
        Cue(
            Step.HOLD,
            listOf(Target(at(.0), .0, false)) + pair,
            Way.AHEAD,
            null,
            Hint.NONE,
            canFinish = true,
        )
    expect(countOf(again.targets, null), Count(2, 2))
    // The second one has just been kept. The words of its look must not become a page with a large button.
    val sweep = Say(S.move_sideways)
    expect(finishedWords(keptWords(sweep), SweepStorage.SAVED, 2), sweep.copy(enough = true))
    val ready = finishedWords(cueWords(again), SweepStorage.SAVED, 2)
    expect(ready, Say(S.hold, end = true))
    expect(WindowState(guide = ready).page().main, FINISH)
    expect(countOf(begun + mark(4.0, .4), null), Count(2, 4))
    expect(countOf(begun, null), Count(2, 3))
    expect(countOf(begun.map { mark(it.at.p[0], 1.0) }, null), Count(3, 3))
    // Then no title tells a total, also while the next one has begun.
    expect(GuideResult(false, "", true, true, countOf(begun, null)).done().title, S.locked)

    val cue =
        Cue(
            Step.DONE,
            listOf(mark(-2.0, 1.0), mark(.0, 1.0), mark(2.0, .92)),
            Way.AHEAD,
            null,
            Hint.NONE,
        )
    // Finish is there with two of three, and the title does not claim the third one.
    val some = Count(2, 3, true)
    expect(
        finishWords(false, some),
        Say(S.locked_of, S.locked_more, 2, 3, end = true, offer = true),
    )
    expect(finishWords(true, some), Say(S.aligned_title, S.locked_more, end = true, offer = true))
    expect(
        GuideResult(false, "", true, true, some).done(),
        Say(S.locked_of, S.see_pc, 2, 3, end = true),
    )
    expect(GuideResult(true, "aligned", true, true, some).done().title, S.aligned_title)

    // One more station is a wish of the user. The guide itself is done.
    val third = onward(cue, Move.NONE)!!
    expect(third.targets.first().at === cue.targets.last().at, true)
    expect(third.targets.size, 3)
    expect(third.step to third.way, Step.OTHER to Way.RIGHT)
    expect(onward(cue, Move(Move.NONE.r, vec(2.0, 2.0, .0)))!!.step, Step.HOLD)
    expect(cueWords(third, listed = 3), Say(S.other_right, S.other_more))
    expect(onward(Cue(Step.DONE, pair, Way.AHEAD, null, Hint.NONE), Move.NONE), null)
}

private fun targetRange() {
    // The Stage origin can be far away. Only distances from the head matter.
    val head = Move(Move.NONE.r, vec(70.0, 1.6, -30.0))
    val shape = Shape("box", DoubleArray(0))
    fun station(x: Double, part: Double) =
        Target(Move(head.r, head.at(vec(x, .5, -1.0))), part, true, shape)
    val done = station(.0, 1.0)
    val distant = station(40.0, .2)
    val real = station(9.0, .2)
    val measured = Picture(head, listOf(done, distant, real), joined = true)
    check(measured.targets == listOf(done, real)) { "The light would join an out-of-range station" }

    val next = Cue(Step.OTHER, listOf(distant, done), Way.RIGHT, null, Hint.NONE)
    val search = next.forDisplay(head)
    expect(search.targets, listOf(done))
    expect(search.way, Way.AHEAD)
    expect(searching(search), Search.LOOK)
    expect(cueWords(search, showCount = true), Say(S.other_more, S.locked, 1))
    val alone = Cue(Step.HOLD, listOf(distant), Way.LEFT, null, Hint.NONE).forDisplay(head)
    expect(alone.step, Step.FIND)
    expect(searching(alone), Search.LOOK)
    expect(cueWords(alone), Say(S.find, S.find_more))

    // A measured station behind the user can be well outside the view.
    val behind = Target(Move(head.r, head.at(vec(1.0, .5, 2.0))), .0, true, shape)
    val turn = Cue(Step.OTHER, listOf(behind, done), Way.BEHIND, null, Hint.NONE)
    check(turn.forDisplay(head) === turn && searching(turn) == Search.NONE)
}

private fun results() {
    val wait = Say(S.wait, S.wait_more)
    val lost = Say(S.lost, S.lost_more)
    expect(cameraWords(true, true, true), Say(S.broken, S.broken_more))
    expect(cameraWords(false, true, true), Say(S.camera_title, S.camera_text))
    expect(cameraWords(false, false, true), lost)
    expect(cameraWords(false, false, false), wait)
    // A late first pose is no lost one.
    expect(immediateWords(lost, true, true), null)
    expect(preparingWords(lost, true, false), Say(S.wait, S.wait_tracking))
    expect(preparingWords(lost, true, true), Say(S.wait, S.wait_pose))
    expect(immediateWords(wait, true, false), lost)
    expect(immediateWords(wait, false, false), null)
    expect(preparingWords(null, false, false), Say(S.wait))
    expect(preparingWords(wait, false, false), wait)
    expect(preparingWords(null, false, true), Say(S.wait, S.wait_late))
    for (body in listOf(S.locked_text, S.found_steamvr)) {
        val end = lockedWords(2, body)
        expect(end.title, S.saved_title)
        // Nobody may take off the headset before it is written, or if that has failed.
        expect(lockedWords(2, body, saved = null), Say(S.saving, S.saving_more, 2, end = true))
        val unsaved = lockedWords(2, body, saved = false)
        val next = if (body == S.found_steamvr) S.unsaved_more else S.unsaved_connect
        expect(unsaved, Say(S.unsaved, next, 2, end = true))
        expect(immediateWords(unsaved, false, false), unsaved)
        val first = if (body == S.found_steamvr) S.finish_stream else S.finish_open
        expect(immediateWords(end, false, false), end.copy(more = first))
    }
    val all = Count(2, 2, true)
    val aligned = GuideResult(true, "aligned", true, true, all)
    val which = GuideResult(false, "which", true, true, all)
    // An overlay can replace the caption, including before the first pose in a new Stage.
    val captions =
        listOf(null, wait, lost, Say.broken, Say(S.checking), which.done(), aligned.done())
    for (caption in captions) {
        val pair = finishedWords(caption, SweepStorage.SAVED, 2)
        for (missing in listOf(true, false)) for (awaiting in listOf(true, false)) {
            val shown = immediateWords(pair, missing, awaiting) ?: preparingWords(pair, awaiting, true)
            val page = WindowState(guide = shown, lost = missing).page()
            check(shown.end && page.main == FINISH && page.more != CANCEL)
        }
    }
    expect(preparingWords(wait.copy(end = true), false, false), wait.copy(end = true))
    val offline = GuideResult(false, "no_steamvr", true, true, all, saved = false).done()
    expect(offline, Say(S.unsaved, S.unsaved_more, 2, end = true))
    expect(
        finishedWords(lockedWords(3), SweepStorage.PREVIOUS, 2),
        Say(S.unsaved_now, S.previous_back, 2, end = true),
    )
    expect(finishWords(false, all), Say(S.found_title, end = true, offer = true))
    expect(finishWords(true, all), Say(S.aligned_title, end = true, offer = true))
    expect(aligned.done(), Say(S.aligned_title, S.aligned_text, end = true))
    expect(which.done(), Say(S.which, S.which_more, end = true))
    expect(
        GuideResult(false, "", false, false, all).done(),
        Say(S.saved_title, S.locked_first, 2, end = true),
    )
    expect(which.hands(false, true, 0, 2), Say(S.wait, S.stage_wait))
    expect(which.hands(true, true, 0, 2), Say(S.which, S.which_more, end = true))
    for ((status, body) in listOf("step_farther" to S.step_farther, "carry_device" to S.carry_device)) {
        val walking = GuideResult(false, status, true, true, all)
        expect(walking.done(), Say(S.which, body, end = true))
        expect(walking.hands(true, true, 0, 2), Say(S.which, body, end = true))
    }
    expect(
        GuideResult(false, "turn", true, true, all).hands(true, true, 0, 2),
        Say(S.found_title, S.found_turn, end = true),
    )
    expect(aligned.hands(true, false, 0, 2), Say(S.aligned_title, S.stage_wait, end = true))
    expect(aligned.hands(true, true, 1, 2), Say(S.reach_partly, S.reach_power, end = true))
    expect(aligned.hands(true, true, 0, 2), Say(S.reach_paused, S.reach_power, end = true))
    // The PC wakes the stations, so nobody has to look after their power yet.
    expect(GuideResult(false, "no_stations", true, true, all, waking = true).done(), wakingWords)
    expect(
        GuideResult(false, "no_stations", true, true, all).done(),
        Say(S.found_title, S.no_stations_text, end = true),
    )
    expect(aligned.hands(true, true, 0, 0), Say(S.aligned_title, S.reach_wait, end = true))
    expect(aligned.hands(true, true, 2, 2), Say(S.reach, S.reach_more, end = true))
}

private fun window() {
    val start = WindowState()
    val offline = start.copy(locked = 2)
    val synced = WindowState(status = "aligned", found = true)
    val opening = synced.copy(opening = true)
    val asking = opening.copy(asking = true)
    val blocked = synced.copy(staysAwake = false)
    val lost = blocked.copy(lost = true)
    val checking = synced.copy(checkFailed = true)
    val measuring = blocked.copy(guide = Say(S.hold))
    val refused = start.copy(refused = true)
    val stream = synced.copy(status = "no_steamvr")
    expect(
        stream.copy(saved = false, usingPrevious = true).page(),
        WindowPage(S.unsaved_now, S.window_stream_only, more = AGAIN, lead = S.previous_open),
    )
    fun page(
        state: WindowState,
        title: Int,
        text: Int?,
        main: WindowAction? = null,
        more: WindowAction? = null,
        number: Int? = null,
        first: Int? = null,
    ) {
        val actual = state.page()
        pages += actual
        // The next step stands under the good news.
        val steps = listOf(S.window_connect_more, S.window_reconnect_more)
        val lead = first ?: S.saved_lead.takeIf { title == S.window_stream || text in steps }
        check(actual == WindowPage(title, text, main, more, number, lead = lead)) {
            "$state gave $actual"
        }
    }
    page(asking, S.ask_title, S.ask_text, PAIR, DENY)
    // The card in the room goes on with the same words.
    page(opening, S.wait, null)
    page(checking, S.check_failed, S.check_failed_more, RETRY, CANCEL_CHECK)
    page(measuring, S.hold, null, more = CANCEL, number = 0)
    page(
        measuring.copy(inWindow = true),
        S.hold,
        null,
        more = CANCEL,
        number = 0,
        first = S.window_guide,
    )
    page(
        measuring.copy(guide = Say(S.locked, S.locked_more, 3, end = true)),
        S.locked,
        S.locked_more,
        FINISH,
        number = 3,
    )
    page(blocked, S.background_title, S.background_text, ALLOW_BACKGROUND, LATER)
    page(refused, S.window_camera, S.camera_text, SETTINGS)
    page(refused.copy(canAsk = true), S.window_camera, S.camera_images, ALLOW_CAMERA)
    // The first measurement can come before the update. Another one does not help.
    page(
        start.copy(status = "update_headset"),
        S.old_app,
        S.update_headset,
        more = START,
    )
    page(lost.copy(status = "update_pc"), S.old_pc, S.update_pc)
    // The tracking comes back by itself, and until then a measurement cannot begin.
    page(lost, S.lost, S.lost_more)
    page(lost.copy(poseFailure = PoseFailure.RETRYING), S.wait, S.wait_tracking)
    page(lost.copy(poseFailure = PoseFailure.REPEATED), S.lost, null)
    page(start.copy(status = "moved"), S.moved_title, S.moved_text, more = AGAIN)
    val one = start.copy(status = "no_stations", stations = 1)
    page(one, S.window_measure, null, START, first = S.one_station_lead)
    page(one.copy(waking = true), S.waking, S.compare_more)
    page(one.copy(locked = 2), S.one_station_title, S.one_station_text)
    page(
        synced.copy(status = "second", stations = 1),
        S.one_station_title,
        S.one_station_text,
    )
    page(one.copy(stations = 0), S.window_measure, null, START)
    page(
        synced.copy(status = "no_stations"),
        S.window_device,
        S.no_stations_text,
        more = AGAIN,
    )
    page(start.copy(interrupted = true), S.window_resume, S.window_interrupted, RESUME, AGAIN)
    page(start, S.window_measure, null, START)
    val updated = start.copy(systemUpdated = true)
    page(updated, S.window_measure, null, START, first = S.system_updated)
    page(updated.copy(newCamera = true), S.window_measure, S.camera_images, START, first = S.system_updated)
    check(updated.copy(locked = 2).page() == offline.page())
    val known = start.copy(remembered = true)
    for (status in listOf(null, "no_steamvr", "slept", "relook"))
        page(known.copy(status = status), S.window_restore, S.window_around, more = AGAIN)
    page(known.copy(around = true), S.window_restore, S.window_around, more = AGAIN)
    // What the cameras see changes one text, and nothing else of the page.
    page(known.copy(sight = "none"), S.window_restore, S.window_recall_none, more = AGAIN)
    page(known.copy(sight = "seen"), S.window_restore, S.window_recall_seen, more = AGAIN)
    page(known.copy(sight = "none", around = true), S.window_restore, S.window_around, more = AGAIN)
    page(known.copy(sight = "seen", around = true), S.window_restore, S.window_recall_seen, more = AGAIN)
    for (sight in listOf("", "none", "seen")) {
        val page = known.copy(sight = sight).page()
        expect(page.withResume(true), page)
        // Without the cameras, or with a room that is there, nobody looks for a station.
        page(start.copy(sight = sight), S.window_measure, null, START)
        page(synced.copy(sight = sight), S.aligned_title, S.keep_open, CHECK, AGAIN)
    }
    // Show the result before the background permission request.
    for (back in listOf(offline, synced, blocked)) page(
        back.copy(restored = true),
        S.restored,
        S.restored_more,
        more = AGAIN,
    )
    // It stays on the page with the next step, or somebody who looks away takes it for a lost
    // measurement.
    fun back(state: WindowState, text: Int) =
        expect(state.page(), WindowPage(S.restored, text, more = AGAIN, lead = S.restored_more))
    for (status in listOf("no_steamvr", "no_head")) {
        val back = synced.copy(status = status, recovered = true)
        back(back, S.window_stream_only)
        back(back.copy(restored = true), S.window_stream_only)
        back(back.copy(staysAwake = false, later = true), S.window_stream_only)
        check(back.copy(staysAwake = false, later = true).let { it.offerPower(it.page()) })
        page(back.copy(staysAwake = false, restored = true), S.restored, S.restored_more, more = AGAIN)
        page(back.copy(staysAwake = false), S.background_title, S.background_text, ALLOW_BACKGROUND, LATER)
        page(back.copy(lost = true), S.lost, S.lost_more)
    }
    back(offline.copy(recovered = true), S.window_connect_more)
    page(
        offline.copy(recovered = true, disconnected = true),
        S.window_reconnect,
        S.window_reconnect_more,
        more = AGAIN,
    )
    page(synced.copy(recovered = true), S.aligned_title, S.keep_open, CHECK, AGAIN)
    page(
        synced.copy(recovered = true, status = "moved"),
        S.moved_title,
        S.moved_text,
        more = AGAIN,
    )
    page(known.copy(interrupted = true), S.window_resume, S.window_interrupted, RESUME, AGAIN)
    page(known.copy(newCamera = true), S.window_measure, S.camera_images, START)
    page(known.copy(refused = true), S.window_camera, S.camera_text, SETTINGS)
    page(known.copy(lost = true), S.lost, S.lost_more)
    page(offline.copy(remembered = true), S.window_connect, S.window_connect_more, more = AGAIN)
    page(start.copy(newCamera = true), S.window_measure, S.camera_images, START)
    page(start.copy(status = "slept"), S.window_measure, null, AGAIN)
    page(offline, S.window_connect, S.window_connect_more, more = AGAIN)
    page(
        offline.copy(disconnected = true),
        S.window_reconnect,
        S.window_reconnect_more,
        more = AGAIN,
    )
    page(synced, S.aligned_title, S.keep_open, CHECK, AGAIN)
    page(synced.copy(hasRoom = false), S.aligned_title, S.keep_open, null, AGAIN)
    page(blocked.copy(hasRoom = false, later = true), S.aligned_title, S.keep_open, BACKGROUND, AGAIN)
    page(stream, S.window_stream, null, more = AGAIN)
    expect(stream.copy(saved = false).page().lead, S.unsaved_lead)
    page(stream.copy(status = "no_head"), S.window_stream, null, more = AGAIN)
    page(synced.copy(status = "turn"), S.window_turn, null, more = AGAIN)
    page(synced.copy(status = "which"), S.which, S.which_more, more = AGAIN)
    for (status in listOf("joining", "looking"))
        page(synced.copy(status = status), S.window_syncing, null, more = AGAIN)
    page(
        synced.copy(status = "second"),
        S.one_station_title,
        S.one_station_text,
        more = AGAIN,
    )
    page(synced.copy(status = "early"), S.wait_stations, S.early_text, more = AGAIN)
    page(synced.copy(status = "step_farther"), S.which, S.step_farther, more = AGAIN)
    page(synced.copy(status = "carry_device"), S.which, S.carry_device, more = AGAIN)
    page(synced.copy(status = "glance"), S.approximate, S.glance_text, more = AGAIN)
    page(synced.copy(status = "remeasure"), S.remeasure_title, S.remeasure_text, more = AGAIN)
    page(synced.copy(status = "relook"), S.window_restoring, S.relook, null, AGAIN)
    page(
        synced.copy(status = "relook", byMap = true),
        S.window_hold,
        S.hold_checks,
        more = AGAIN,
    )
    page(
        blocked.copy(status = "relook", later = true),
        S.window_restoring,
        S.relook,
        BACKGROUND,
        AGAIN,
    )
    // The PC still compares. Another measurement would only start the wait again.
    val busy = synced.copy(status = "joining", compare = "busy")
    page(busy, S.compare, S.compare_more, more = AGAIN)
    page(busy.copy(slow = true), S.compare, S.compare_long, more = AGAIN)
    val look = synced.copy(status = "look")
    page(look.copy(compare = "failed"), S.apart, S.again_text, AGAIN)
    page(look.copy(compare = "accuracy"), S.imprecise, S.imprecise_text, AGAIN)
    page(look.copy(compare = "accuracy_again"), S.imprecise, S.see_pc, more = AGAIN)
    page(look.copy(compare = "again"), S.apart, S.see_pc, more = AGAIN)
    // An old result says nothing about what is on now.
    page(synced.copy(compare = "failed"), S.aligned_title, S.keep_open, CHECK, AGAIN)
    page(stream.copy(compare = "again"), S.window_stream, null, more = AGAIN)
    page(
        synced.copy(status = "station_wait"),
        S.wait_stations,
        S.wait_stations_more,
        more = AGAIN,
    )
    page(synced.copy(status = "slept"), S.window_restoring, S.window_around, more = AGAIN)
    page(synced.copy(status = "slept", sight = "none"), S.window_restoring, S.window_recall_none, more = AGAIN)
    page(synced.copy(status = "holding"), S.window_hold, S.holding, more = AGAIN)
    page(synced.copy(status = "rough"), S.wrong_headset, S.different)
    page(synced.copy(status = ""), S.window_check_pc, S.see_pc)
    page(synced.copy(status = "old_driver"), S.check_driver, S.see_pc)
    for (status in listOf("other", "conflict"))
        page(synced.copy(status = status), S.sync_paused, S.see_pc)
    page(synced.copy(status = "asleep"), S.window_restoring, S.window_around, more = AGAIN)
    check(!asking.settings && !opening.settings && !measuring.settings && synced.settings)
    val tired = blocked.copy(later = true)
    fun offers(status: String) = tired.copy(status = status).let { it.offerPower(it.page()) }
    check(offers("aligned") && offers("no_head") && !offers("joining"))
    // One blue button at most, and none where the next step is somewhere else.
    check(offline.page().main == null && start.page().main!!.urgent && asking.page().main!!.urgent)
    expect(measuring.stationMark(2, 2), Mark.Busy to S.window_measuring)
    expect(synced.stationMark(2, 2), Mark.Ready to S.window_measured)
    expect(
        synced.copy(status = "moved").stationMark(2, 2),
        Mark.Attention to S.window_moved,
    )
    expect(start.copy(interrupted = true).stationMark(0, 1), Mark.Busy to S.window_partial)
    expect(refused.stationMark(0, 0), Mark.Attention to S.window_unmeasured)
    expect(start.stationMark(0, 0), Mark.Waiting to S.window_unmeasured)
    expect(known.stationMark(0, 0), Mark.Busy to S.window_unrestored)
    expect(known.copy(newCamera = true).stationMark(0, 0), Mark.Waiting to S.window_unmeasured)
    expect(synced.copy(remembered = true).stationMark(2, 2), Mark.Ready to S.window_measured)
    expect(asking.linkMark(), Mark.Busy to S.window_ask)
    expect(start.linkMark(), Mark.Waiting to S.window_offline)
    expect(start.copy(disconnected = true).linkMark(), Mark.Attention to S.window_disconnected)
    expect(synced.linkMark(), Mark.Ready to S.window_connected)
    expect(start.steamMark(), Mark.Waiting to S.window_wait_pc)
    expect(synced.steamMark(), Mark.Ready to S.window_synced)
    expect(lost.steamMark(), Mark.Attention to S.window_unsynced)
    for ((status, mark) in
        listOf(
            "no_steamvr" to (Mark.Waiting to S.window_offline),
            "no_head" to (Mark.Waiting to S.window_no_head),
            "no_stations" to (Mark.Attention to S.window_no_stations),
            "holding" to (Mark.Attention to S.window_hold),
            "turn" to (Mark.Busy to S.window_running_sync),
            "look" to (Mark.Waiting to S.window_on),
            "rough" to (Mark.Attention to S.window_unsynced),
            "remeasure" to (Mark.Attention to S.window_unsynced),
            "" to (Mark.Waiting to S.window_unsynced),
        )) expect(synced.copy(status = status).steamMark(), mark)
}

private fun placement() {
    val head = Move.NONE
    // 26 by 11 degrees
    val card = CardSize.measured(741f, 254f, .001f)
    val plain = Picture(head, emptyList())
    fun place(
        p: Picture = plain,
        old: Placement = Placement(),
        dt: Double = .015,
    ) = placeCard(p, dt, Level(p.head), card, old, animate = true)
    fun station(x: Double, y: Double) =
        Target(Move(head.r, vec(x, y, -2.0)), .5, true, Shape("box", DoubleArray(0)))
    fun Placement.center() = checkNotNull(at).p
    val first = place()
    check(first.center().contentEquals(vec(.0, -.09 * 1.25, -1.25)))
    val down = place(Picture(head, emptyList(), Way.DOWN))
    check(down.center()[1] > 0)
    val hands = place(Picture(head, emptyList(), one = true, devices = emptyList()))
    check(hands.center()[1] > down.center()[1])
    val middle = Picture(head, listOf(station(.0, .0)))
    val under = place(middle)
    check(under.center()[1] / 1.25 + card.halfHeight <= -.10)
    val blocked = Picture(head, listOf(station(.0, -.24), station(.0, .24)))
    val beside = place(blocked)
    check(beside.side == 1 && beside.center()[0] > 0 && beside.scale < card.scale)
    val pause = place(plain, under, dt = .1)
    check(pause.center().contentEquals(first.center()))
    val tilt = Picture(Move(rot(.0, .0, .5), head.p), emptyList())
    check(abs(checkNotNull(place(tilt).at).r[3]) < 1e-12)
    val ceiling = Move(rot(Math.PI / 2, .0, .0), head.p)
    check(Level(ceiling).roll == .0)
}

/** With a pair measured, the card must not hide the station that the user looks for. */
private fun finishBar() {
    val shape = Shape("box", DoubleArray(0))
    val eyes = vec(.0, 1.6, .0)
    fun head(yaw: Double, pitch: Double, roll: Double = .0) =
        Move(mm(mm(rot(.0, yaw, .0), rot(pitch, .0, .0)), rot(.0, .0, roll)), eyes)
    val done = listOf(vec(.0, 2.2, -2.5), vec(-2.4, 2.3, .6)).map { Target(Move(Move.NONE.r, it), 1.0, true, shape) }
    // With words of two lines and the button, and what is left of it: six marks and a long language.
    val large = CardSize.measured(348f, 330f, .001f)
    val bar = CardSize.measured(500f, 62f, .001f)
    class Walk {
        var placed = Placement()
        var folded = false

        fun look(at: Move, seconds: Double = .014, kind: CardKind = CardKind.AT_STATION): Placement {
            var left = seconds
            while (left > .0) {
                val now = if (folded && kind == CardKind.AT_STATION) CardKind.LOW else kind
                val size = if (now == CardKind.LOW) bar else large
                val next = now.place(Picture(at, done), .014, Level(at), size, placed, folded, true)
                if (next == null) folded = true else placed = next
                left -= .014
            }
            return placed
        }

        fun middle(at: Move): Double {
            val size = if (folded) bar else large
            val v = tv(Level(at).axes, sub(checkNotNull(placed.at).p, at.p))
            val x = maxOf(.0, abs(v[0] / -v[2]) - size.halfWidth)
            val y = maxOf(.0, abs(v[1] / -v[2]) - size.halfHeight)
            check(v[2] < -.5) { "the card is not in front of the user" }
            return hypot(x, y)
        }
    }
    val station = head(.0, .24)
    val first = Walk()
    val large0 = first.look(station)
    check(!first.folded && large0.atStation && first.middle(station) > .05) { "the card stands below the station" }
    // The user moves a little, and looks down at the button: it stays.
    for ((yaw, pitch) in listOf(.08 to .2, -.08 to .3, .05 to .0, .0 to -.08)) {
        val now = head(yaw, pitch)
        val same = first.look(now) === large0
        val v = tv(Level(now).axes, sub(checkNotNull(large0.at).p, eyes))
        check(same && !first.folded) { "the card leaves at yaw $yaw pitch $pitch: ${v[0] / -v[2]} ${v[1] / -v[2]}" }
    }
    // The user turns away. From there on, only the bar is left, also when they come back.
    first.look(head(.6, .24))
    check(first.folded)
    first.look(station, 3.0)
    check(first.folded)
    // A station at the side can be measured with the eyes alone. The large card must not come up only to go again.
    val near = listOf(Target(done[0].at, .97, true, shape))
    check(largeFits(Picture(station, near)) && !largeFits(Picture(head(.35, .24), near)) && !largeFits(Picture(head(.0, -.4), near)))
    var large1 = 0
    for (yaw in -30..30) for (pitch in -20..30) {
        val at = head(yaw * .02, pitch * .02)
        val walk = Walk()
        walk.look(at)
        if (!largeFits(Picture(at, near))) continue
        large1++
        check(!walk.folded) { "the large card flashes at yaw ${yaw * .02} pitch ${pitch * .02}" }
    }
    check(large1 > 50) { "the large card has hardly a place: $large1" }
    var bars = 0
    for (yaw in -3..3) for (pitch in listOf(-1.2, -.6, -.2, .0, .2, .5, .9, 1.2)) for (roll in listOf(.0, .35, -.35, 1.4)) {
        val at = head(yaw * .9, pitch, roll)
        val walk = Walk()
        walk.look(station)
        walk.look(at, 4.0)
        // Right below the station the large card is still there, and the user looks at it.
        if (!walk.folded) {
            check(yaw == 0 && pitch in -.25..(.3)) { "the large card stays at yaw $yaw pitch $pitch" }
            continue
        }
        bars++
        check(walk.middle(at) >= .14) { "the middle is covered at yaw $yaw pitch $pitch roll $roll" }
        // A nod and a sway of 4 degrees, and the button is still where the user aims.
        val still = walk.placed
        for ((a, b) in listOf(.07 to .0, -.07 to .0, .0 to .07, .0 to -.07))
            check(walk.look(head(yaw * .9 + a, pitch + b, roll), .5) === still) { "the button runs away: yaw $yaw pitch $pitch roll $roll" }
        // Known stations stay visible.
        for (t in done) {
            val v = tv(Level(at).axes, sub(t.at.p, eyes))
            val b = tv(Level(at).axes, sub(checkNotNull(still.at).p, eyes))
            if (-v[2] < .3) continue
            check(abs(v[0] / -v[2] - b[0] / -b[2]) > bar.halfWidth || abs(v[1] / -v[2] - b[1] / -b[2]) > bar.halfHeight) { "the bar covers a station" }
        }
    }
    check(bars > 200) { "only $bars directions" }
    // On its way it does not cross the middle: the user looks down past it, and then up again.
    val walk = Walk()
    walk.look(station)
    walk.look(head(1.2, .0), 3.0)
    for (pitch in listOf(-.7, .5, -.2)) repeat(150) {
        walk.look(head(1.2, pitch))
        if (it > 3) check(walk.middle(head(1.2, pitch)) > .04) { "the bar crosses the middle" }
    }
    // All other words of a measurement: a title alone, a text below it, a picture above it, the question.
    for (height in listOf(130f, 200f, 375f, 420f)) for (yaw in listOf(.0, 1.2, 2.8)) for (pitch in listOf(-.9, -.3, .0, .3, .9)) {
        val size = CardSize.measured(348f, height, .001f)
        var put = Placement()
        fun see(at: Move, targets: List<Target> = done, times: Int = 280) {
            repeat(times) { put = checkNotNull(CardKind.LOW.place(Picture(at, targets), .014, Level(at), size, put, false, true)) }
        }
        fun top(at: Move) = tv(Level(at).axes, sub(checkNotNull(put.at).p, eyes)).let { v -> v[1] / -v[2] + size.halfHeight }
        val at = head(yaw, pitch)
        see(at)
        check(top(at) < -.15) { "words of $height dp reach ${top(at)} at yaw $yaw pitch $pitch" }
        val still = put
        see(head(yaw + .06, pitch - .05), times = 30)
        check(put === still) { "words of $height dp move with a nod" }
        // A box that is no station is right there. The words must not jump for it.
        val v = add(eyes, mv(at.r, vec(.0, -.35, -1.0)))
        see(at, done + Target(Move(Move.NONE.r, v), .0, false), 30)
        check(put === still) { "a wrong box pushes the words" }
    }
    // More words come below the title, and the title stays.
    val short = CardSize.measured(348f, 130f, .001f)
    val long = CardSize.measured(348f, 170f, .001f)
    val here = head(.0, .1)
    val one = checkNotNull(CardKind.LOW.place(Picture(here, emptyList()), .2, Level(here), short, Placement(), false, true))
    val two = checkNotNull(CardKind.LOW.place(Picture(here, emptyList()), .014, Level(here), long, one, false, true))
    fun edge(q: Placement, z: CardSize) = tv(here.r, sub(checkNotNull(q.at).p, eyes)).let { it[1] + z.halfHeight * DEPTH }
    check(abs(edge(one, short) - edge(two, long)) < .002) { "the title moves when a text comes" }
}

/** The page must not follow the solver, which finds and loses its rest several times in a second. */
private fun steadyPage() {
    val places = listOf(vec(-2.0, .0, .0), vec(.0, .0, -2.0), vec(2.0, .0, .0), vec(.0, .0, 2.0)).map { Move(Move.NONE.r, it) }
    val guide = Guide(Layout(places.mapIndexed { k, at -> Listed("s$k", Move.NONE.r, at.p) }))
    val shape = Shape("box", DoubleArray(24))
    fun fit(steady: Boolean, vararg counts: Int) =
        Progress(
            Live.Phase.ALIGNED,
            emptyList(),
            places.mapIndexed { k, at -> Measured(at, counts[k], .4) },
            steady,
            known = Known(Rig.design(ImageSize.PICO), shape, places, DoubleArray(4), .0, counts.indices.filter { counts[it] > 0 }, handSpread = .01),
            surveyed = true,
        )
    val lost = Progress(Live.Phase.UNSURE, emptyList(), emptyList(), false, surveyed = true)
    val away = Move(rot(.0, PI * .75, .0), vec(.0, .0, .0))
    val at = Move(rot(.0, PI / 2, .0), vec(.0, .0, .0))
    var time = .0
    fun page(head: Move, p: Progress): Cue {
        time += .1
        return guide.next(time, head, p).optional(head)
    }
    page(at, fit(true, 12, 0, 12, 0))
    var turns = 0
    for (head in listOf(at, away)) {
        var before: Step? = null
        repeat(24) {
            val cue = page(head, if (it % 8 == 7) lost else fit(it % 2 == 0, 12, 0, 12, 0))
            check(cue.canFinish) { "Finish is gone at ${cue.step}" }
            val words = if (cue.step == Step.MORE) lockedWords(2, all = 4).copy(waits = true) else cueWords(cue, listed = 4).copy(enough = cue.canFinish)
            check(words.end || words.enough) { "no Finish with ${cue.step}" }
            if (before != null && before != cue.step) turns++
            before = cue.step
        }
    }
    check(turns == 0) { "the page changes $turns times while the user stands still" }
    // A look at an open station brings its words, and Finish stays in the capsule below them.
    val next = Move(Move.NONE.r, vec(.0, .0, .0))
    val look = page(next, fit(false, 12, 3, 12, 0))
    check(look.step == Step.HOLD && look.targets.first().part < 1 && look.canFinish)
    expect(finishedWords(cueWords(look, listed = 4).copy(enough = true), SweepStorage.SAVED, 2).end, false)
    expect(immediateWords(Say(S.locked, S.locked_more, 2, end = true, waits = true), true, false), Say(S.lost, S.lost_more, enough = true))
    expect(WindowState(guide = Say(S.hold, enough = true)).page().more, FINISH)
}

/** Between three or more stations the headset, its line to the floor and its name stand apart from all of them. */
private fun clearHeadset() {
    fun room(vararg p: Triple<Double, Double, Double>) = p.map { (x, y, z) -> vec(x, y, z) }
    val corners = room(Triple(-1.8, 2.3, -1.8), Triple(1.7, 2.6, 1.7), Triple(1.5, 1.3, -1.7), Triple(-1.7, 2.1, 1.5))
    val square = room(Triple(-2.0, 2.4, -1.8), Triple(2.0, 2.3, 1.8), Triple(2.0, 2.5, -1.8), Triple(-2.0, 2.2, 1.8))
    val large = square.map { vec(it[0] * 2.25, it[1] + .3, it[2] * 1.95) }
    val six = square.map { vec(it[0] * 1.5, it[1], it[2] * 1.1) } + room(Triple(.0, 2.4, -2.0), Triple(.0, 2.4, 2.0))
    class Room(val name: String, val points: List<DoubleArray>, val dot: Int, val line: Int, val word: Int)
    val rooms =
        listOf(
            Room("three in corners", corners.take(3), 80, 80, 65),
            Room("three high", square.take(3), 105, 80, 70),
            Room("four in corners", corners, 75, 50, 70),
            Room("four high", square, 100, 68, 70),
            Room("four in a hall", large, 120, 100, 80),
            Room("six", six, 40, 28, 25),
        )
    fun seen(plan: Plan, points: List<DoubleArray>, user: DoubleArray): Triple<Float, Float, Float> {
        val me = onScreen(plan.spot(user))
        val dots = points.map { onScreen(plan.spot(it)) }
        val word = listOf(-46, 46).maxOf { x -> dots.minOf { it.toWords(Dot(me.x + x, me.y + 2), 26f) } }
        return Triple(dots.minOf { it.to(me) }, dots.minOf { abs(it.x - me.x) }, word)
    }
    for (r in rooms) for (user in listOf(vec(.0, 1.6, .0), vec(.7, 1.6, .5), vec(-.7, 1.2, .3))) {
        // The window knows the head from the start, or only after the stations.
        for (first in listOf(user, null)) {
            val plan = Plan(r.points, .0, first)
            plan.follow(user)
            val (dot, line, word) = seen(plan, r.points, user)
            check(dot >= r.dot && line >= r.line && word >= r.word) { "${r.name}: the headset is $dot, its line $line, its name $word dp from a station, user ${user.toList()}" }
        }
    }
    val random = Random(3)
    for ((n, least) in listOf(3 to 60, 4 to 45)) repeat(300) {
        val points =
            listOf(-1 to -1, 1 to 1, 1 to -1, -1 to 1).take(n).map { (x, z) ->
                vec(x * random.nextDouble(1.5, 3.5), random.nextDouble(1.4, 2.7), z * random.nextDouble(1.3, 3.0))
            }
        val user = vec(random.nextDouble(-1.0, 1.0), random.nextDouble(1.1, 1.75), random.nextDouble(-1.0, 1.0))
        val plan = Plan(points, .0, user)
        plan.follow(user)
        val dot = seen(plan, points, user).first
        check(dot >= least) { "$n stations: the headset is $dot dp from one, ${points.map { it.toList() }}, user ${user.toList()}" }
    }
}

private fun roomPicture() {
    fun shown(plan: Plan, p: DoubleArray) = onScreen(plan.spot(p))
    val head = vec(.0, 1.6, 1.5)
    // The user faces a wall with a high station on the left and a low one on the right.
    for (flip in listOf(false, true)) {
        val left = vec(-1.5, 2.4, -1.5)
        val right = vec(1.5, .8, -1.5)
        val plan = Plan(if (flip) listOf(right, left) else listOf(left, right), .0, head)
        plan.follow(head)
        check(shown(plan, left).x < shown(plan, right).x) { "left and right as the user sees them" }
        check(shown(plan, left).y < shown(plan, right).y) { "high and low" }
        check(plan.inside(head) && plan.spot(head).z < plan.spot(left).z) { "the user stands in front" }
        check(!plan.inside(vec(.0, 1.6, 30.0)))
        plan.follow(vec(.0, 1.6, 30.0))
        check(plan.view.scale > .3) { "nobody can make the room vanish" }
    }
    // Without a known floor a station near the ground must not look like one below the ceiling.
    val low = Plan(listOf(vec(-1.5, 2.4, -1.5), vec(1.5, .3, -1.5)), Double.NaN, null)
    low.follow(head)
    check(low.spot(vec(1.5, .3, -1.5)).h < .3f) { "a low station stands low" }
    // Four stands, high and low in turn: seen from a wall, two sides of the ring would cross.
    var crossed = 0
    for (turn in 0 until 24) {
        val square =
            listOf(1.0, 2.4, 1.1, 2.35).mapIndexed { i, h ->
                val at = turn * PI / 48 + i * PI / 2
                vec(2.26 * cos(at), h, 2.26 * sin(at))
            }
        val plan = Plan(square, .0, vec(.0, 1.6, .0))
        plan.follow(vec(.0, 1.6, .0))
        val swung = listOf(-SWAY, 0f, SWAY).map { s -> square.map { onScreen(plan.spot(it), sway = s) } }
        if (swung.any { cross(it[0], it[1], it[2], it[3]) || cross(it[1], it[2], it[3], it[0]) }) crossed++
    }
    check(crossed == 0) { "the ring looks crossed from $crossed of 24 sides" }
    val random = Random(5)
    var covered = 0
    val inLine = IntArray(5)
    fun near(x: Double, by: Double) = x + random.nextDouble(-by, by)
    for (n in 1..4) repeat(400) {
        val wide = random.nextDouble(1.2, 3.5)
        val deep = random.nextDouble(1.0, 3.0)
        val points =
            listOf(-1 to -1, 1 to 1, 1 to -1, -1 to 1).take(n).map { (x, z) ->
                vec(near(x * wide, .4), random.nextDouble(.1, 2.8), near(z * deep, .4))
            }
        val user = vec(near(.0, 1.0), 1.6, near(.0, 1.0))
        val plan = Plan(points, .0, user)
        plan.follow(user)
        val late = Plan(points, .0, null)
        late.follow(user)
        expect(shown(late, points[0]).x, shown(plan, points[0]).x)
        val spots = points.map { plan.spot(it) }
        val dots = spots.map { onScreen(it) }
        for (i in points.indices) for (j in 0 until i) {
            val (a, b) = spots[i] to spots[j]
            val far = hypot(hypot(a.x - b.x, a.z - b.z), a.h - b.h) / plan.view.scale
            val real = points[i].zip(points[j]) { p, q -> p - q }.let { (x, y, z) -> hypot(hypot(x, y), z) }
            check(abs(far - real) < 1e-3) { "one scale for all, $far for $real m" }
            check(dots[i].to(dots[j]) > 30) { "station $i hides station $j" }
        }
        check(dots.all { abs(it.x) < 238 && it.y > -140 })
        if (dots.any { abs(it.x - shown(plan, user).x) < 14 }) inLine[n]++
        if (n > 2) for (one in listOf(plan, late)) for (l in one.lines) {
            val space = shown(one, points[l.a]).to(shown(one, points[l.b])) / (l.late.size + 1)
            // The picture shrinks when the user stands far outside.
            check(space > 2.5 && l.late.all { it in 0f..1f }) { "the points $space dp apart look like a solid line" }
        }
        // Only the line between two stations has a distance.
        val (a, b) = plan.pair ?: return@repeat
        val v = plan.view
        val words =
            Dot(
                dots[a].x + (dots[b].x - dots[a].x) * v.part + v.dx,
                dots[a].y + (dots[b].y - dots[a].y) * v.part + v.dy,
            )
        check(dots.all { it.toWords(words) > 12 }) { "a station hides the distance" }
        for (one in listOf(plan, late)) {
            val ends = listOf(a, b).map { shown(one, points[it]) }
            fun on(k: Float) =
                Dot(ends[0].x + (ends[1].x - ends[0].x) * k, ends[0].y + (ends[1].y - ends[0].y) * k)
            val middle = on(one.view.part).let { Dot(it.x + one.view.dx, it.y + one.view.dy) }
            val gap = (0..30).minOf { on(it / 30f).toWords(middle) }
            check(gap > 3) { "the line crosses the distance: $gap, late ${one === late}, $n stations" }
        }
        if (shown(plan, user).toWords(words) < 8) covered++
    }
    // In a small, crowded picture there may be no free place left.
    check(covered < 12) { "the user stands on the distance in $covered of 400 rooms" }
    check(inLine.max() < 20) { "the user stands in line with a station: ${inLine.toList()} of 400 rooms" }
}

/** The picture of the room stands in the middle of its page, for each room and wherever the user is. */
private fun liftedRoom() {
    fun turned(p: DoubleArray, by: Double) =
        vec(p[0] * cos(by) - p[2] * sin(by) + 3, p[1] - .4, p[0] * sin(by) + p[2] * cos(by) - 2)
    fun room(wide: Double, deep: Double, vararg high: Double) =
        listOf(-1.0 to -1.0, 1.0 to 1.0, 1.0 to -1.0, -1.0 to 1.0, .0 to -1.0, .0 to 1.0).zip(high.toList()) { (x, z), h ->
            vec(x * wide / 2, h, z * deep / 2)
        }
    val rooms =
        listOf(
            room(3.5, 3.5, 2.3, 2.6),
            room(2.0, 1.6, 2.2, 2.1),
            room(8.0, 6.0, 2.6, 2.4),
            room(4.0, 3.0, .7, 1.1),
            room(4.0, 4.0, 2.4, 2.3, 2.5),
            room(4.0, 3.5, 2.4, 2.3, 2.5, 2.2),
            room(9.0, 7.0, 2.7, 2.6, 2.7, 2.6),
            room(6.0, 4.0, 2.4, 2.3, 2.5, 2.2, 2.4, 2.4),
        )
    for (points in rooms) for (user in listOf(vec(.0, 1.6, .0), vec(.6, 1.6, .5), vec(-.7, 1.2, .3))) {
        val plan = Plan(points, .0, user)
        plan.follow(user)
        val dots = points.map { onScreen(plan.spot(it)) }
        val v = plan.view
        val words = plan.pair?.let { (a, b) -> dots[a].y + (dots[b].y - dots[a].y) * v.part + v.dy - 8.5f }
        val top = HORIZON - plan.lift + minOf(dots.minOf { it.y } - LIGHT, words ?: 999f)
        val foot = HORIZON - plan.lift + GROUND
        val name = "${points.size} stations, ${points[0].toList()}, user ${user.toList()}"
        // Beside two stations as low as a table, the words about the distance make room for the user. In
        // a room with more of them, a view that shows the headset well can be a little higher or lower.
        val near = if (points.size > 2) 12 else if (points.all { it[1] > 1.5 }) 4 else 20
        check(abs(top - (2 * HALF - foot)) <= near) { "$top above and ${2 * HALF - foot} below: $name" }
        check(top > 20 && HORIZON - plan.lift + onScreen(plan.spot(user)).y > 20) { "out of the page: $name" }
        // Nothing moves up or down when the user walks.
        val still = plan.lift
        for (to in listOf(vec(1.0, 1.7, -1.0), vec(-6.0, 1.0, 5.0))) plan.follow(to)
        expect(plan.lift, still)
        // The search knows the same room from another day, turned and in another place.
        for (by in listOf(.3, 1.9, 4.0)) {
            val before = Plan(points.map { turned(it, by) }, -.4, null)
            check(abs(before.lift - still) < 1) { "the floor jumps by ${before.lift - still} after the search: $name" }
        }
    }
    // One station: the picture is wider the farther the user is away.
    val one = Plan(listOf(vec(.0, 2.4, -1.5)), .0, vec(.0, 1.6, 1.5))
    one.follow(vec(.0, 1.6, 1.5))
    val top = HORIZON - one.lift + onScreen(one.spot(vec(.0, 2.4, -1.5))).y - LIGHT
    check(abs(top - (2 * HALF - HORIZON + one.lift - GROUND)) < 4) { "one station: $top" }
    val still = one.lift
    one.follow(vec(2.0, 1.6, 3.0))
    expect(one.lift, still)
}

private fun returningLight() {
    val corners = listOf(vec(2.0, 2.2, -2.0), vec(-2.0, 2.2, 2.0), vec(-2.0, 2.2, -2.0), vec(2.0, 2.2, 2.0))
    fun times(n: Int) = Lines.arrivals(corners.take(n)).map(Back::reached)
    check(abs(times(2)[1] - Back.OTHER) < 1e-9) { "two stations have the times that they always had" }
    val (_, across, left, right) = times(4)
    check(abs(across - Back.OTHER) < 1e-9 && abs(left - right) < 1e-9 && left > Back.RUN + .2 && left < across - .2) {
        "the light goes to both sides and closes in the corner across: ${times(4)}"
    }
}

/** The way into the settings and back, picture by picture. */
private fun turning() {
    fun way(from: Float, goal: Int, rate: Int): List<Float> {
        val time = Turn.time(from, goal, moves = true)
        return (0..time * rate / 1000 + 1).map {
            val t = (it * 1000f / rate / time).coerceAtMost(1f)
            from + (goal - from) * t * t * (3 - 2 * t)
        }
    }
    fun rests(goal: Int, at: Float) {
        expect(at, goal.toFloat())
        expect((0..2).filter { Turn.holds(it, goal, at) }, listOf(goal))
        expect(Turn.light(goal - at), 1f)
    }
    expect(Turn.time(0f, 1, moves = true), 200)
    expect(Turn.time(1f, 0, moves = true), 160)
    for (rate in listOf(60, 72, 90, 120)) for ((old, new) in listOf(0 to 1, 1 to 0, 1 to 2, 2 to 1)) {
        val all = way(old.toFloat(), new, rate)
        for (at in all) {
            // Words that are half gone can still be read, so one of the two is always dark.
            check(minOf(Turn.light(old - at), Turn.light(new - at)) == 0f) { "two pages at $at" }
            check(all.last() == at || Turn.holds(old, new, at) && Turn.holds(new, new, at))
        }
        fun seen(page: Int) = all.map { Turn.light(page - it) }.filter { it in .01f..<1f }
        val side = if (new > old) 1 else -1
        check(seen(new).let { it.size >= 3 && it == it.sorted() }) { "no way in at $rate Hz" }
        check(seen(old).let { it.size >= 2 && it == it.sortedDescending() }) { "no way out at $rate Hz" }
        rests(new, all.last())
        // Another press at any moment: it goes on from where it is, and all of the old page comes back.
        for (at in all.dropLast(1).drop(1)) {
            val back = way(at, old, rate)
            expect(back.first(), at)
            check(back.zipWithNext().all { (a, b) -> (b - a) * side <= 0 })
            check(Turn.time(at, old, moves = true) <= if (old > new) 200 else 160)
            rests(old, back.last())
        }
    }
    // Without animations, and over two levels, there is no picture in between.
    expect(Turn.time(0f, 1, moves = false), 0)
    expect(Turn.time(.4f, 0, moves = false), 0)
    expect(Turn.time(2f, 0, moves = true), 0)
}

/** The light leads the way that a head turns, and its end stays in the view. */
private fun leading() {
    val eyes = vec(.0, 1.6, .0)
    fun head(yaw: Double, pitch: Double = .0) = Move(mm(rot(.0, yaw, .0), rot(pitch, .0, .0)), eyes)
    fun ends(head: Move, station: DoubleArray, lead: Lead = Lead()): Pair<Double, Double> {
        val path = checkNotNull(lead.path(head, station))
        val to = sub(station, eyes)
        check(norm(sub(path.at(path.whole), mul(to, 1 / norm(to)))) < 1e-9) { "misses the station" }
        val v = tv(head.r, path.at(path.end))
        val x = atan2(v[0], -v[2])
        val y = asin(v[1])
        check(abs(x) < Math.toRadians(27.0) && abs(y) < Math.toRadians(21.0)) { "the end is out of view: $x $y" }
        check(hypot(x, y) > Math.toRadians(15.0)) { "the way is too short to be seen" }
        return x to y
    }
    val right = ends(head(.0), vec(3.0, 2.2, .2))
    check(right.first > .3 && abs(right.second) < .1)
    val above = ends(head(.0), vec(.1, 3.6, -1.2))
    check(above.second > .25 && abs(above.first) < .1)
    // High on the wall behind the user: a turn to one side, not over the ceiling.
    for (pitch in listOf(-.3, .0, .3)) {
        val behind = ends(head(.0, pitch), vec(.4, 2.5, 2.6))
        check(behind.first > .3 && abs(behind.second) < behind.first) { "over the ceiling: $behind" }
    }
    // Straight behind, a small sway must not send the light to the other side.
    val lead = Lead()
    val sides = (0..40).map { ends(head(.12 * sin(it * .5)), vec(.0, 2.3, 2.4), lead).first > 0 }
    check(sides.distinct().size == 1) { "it jumps from side to side" }
}

private fun strings(language: String): Map<String, String> =
    Regex("<string name=\"(\\w+)\">(.*?)</string>")
        .findAll(File("app/src/main/res/values$language/strings.xml").readText())
        .associate {
            it.groupValues[1] to
                it.groupValues[2]
                    .replace("\\u2060", "")
                    .replace("\\u00A0", "\u00A0")
                    .replace("\\'", "'")
        }

/** The lines that a text needs. The font of the headset was measured: a letter is .54 of a sign. */
private fun rows(text: String, size: Double, room: Double): Int {
    fun wide(s: String) =
        s.sumOf {
            size * if (it.code < 0x2E80) .54 else if (it.code in 0xAC00..0xD7A3) .96 else 1.0
        }
    // Chinese can break after each sign and Japanese after a phrase, the others only after a word.
    val end =
        when {
            Regex("[\u3041-\u30FF]").containsMatchIn(text) ->
                Regex(
                    "(?<=[をにはがでとのへもやてたるいばずくな])(?=[\u4E00-\u9FFFA-Z0-9「])" +
                        "|(?<=[\u3041-\u3096])(?=[\u30A1-\u30FA])|(?<=[、。 ])"
                )
            Regex("[\u4E00-\u9FFF]").containsMatchIn(text) -> Regex("(?<=.)")
            else -> Regex("(?<= )")
        }
    return text.split("\\n", "\n").sumOf { part ->
        var rows = 1
        var line = .0
        for (word in part.split(end)) {
            check(wide(word.trimEnd()) <= room) { "a line ends inside of $word" }
            if (line > 0 && line + wide(word.trimEnd()) > room) {
                rows++
                line = .0
            }
            line += wide(word)
        }
        rows
    }
}

/**
 * No language crowds a page: a title and each text below it have two lines, in the window and on
 * the card in the room.
 */
private fun titles() {
    val main = File("app/src/main").takeIf { it.exists() } ?: return
    val source = listOf("GuideWords", "RoomModel").map { File(main, "kotlin/$it.kt").readText() }
    fun names(pattern: String) =
        source.flatMap { Regex(pattern).findAll(it) }.map { it.groupValues[1] }.toSet()
    val titles = names("(?:Say|prompt)\\(\\s*R\\.string\\.(\\w+)")
    val more = names("(?:Say|prompt)\\(\\s*R\\.string\\.\\w+,\\s*R\\.string\\.(\\w+)")
    check(titles.size > 25 && more.size > 15) { "only ${titles.size} and ${more.size} were found" }
    // These come from a function, so no list above has them.
    val chosen = source.flatMap { Regex("R\\.string\\.(\\w+)").findAll(it) }.map { it.groupValues[1] }.toSet()
    val ways = chosen.filter { it.startsWith("other_") || it == "walk_face" }.toSet() - more
    val rest = chosen - titles - ways - setOf("camera_text")
    val ids = R.string::class.java.fields.associate { it.getInt(null) to it.name }
    check(pages.size > 40) { "only ${pages.size} pages" }
    val long = sortedSetOf<String>()
    for (language in listOf("", "-zh", "-b+zh+Hant", "-ja", "-ko")) {
        val texts = strings(language)
        val card =
            Regex("card_width\">(\\d+)<")
                .find(File(main, "res/values$language/sizes.xml").readText())!!
                .groupValues[1]
                .toDouble() - 60
        fun fits(name: String, size: Double, room: Double, set: (String) -> String = { it }) {
            val rows = rows(set(checkNotNull(texts[name]) { name }.replace("\\n", "\n")), size, room)
            if (rows > 2) long += "$name$language needs $rows lines: ${texts[name]}"
        }
        // The window shows them too when the full room does not open.
        for (name in titles + ways) {
            fits(name, 30.0, card)
            fits(name, 42.0, 440.0)
        }
        for (name in more + rest) {
            fits(name, 22.0, card, ::inSentences)
            fits(name, 24.0, 440.0, ::inSentences)
        }
        for (stage in AppUpdate.Stage.entries) for (failure in AppUpdate.Failure.entries) {
            val words = AppUpdate("0.13.1", stage, failure = failure).words()
            fits(ids.getValue(words.title), 30.0, 512.0)
            words.more?.let { fits(ids.getValue(it), 22.0, 512.0, ::inSentences) }
        }
        // English is the one without a mark. The news of each version stand in the sheet too.
        val tongue = language.removePrefix("-").removePrefix("b+").replace('+', '-').ifEmpty { "en" }
        val news =
            Regex("\"$tongue\": \\[(.*)]").find(File(main, "../../../../news.json").readText())!!
        for (line in Regex("\"([^\"]+)\"").findAll(news.groupValues[1])) {
            val rows = rows(line.groupValues[1], 22.0, 512.0 - 19)
            if (rows > 2) long += "news$language needs $rows lines: ${line.groupValues[1]}"
        }
        for (page in pages) {
            fits(ids.getValue(page.title), 42.0, 440.0)
            for (id in listOfNotNull(page.lead, page.text)) fits(ids.getValue(id), 24.0, 440.0, ::inSentences)
        }
    }
    check(long.isEmpty()) { long.joinToString("\n") }
}

/**
 * Each line in the middle stands there as it looks, whatever mark is at its ends. A line of any text
 * can end after a mark or at the end of the text. The unit is one sign.
 */
private fun centred() {
    val main = File("app/src/main").takeIf { it.exists() } ?: return
    val other = File(main, "kotlin").listFiles()!!.filter { "TextAlign.Center" in it.readText() }.map { it.name }
    check(other == listOf("Centred.kt")) { "text in the middle must use Centred: $other" }
    val low = "，、,"
    fun field(c: Char) = if (c == '\u2060' || c == '\n') 0f else if (c.code < 0x2E80 && c !in "“”‘’") .54f else 1f
    // Where a mark is drawn in its field, as in the fonts of the headset.
    fun ink(c: Char) =
        when (c) {
            in "」』）】》”’)！？!?" -> .06f..(if (c in "！？") .55f else .45f) * field(c)
            in "「『（【《“‘(" -> .55f * field(c)..field(c) - .06f
            else -> .04f..field(c) - .04f
        }
    var ends = 0
    for (language in listOf("", "-zh", "-b+zh+Hant", "-ja", "-ko")) for ((name, raw) in strings(language)) {
        val text = raw.replace("\\n", "\n").replace(Regex("(?<=[\u2E80-\uFFEF])(?=[\u2E80-\uFFEF])"), "\u2060")
        for (line in Regex("[^\n，。、；：,.;:！？!?」”]+[，。、；：,.;:！？!?」”\u2060]*|\n").findAll(text)) {
            // The space before a line stays at the end of the one above.
            val from = line.range.first { !text[it].isWhitespace() || it == line.range.last }
            val to = line.range.last + 1
            val seen = (from until to).filter { text[it] !in low && !text[it].isWhitespace() && text[it] != '\u2060' }
            if (seen.isEmpty()) continue
            fun at(i: Int) = (from until i).sumOf { field(text[it]).toDouble() }.toFloat()
            val wide = at(text.substring(0, to).trimEnd().length)
            val b = blank(text, from, to, { field(text[it]) }) { ink(text[it]) }
            val left = at(seen.first()) + ink(text[seen.first()]).start
            val right = at(seen.last()) + ink(text[seen.last()]).endInclusive
            val aside = (left + right) / 2 - wide / 2 + b.shift
            check(kotlin.math.abs(aside) < .1) { "$name$language stands $aside signs aside: ${line.value}" }
            if (b.right > 0) ends++
        }
    }
    check(ends > 300) { "only $ends lines end with a mark" }
}

/** What stands on a page takes its place from what is on it, not from a number that fits one text. */
private fun sides() {
    val main = File("app/src/main").takeIf { it.exists() } ?: return
    val fixed = Regex("(?:top|bottom) = .*?(\\d+)\\.dp")
    for (file in File(main, "kotlin").listFiles()!!) for (found in fixed.findAll(file.readText()))
        check(found.groupValues[1].toInt() < 60) { "a place in ${file.name} fits one content only: ${found.value}" }
    // The digits stand on the middle of the page. So do the words beside them, as long as the line
    // about a new version, 76 high, does not push them up.
    for (language in listOf("", "-zh", "-b+zh+Hant", "-ja", "-ko")) {
        val texts = strings(language)
        val words = rows(texts.getValue("ask_title"), 42.0, 440.0) * 54 + rows(texts.getValue("ask_text"), 24.0, 440.0) * 37
        val high = 28 + words + 12 + 38 + 58 + 28
        check(high <= 520 - 2 * 76) { "the words of the question touch the corner$language" }
        // The good news stand where the search stood: the same parts, and as many lines.
        fun lines(name: String) = rows(texts.getValue(name), 24.0, 440.0)
        for (name in listOf("restored_more", "window_recall_none", "window_recall_seen"))
            expect(lines(name) to name, lines("window_around") to name)
    }
}

/** The capsule under a card tells each station, and never looks like the sign for a menu. */
private fun stationMarks() {
    expect(Count(1, 4).marks(false), listOf(Mark.Ready, Mark.Busy, Mark.Waiting, Mark.Waiting))
    expect(Count(2, 4).marks(true), listOf(Mark.Ready, Mark.Ready, Mark.Waiting, Mark.Waiting))
    expect(Count(3, 3).marks(false), List(3) { Mark.Ready })
    expect(Count(0, 0).marks(false), emptyList<Mark>())
    for (all in 1..6) for (done in 0..all) for (rest in listOf(false, true)) {
        val marks = Count(done, all).marks(rest)
        expect(marks.count { it == Mark.Ready }, done)
        expect(marks.count { it == Mark.Busy }, if (rest || done == all) 0 else 1)
    }
    // As much room before a mark as beside the words of a button, which has 21 of its own.
    check(abs(beside(true) + 21 - beside(false)) <= 1)
    // Points of one size in a row are gone from all capsules.
    val main = File("app/src/main").takeIf { it.exists() } ?: return
    val row = Regex("for \\(\\w+ in [^)]*\\)+\\s*drawCircle")
    for (name in listOf("Room", "Window")) {
        val found = row.find(File(main, "kotlin/$name.kt").readText())
        check(found == null) { "a row of points in $name.kt: ${found?.value}" }
    }
}

/** A station gets its tick once. It goes back to work only when that lasts. */
private fun steadyCount() {
    val steady = SteadyCount()
    var time = .0
    fun see(done: Int, all: Int, seconds: Double = .1): Count {
        time += seconds
        return steady.at(time, Count(done, all, true)).also { check(it.done <= it.all) }
    }
    expect(see(0, 2).done, 0)
    expect(see(1, 2).done, 1)
    // One picture that fails, again and again.
    repeat(40) { expect(see(it % 2, 2).done, 1) }
    // It has to be measured again.
    repeat(8) { expect(see(0, 2).done, 1) }
    expect(see(0, 2, .5).done, 0)
    expect(see(1, 2).done, 1)
    // More stations come in at once, and one that nobody sees any more leaves later.
    expect(see(1, 3).all, 3)
    expect(see(1, 2).all, 3)
    expect(see(2, 2).let { it.done to it.all }, 2 to 3)
    expect(see(2, 2, 1.1).all, 2)
}

private fun lensRevision() {
    val shape = Shape("box", DoubleArray(0))
    val old = Move(Move.NONE.r, vec(.0, 1.6, -2.5))
    val revised = Move(rot(.0, .05, .0), vec(.019, 1.61, -2.54))
    val stage = Move(rot(.0, .3, .0), vec(.0, -.02, .0))
    val target = Target(stage * revised, 1.0, true, shape)
    val picture = Picture(Move.NONE, listOf(target), stage = stage).with(stage)
    val shift = checkNotNull(picture.changeFrom(Move.NONE))
    check(picture.changeFrom(stage) == null)
    // Project onto the station plane. A change of depth alone has no lateral jump.
    fun screen(at: Move): DoubleArray {
        val v = stage.back().at(at.p)
        return vec(-2.5 * v[0] / v[2], -2.5 * (v[1] - 1.6) / v[2], .0)
    }
    var shown = shift * old
    check(norm(sub(shown.p, stage.at(old.p))) < 1e-9)
    for (i in 1..36) {
        val next = picture.revised(target, shown, true, 1.0 / 72)
        check(norm(sub(screen(next), screen(shown))) < .004)
        check(norm(sub(next.p, target.at.p)) < norm(sub(shown.p, target.at.p)))
        check(norm(sub(next.r, target.at.r)) < norm(sub(shown.r, target.at.r)))
        shown = next
    }
    check(norm(sub(shown.p, target.at.p)) < .0002)
    check(picture.revised(target, null, false, .01) === target.at)
}
