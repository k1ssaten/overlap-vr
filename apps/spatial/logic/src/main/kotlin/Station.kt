package io.github.haor.overlap

import io.github.haor.overlap.core.Live
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.sub

/**
 * A base station: as the PC lists it, or at its place in the headset's world. [number] is what the
 * user reads beside it during the measurement, 0: nothing.
 */
class Station(
    val id: String,
    val kind: Int,
    val at: Move,
    val seen: Int = 0,
    val number: Int = 0,
) {
    companion object
}

/**
 * Where the stations were found, and in which world of the headset. others: the same places with
 * the names in another order, which fit worse by margin. list: what the PC told at that time.
 */
class Found(
    val room: String,
    val stations: List<Station>,
    val others: List<List<Station>> = emptyList(),
    val margin: Double = 0.0,
    val list: List<Station> = emptyList(),
    val sd: Double = 0.0,
    val at: Double,
    /** The stations as they really stand, for the picture. */
    val bodies: List<Target> = emptyList(),
    /** The error to expect at a hand of the user, m. */
    val hand: Double? = null,
    /** See [io.github.haor.overlap.core.Sightings.seasoned]. */
    val seasoned: Boolean = false,
    /** ID left out of the placement because its listed position disagrees with the survey. */
    val misplaced: String? = null,
    /** Views that confirm a listed place for display only. The solver did not use them. */
    val confirmed: Map<String, Int> = emptyMap(),
    /** In-memory identity of this survey, through changes of tracking frame and recall. */
    val surveyId: Any = Any(),
) {
    /** The pictures cannot tell in which order the names belong to the places. */
    val uncertain
        get() = others.isNotEmpty() && margin < Live.PLAIN

    /**
     * The names of the stations at these places. SteamVR can list them in another order than at the
     * time of the measurement. In a symmetric room the PC finds out which name belongs where.
     */
    fun namesAt(places: List<DoubleArray>) =
        if (others.isNotEmpty()) emptyList()
        else places.mapNotNull { p -> stations.firstOrNull { norm(sub(it.at.p, p)) < .5 }?.id }

    /** The same answer after the world of the headset has moved. */
    fun moved(room: String, by: Move) =
        Found(
            room,
            stations.map { Station(it.id, it.kind, by * it.at, it.seen) },
            others.map { o -> o.map { Station(it.id, it.kind, by * it.at, it.seen) } },
            margin,
            list,
            sd,
            at,
            bodies.map { Target(by * it.at, it.part, it.known, it.shape) },
            hand,
            seasoned,
            misplaced,
            confirmed,
            surveyId,
        )
}

/** Two places nearer than this belong to one station, m. */
private const val SAME = .5

fun near(a: Move, b: Move) = norm(sub(a.p, b.p)) < SAME

/**
 * How many stations are measured, and how many are known. Only the SteamVR that runs now can tell
 * how many there are ([listed]). Without it one is known when it has been seen, and nobody says
 * how many are left.
 */
data class Count(val done: Int, val all: Int, val listed: Boolean = false)

/**
 * The stations for the picture and the number in the window. An incomplete look helps the fit, but
 * the user has not been told that this station is measured.
 */
val Found.shown
    get() =
        stations.map { s ->
            val open = bodies.any { it.part < 1 && near(it.at, s.at) }
            val views = confirmed[s.id]
            when {
                open -> Station(s.id, s.kind, s.at)
                s.seen == 0 && views != null -> Station(s.id, s.kind, s.at, views)
                else -> s
            }
        }

val Found.count
    get() = Count(shown.count { it.seen > 0 }, list.size, true)
