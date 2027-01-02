package io.github.haor.overlap

import io.github.haor.overlap.AppUpdate.Stage
import io.github.haor.overlap.Updates.Action
import io.github.haor.overlap.Updates.Request
import io.github.haor.overlap.core.Openings
import io.github.haor.overlap.core.UpdateSchedule
import kotlin.random.Random
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** A measurement does not wait for the end of a search. */
internal fun cameraTurnChecks() = runBlocking {
    var finishing = false
    val turns = CameraTurns { finishing }
    check(turns.look() && !turns.look())
    // As the held look of a room that is missing: it goes on until somebody else needs the cameras.
    val look = launch {
        while (!turns.asked) delay(5)
        delay(20)
        turns.end()
    }
    val began = withTimeoutOrNull(2000) { turns.measure { true } }
    check(began == true) { "the search kept the cameras" }
    look.join()
    check(turns.owner.value == CameraOwner.MEASUREMENT && !turns.asked && !turns.look())
    turns.end()

    // Between the end of a look and the measurement no other look slips in.
    check(turns.look())
    val next = async { turns.measure { true } }
    delay(50)
    finishing = true
    turns.end()
    delay(50)
    check(!turns.look())
    finishing = false
    check(!turns.look() && next.await())
    turns.end()

    // A visit that ends leaves nothing behind.
    check(turns.look())
    var open = true
    val left = async { turns.measure { open } }
    delay(50)
    open = false
    check(!left.await() && !turns.asked)
    turns.end()
    check(turns.look())
}

/** The request is the cancellation key of collectLatest. */
internal fun updateOrderChecks() {
    val schedule = UpdateSchedule()
    val transfer = Request(Action.DOWNLOAD, null, false)
    val permission = Request(Action.ALLOW, null, false)
    val checkFeed = Request(Action.CHECK, null, false)
    val ready = AppUpdate("0.13.1", Stage.READY)
    var open = sheetOpen(true, ready)
    var stage = ready
    var front = true
    var owner = CameraOwner.IDLE
    fun show(next: Stage) {
        stage = stage.copy(stage = next)
        open = sheetOpen(open, stage)
        check(open)
    }
    fun run(request: Request) = request.allowed(schedule, front, false, owner)

    // A press during a look, then several more looks before the permission window.
    owner = CameraOwner.LOOK
    check(run(checkFeed) == checkFeed)
    show(Stage.DOWNLOADING)
    repeat(5) {
        check(run(transfer) == transfer)
        owner = CameraOwner.IDLE
        check(run(transfer) == transfer)
        owner = CameraOwner.LOOK
    }
    show(Stage.PERMISSION)
    front = false
    show(Stage.CHECKING)
    check(run(permission) == null)
    owner = CameraOwner.IDLE
    front = true
    check(run(permission) == permission)
    check(stage.afterSettings(false).stage == Stage.PERMISSION)
    show(stage.afterSettings(true).stage)
    check(run(transfer) == transfer)

    // The installer takes focus, then returns it briefly before package replacement.
    val wait = InstallWait(51_000)
    wait.presented(51_273)
    show(Stage.CONFIRMING)
    wait.focus(51_273, false)
    wait.focus(53_118, true)
    check(wait.decide(53_757) { false } == InstallWait.Decision.WAIT)
    show(Stage.READY) // Android can also abandon the session without closing our sheet.

    // Also while a check or a download waits for the network: the search has nothing to do with it.
    for (job in listOf(Action.AUTO, Action.CHECK, Action.DOWNLOAD))
        check(!job.pausesRecall(open = false))
    for (job in Action.entries) check(job.pausesRecall(open = true))
    // The user left the sheet open and went into a stream: the room must still be found.
    for (job in Action.entries) check(!job.pausesRecall(open = true, window = false))

    // Replay the same opportunities with and without an update, including the real pause
    // between openings. DriftTracker can still use a slot that recall would otherwise have taken.
    class Camera {
        val limit = Openings()
        var count = 0

        fun look(now: Double): Boolean {
            if (!limit.begin(now)) return false
            count++
            limit.end(now + .1)
            return true
        }
    }

    val random = Random(225524)
    repeat(1000) {
        val baseline = Camera()
        val camera = Camera()
        val press = random.nextInt(10)
        var left = 20
        var completions = 0
        var installs = 0
        var guiding = false
        owner = CameraOwner.IDLE
        front = true
        open = true
        // After a random prefix let the user finish the guide and return to the app.
        repeat(105) step@{ tick ->
            if (tick < 80) {
                when (val event = random.nextInt(7)) {
                    0 -> front = !front
                    1 -> if (tick > press) open = false
                    2 -> if (tick > press) guiding = !guiding
                    3 -> if (guiding && owner == CameraOwner.IDLE) owner = CameraOwner.MEASUREMENT
                    4 -> if (owner.capturing) owner = CameraOwner.IDLE
                    5,
                    6 -> {
                        val now = tick * .25
                        baseline.look(now)
                        val keep = event == 5
                        val job = if (tick < press) Action.AUTO else Action.DOWNLOAD
                        if (
                            owner == CameraOwner.IDLE &&
                                (keep || !job.pausesRecall(open)) &&
                                camera.look(now)
                        )
                            owner = CameraOwner.LOOK
                    }
                }
            } else {
                front = true
                guiding = false
                if (owner.capturing) owner = CameraOwner.IDLE
            }
            if (tick < press) return@step
            if (owner == CameraOwner.INSTALL) {
                check(!owner.capturing && Action.INSTALL.pausesRecall(open))
                return@step
            }
            val key = transfer.allowed(schedule, front, guiding, owner)
            if (guiding || owner == CameraOwner.MEASUREMENT) check(key == null)
            else check(key == transfer)
            if (key != null && left > 0 && --left == 0) completions++
            if (left == 0 && front && !guiding && owner == CameraOwner.IDLE) {
                owner = CameraOwner.INSTALL
                installs++
            }
        }
        check(completions == 1 && installs == 1)
        check(camera.count <= baseline.count)
    }
}
