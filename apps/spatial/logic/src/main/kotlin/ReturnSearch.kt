package io.github.haor.overlap

import io.github.haor.overlap.core.AskedLook
import io.github.haor.overlap.core.DriftTracker
import io.github.haor.overlap.core.Lookout
import io.github.haor.overlap.core.Pose
import io.github.haor.overlap.core.Recall
import io.github.haor.overlap.core.ReturnLog
import kotlin.math.min

/** One finder task owns its evidence. The open camera budget outlives individual tasks. */
class ReturnSearch {
    @Volatile
    var revisit: Revisit? = null
        private set(value) {
            field = value
            recallStation = ""
        }
    var recallStation = ""
        private set

    @Volatile
    var glancing = false
        private set
    @Volatile
    var watching = false
        private set

    private var looks = 0
    @Volatile
    var nextLook = .0
        private set
    val attempt
        get() = looks + 1

    val lookout = Lookout()
    private var searchOf: Pair<Long, Boolean>? = null
    var report: ReturnLog? = null
        private set
    private var reportOf = 0L
    private var reported = Double.NaN

    private val asked = AskedLook()
    val requested
        get() = asked.on
    val seeking
        get() = requested || revisit?.let { !it.checkingRoom && !it.byMap } == true

    class Request(val on: Boolean, val seen: Int, val end: AskedLook.End)

    fun requestStatus() = Request(asked.on, asked.seen, asked.end)

    fun request(clock: () -> Double) {
        asked.begin(clock())
        lookout.renew(clock())
    }

    fun due(now: Double) = asked.due(now)
    fun tried(now: Double) = asked.tried(now)
    fun expired(now: Double) = asked.expired(now)

    fun saw(count: Int, done: Boolean = true) {
        asked.saw(count)
        if (done) asked.ends(AskedLook.End.DONE)
    }

    fun conflict() = asked.ends(AskedLook.End.OFF)

    fun checked(word: DriftTracker.Word, clear: Int, keep: DriftTracker, clock: () -> Double) {
        asked.saw(clear)
        when (word) {
            DriftTracker.Word.PUSHED -> conflict()
            DriftTracker.Word.SAME,
            DriftTracker.Word.SLIPPED -> if (revisit == null) asked.ends(AskedLook.End.DONE)
            else -> if (asked.on) keep.ask(clock() + 1)
        }
    }

    /** Even a new assignment of the same task starts with an empty window verdict. */
    fun refreshStation(available: () -> Boolean, clock: () -> Double) {
        val sight = revisit?.takeUnless { it.checkingRoom }?.sight
        if (!available()) sight?.clear()
        recallStation = sight?.at(clock()).orEmpty()
    }

    fun begin(
        full: Survey,
        disputed: Boolean,
        onMap: ((Pose) -> Boolean?)?,
    ): Revisit = Revisit(full, disputed, onMap = onMap).also { revisit = it }

    fun end() {
        revisit = null
    }

    fun displaced() {
        if (revisit?.let { it.search.hasView || it.checkingRoom || it.held } == true) end()
    }

    fun corrected(survey: Survey?, layout: List<Station>) {
        if (revisit?.checkingRoom == true) end()
        else if (revisit != null)
            revisit = survey?.takeIf { it.matches(layout) }?.let { Revisit(it, false) }
    }

    /** One outline needs a later pair. A wall match has its own single follow-up. */
    fun observed(task: Revisit, search: Recall, paired: Boolean) {
        revisit = if (paired) null else Revisit(task.survey, task.pairOnly, search)
    }

    fun foundByRoom(task: Revisit, search: Recall) {
        task.search = search
        revisit = task
    }

    fun shortLook(work: () -> Unit) {
        glancing = true
        try {
            work()
        } finally {
            glancing = false
        }
    }

    fun beginWatch(task: Revisit) {
        task.held = true
        watching = true
    }

    fun endWatch(task: Revisit, failed: Boolean) {
        watching = false
        task.held = false
        if (failed) lookout.giveUp()
    }

    fun rest(now: Double) {
        nextLook = now + REST * (1 shl min(looks++, 4))
    }

    fun restartLooks() {
        looks = 0
        nextLook = .0
    }

    fun reportReturn(now: Double, displaySince: Double, epoch: () -> Long): ReturnLog {
        report?.let { return it }
        // Include the wait for the first permitted picture after display-on.
        val wake = displaySince.isFinite() && displaySince != reported
        reported = displaySince
        reportOf = epoch()
        val cause = if (!wake) "lost" else if (epoch() == 0L) "start" else "wake"
        return ReturnLog(cause, if (wake) displaySince else now, now).also { report = it }
    }

    fun followReturn(now: Double, epoch: () -> Long, listed: Boolean, missing: Boolean): ReturnLog? {
        val search = epoch() to listed
        if (!missing || search != searchOf) {
            searchOf = search
            lookout.renew(now)
        }
        val r = report ?: return null
        if (!r.over(missing, epoch() == reportOf)) return null
        if (!missing) r.back(now, "other")
        report = null
        return r
    }

    private companion object {
        /** The first pause after an independent search, s. */
        const val REST = 20.0
    }
}
