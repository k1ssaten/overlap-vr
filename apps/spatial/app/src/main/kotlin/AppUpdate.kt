package io.github.haor.overlap

import io.github.haor.overlap.core.UpdateProblem

/** What the window shows of a newer version. */
data class AppUpdate(
    val version: String,
    val stage: Stage,
    val done: Long = 0,
    val total: Long = 0,
    val failure: Failure? = null,
    val news: List<String> = emptyList(),
) {
    enum class Stage {
        READY,
        DOWNLOADING,
        CHECKING,
        PERMISSION,
        CONFIRMING,
        FAILED,
    }

    enum class Failure {
        NETWORK,
        SPACE,
        DAMAGED,
        WRONG_APP,
        REFUSED,
        OTHER,
    }
}

internal fun updateResult(version: String, problem: UpdateProblem?): AppUpdate {
    val failure =
        when (problem) {
            null,
            UpdateProblem.CANCELLED -> return AppUpdate(version, AppUpdate.Stage.READY)
            UpdateProblem.SPACE -> AppUpdate.Failure.SPACE
            UpdateProblem.DOWNLOAD -> AppUpdate.Failure.NETWORK
            UpdateProblem.PACKAGE,
            UpdateProblem.VERSION,
            UpdateProblem.SIGNATURE -> AppUpdate.Failure.WRONG_APP
            UpdateProblem.DAMAGED -> AppUpdate.Failure.DAMAGED
            UpdateProblem.REFUSED,
            UpdateProblem.PERMISSION -> AppUpdate.Failure.REFUSED
        }
    return AppUpdate(version, AppUpdate.Stage.FAILED, failure = failure)
}

/** The installer can return to READY without the user dismissing our sheet. */
internal fun sheetOpen(open: Boolean, now: AppUpdate?) =
    now != null && (open || now.stage == AppUpdate.Stage.PERMISSION)

/**
 * Android returns no useful result code. Read the permission again on return. Without it the page
 * that asks for it stays: it says what to do, and the user can still leave it for later.
 */
internal fun AppUpdate.afterSettings(granted: Boolean): AppUpdate =
    copy(stage = if (granted) AppUpdate.Stage.CHECKING else AppUpdate.Stage.PERMISSION)

/** A system confirmation can disappear without a final install callback. Times are boot ms. */
internal class InstallWait(start: Long) {
    enum class Decision {
        WAIT,
        ABANDON,
        RELEASE,
    }

    private var deadline = start + 30000
    private var sent = false
    private var left = false
    private var returned: Long? = null

    fun presented(now: Long) {
        sent = true
        left = false
        returned = null
        deadline = now + 180000
    }

    fun focus(now: Long, inFront: Boolean) {
        if (!sent) return
        if (!inFront) {
            left = true
            returned = null
        } else if (left && returned == null) returned = now
    }

    /** Query Android only when needed. Never abandon an installation that is making progress. */
    fun decide(now: Long, measure: Boolean = false, active: () -> Boolean?): Decision {
        if (!measure && now < deadline && returned?.let { now - it >= 4000 } != true)
            return Decision.WAIT
        return when (active()) {
            null -> Decision.RELEASE
            false -> Decision.ABANDON
            // Even a stale active flag must not own the cameras indefinitely.
            true ->
                when {
                    // USER_ACTION_REQUIRED: the app has not even presented the approval yet.
                    measure && !sent -> Decision.ABANDON
                    now >= deadline + 300000 -> Decision.RELEASE
                    else -> Decision.WAIT
                }
        }
    }
}
