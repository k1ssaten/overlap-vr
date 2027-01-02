package io.github.haor.overlap

import io.github.haor.overlap.core.BackdropMemory
import io.github.haor.overlap.core.Cue
import io.github.haor.overlap.core.Guide
import io.github.haor.overlap.core.Measured
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Progress
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.Spotted
import io.github.haor.overlap.core.Target

/** Only a new completed sweep distinguishes the second failure from the first one. */
internal fun stationCheck(
    checking: Boolean,
    failed: Boolean,
    measuredAgain: Boolean,
    rejection: Rejection? = null,
) =
    when {
        failed && rejection == Rejection.ACCURACY -> if (measuredAgain) "accuracy_again" else "accuracy"
        failed && measuredAgain -> "again"
        failed -> "failed"
        checking -> "busy"
        else -> ""
    }

/** A closed sweep. A null placement leaves the guide's refusal in force. */
class Final(val progress: Progress?, val sight: Sightings?)

/** Finds the stations in the world of the head poses. */
interface Measure : AutoCloseable {
    /** What is known now. */
    fun progress(): Progress

    /** Removed places can earn a new look, but cannot participate in the fit. */
    fun excluded(): List<Spotted> = emptyList()

    /** The first solve on the replacement starts from its retained views alone. */
    fun replace(next: Sightings): Unit = error("This measurement has no camera pictures")

    /** The PC has told the stations, or others than before. Null: go on without a list. */
    fun learn(list: List<Station>?)

    /**
     * [p] is the answer that qualified, or null before a refusal. Ask again while the headset
     * fits a first lens to all the pictures.
     */
    fun complete(p: Progress?): Final? = Final(p, null)

    /** What stands around the stations, as far as the pictures have shown it. */
    fun surroundings(): BackdropMemory? = null

    /** The numbers behind the answer, for the log. */
    fun report(): List<String>

    /** Pictures come and the networks are loaded. Before that nothing can be found. */
    val ready: Boolean
        get() = true

    /** A sleep can end either worker between two checks by the guide. */
    val ended: Boolean
        get() = false

    /** A lasting problem, or null. */
    val problem: String?
}

/** The guide puts the current target first. Only a fit ties a bar to a station name. */
internal fun partsOf(cue: Cue, list: List<Station>?, p: Progress): List<Pair<String, Double>> =
    if (list == null || p.stations.isEmpty())
        cue.targets.sortedByDescending { it.part }.mapIndexed { k, t -> "$k" to t.part }
    else
        list.zip(p.stations) { station, measured ->
            station.id to (cue.targets.firstOrNull { near(it.at, measured.body) }?.part ?: 0.0)
        }

/**
 * Only stations with pictures have an outline. All use the shape chosen by the joint fit. A part
 * below 1 belongs to a station that was seen, but whose look was not completed. [looks] has the
 * looks that the guide has counted. When the answer comes after the guide, [done] has the places
 * that it has called measured, and the pictures tell about the others. An answer always has two
 * complete looks.
 */
fun bodiesOf(
    p: Progress,
    looks: List<Target>? = null,
    done: List<Station>? = null,
): List<Target> {
    val seen = p.stations.filter { it.seen > 0 }
    val pair = seen.sortedByDescending { it.seen }.take(2)
    val told by lazy { done ?: Hub.places }
    fun whole(s: Measured) =
        s in pair || s.seen >= Guide.PICTURES || told.any { near(it.at, s.at) }
    return seen.map { s ->
        val part =
            if (looks != null) looks.find { near(it.at, s.body) }?.part ?: .0
            else if (whole(s)) 1.0 else .5
        Target(s.body, part.coerceAtLeast(.01), true, p.shape)
    }
}

internal fun countOf(targets: List<Target>, listed: Int?): Count {
    val full = targets.count { it.part >= 1 }
    val seen = targets.count { it.outlined || it.part >= 1 }
    return Count(full, maxOf(listed ?: 0, seen), listed != null)
}

/**
 * The count that the user sees. A station that is done shows at once. That one has to be measured
 * again, or is gone, shows only when it lasts: a picture that fails must not make the marks blink.
 */
internal class SteadyCount {
    private var shown = Count(0, 0)
    private var less = Double.NaN

    fun at(time: Double, now: Count): Count {
        if (now.done >= shown.done && now.all >= shown.all) less = Double.NaN
        else {
            if (less.isNaN()) less = time
            if (time - less < LASTS)
                return shown.copy(done = maxOf(shown.done, now.done), all = maxOf(shown.all, now.all)).also { shown = it }
            less = Double.NaN
        }
        shown = now
        return now
    }

    private companion object {
        const val LASTS = 1.0
    }
}

/** The answer in the form of the link: the places of all listed stations. */
fun answerOf(layout: List<Station>, p: Progress) =
    layout.zip(p.stations) { s, m -> Station(s.id, s.kind, Move(m.at.r, m.at.p), m.seen) }

/** The same for the other orders of the stations that fit nearly as well. */
fun othersOf(layout: List<Station>, p: Progress) =
    p.others.take(3).map { o -> layout.zip(o) { s, m -> Station(s.id, s.kind, m) } }
