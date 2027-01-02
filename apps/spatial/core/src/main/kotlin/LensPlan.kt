package io.github.haor.overlap.core

/**
 * Coordinate capture, one calibration worker and the room solver. Only state transitions run under
 * this lock. Only a steady placement starts the wait for confirmation.
 */
class LensPlan {
    class Update(
        val fit: SelfCal.Estimate?,
        val incompatible: Boolean,
        val expired: Boolean,
        val apply: Boolean = true,
    )

    private var deadline = Double.POSITIVE_INFINITY
    private var requested = Double.NaN
    private var available = 0
    private var submitted = 0
    private var attempts = 0
    private var pending = false
    private var fresh: Update? = null
    private var final = false
    private var applied = false
    private var verified: SelfCal.Estimate? = null

    /** The capture thread asks after selecting this frame. Never queue a second fit behind one. */
    @Synchronized
    fun submit(now: Double, count: Int, ready: Boolean): Boolean {
        available = count
        if (final || now >= deadline || pending || fresh != null) return false
        if (count < 3) {
            if (ready && !applied) fresh = Update(null, false, false)
            return false
        }
        if (attempts == 0) {
            if (!ready && requested.isNaN()) return false
        } else {
            if (attempts >= 2 || count <= submitted) return false
            // The second sweep may start much later. A steady placement with a verified
            // prefix need not wait for it. Otherwise use the remaining pictures at confirmation.
            if (requested.isNaN()) {
                if (count < LensSurvey.LIMIT && count < submitted + maxOf(3, submitted / 2))
                    return false
            } else if (verified != null) return false
        }
        pending = true
        submitted = count
        attempts++
        return true
    }

    /** Only the solver can close the survey. A finished placement must not change. */
    @Synchronized
    fun complete(now: Double, fit: SelfCal.Estimate?, incompatible: Boolean): Boolean {
        if (final || now > deadline) return false
        pending = false
        fresh = Update(fit, incompatible, false)
        return true
    }

    @Synchronized
    fun steady(now: Double) {
        if (!requested.isNaN() || final) return
        requested = now
        deadline = now + CONFIRM
    }

    /** Deliver a LOCAL fit immediately. A later attempt never restarts the clock. */
    @Synchronized
    fun poll(now: Double): Update? {
        if (final) return null
        val update = fresh
        fresh = null
        if (update != null) {
            applied = true
            final = update.incompatible || attempts >= 2 || submitted == LensSurvey.LIMIT
            val firstFit = verified
            val fit = update.fit
            if (
                firstFit != null &&
                    !update.incompatible &&
                    (fit?.verified != true || fit.spread >= firstFit.spread)
            )
                return Update(null, false, false, false)
            if (fit?.verified == true) verified = fit
        }
        if (verified != null && !requested.isNaN()) final = true
        if (!final && !pending && !requested.isNaN()) {
            // Give the network thread one frame to submit any remaining work. If there
            // are no extra views, there is no result to wait for.
            final = available <= submitted || available < 3 || now >= requested + FRAME
        }
        val expired = !final && now >= deadline
        if (expired) final = true
        return update ?: if (final) Update(null, false, expired, !applied) else null
    }

    /** The guide can detect a stalled pair even if there are no pictures for another fit. */
    @Synchronized fun surveyed() = applied || final

    @Synchronized fun finished() = final

    companion object {
        private const val CONFIRM = 6.0
        private const val FRAME = .5
    }
}
