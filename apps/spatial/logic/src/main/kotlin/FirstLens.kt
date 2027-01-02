package io.github.haor.overlap

import io.github.haor.overlap.core.BackdropMemory
import io.github.haor.overlap.core.LensSurvey
import io.github.haor.overlap.core.Progress
import io.github.haor.overlap.core.SelfCal
import io.github.haor.overlap.core.Sightings
import java.util.concurrent.ExecutorService

/**
 * An already qualified answer waits this long for the lens at most, s. On a warm headset the
 * fit of 48 pictures takes 4 to 5 s and the new placement about as long. A hot one is slower, and
 * the answer without this lens can be 30 mm off or show the wrong housing.
 */
private const val CLOSING = 20.0

/**
 * The end of a visit without a stored lens. One prefix of the first sweep can move both stations by
 * 30 mm, so the answer waits for the fit of all pictures. The cameras are closed. Each of the three
 * steps has a thread of its own, and nothing that is ready waits for the next step to be stored:
 * the user can go on, leave, or take the headset off at any time.
 */
class FirstLens(
    /** Null if the guide has no answer to fall back on. */
    private val first: Progress?,
    private val sight: Sightings,
    /** The pictures of the visit belong to this worker. */
    private val worker: ExecutorService,
    private val awake: () -> Boolean,
    private val keep: (SelfCal.Estimate) -> Unit,
    /** The answer from the same pictures through another lens. Null: it is not better. */
    private val place: (Sightings) -> Progress?,
    private val clock: () -> Double,
    private val note: (String) -> Unit,
    private val surroundingsFailed: (Exception) -> Unit,
) {
    private class Fitted(val views: LensSurvey, val lens: SelfCal.Estimate?)

    private val since = clock()
    @Volatile private var fitted: Fitted? = null
    @Volatile private var result: Final? = null

    /** The solver has something to do here. */
    val ready
        get() = fitted != null && result == null

    /** On the worker, after the fit of all [views]. A prefix of them can have a lens as well. */
    fun fitted(views: LensSurvey, lens: SelfCal.Estimate?, prefix: SelfCal.Estimate?) {
        (lens ?: prefix?.takeIf { it.verified })?.let(keep)
        fitted = Fitted(views, lens)
    }

    /** On the thread of the solver, which owns the places in [sight]. */
    fun solve() {
        val (views, lens) = fitted?.let { it.views to it.lens } ?: return
        fun surround(target: Sightings) =
            worker.submit {
                try {
                    views.remember(target, active = awake)
                } catch (e: Exception) {
                    surroundingsFailed(e)
                }
            }
        val trial = lens?.let(sight::recalibrated)
        // This is ready long before the placement.
        val around = trial?.let(::surround)
        val better = trial?.let(place)
        around?.get()
        if (better == null) surround(sight).get()
        note(
            "first lens: %s after %.1f s"
                .format(if (better != null) "all pictures" else "kept", clock() - since)
        )
        result = if (better != null) Final(better, trial) else Final(first, sight)
    }

    /** On the thread of the guide. Null: ask again. [seen] has what stood around the stations. */
    fun answer(seen: BackdropMemory?): Final? {
        result?.let {
            return it
        }
        if (first == null || clock() - since < CLOSING) return null
        note("first lens: too late")
        // The cameras are closed. Another look must not lose what they have shown.
        seen?.let(sight.backdrops::keep)
        // The solver can go on with older pictures. Only the first progress qualified.
        return Final(first, sight)
    }
}
