package io.github.haor.overlap

import android.os.Build
import android.util.Log
import io.github.haor.overlap.core.Housing
import io.github.haor.overlap.core.Known
import io.github.haor.overlap.core.Live
import io.github.haor.overlap.core.OtherSystem
import io.github.haor.overlap.core.PendingSweep
import io.github.haor.overlap.core.Stored
import io.github.haor.overlap.core.directCount
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Older rooms have only the views used by the fit. */
internal fun List<Station>.confirmedViews(field: ((String) -> Any?)?): Map<String, Int> {
    if (field == null) return emptyMap()
    return buildMap {
        for (station in this@confirmedViews) {
            val views = field(station.id) as? Int ?: continue
            if (station.seen == 0 && views in 1..Live.KEEP) put(station.id, views)
        }
    }
}

/** A room may be the same after a list reorder, never after a replacement. */
internal fun Survey.housingFor(list: List<Station>): Housing? {
    val prior = known.housing ?: return null
    if (list.size < 2 || fit.list.size != list.size) return null
    fun ids(stations: List<Station>) = stations.associate { it.id to it.kind }
    val next = ids(list)
    return prior.takeIf { next.size == list.size && next == ids(fit.list) }
}

/** Optional JSON fields. A legacy room or a damaged vote still has a usable survey. */
internal fun Known.readHousing(field: (String) -> Any?): Known {
    val shell = field("housing") as? String ?: return this
    if (shell.substringBefore('.') != shape.generation) return this
    val odds = (field("housingLogOdds") as? Number)?.toDouble()
    return Housing.read(shell, odds)?.let(::withHousing) ?: this
}

internal fun Housing.writeFields(put: (String, Any) -> Unit) {
    put("housing", name)
    put("housingLogOdds", logOdds)
}

/**
 * The last measured room, so that one look is enough after the next start. It stays in the folder
 * of this app: no other app can read it, and it is never sent.
 */
internal object Remembered {
    private val file
        get() = File(Hub.context.filesDir, "room.bin")

    private val waiting by lazy {
        WaitingRoom(
            Hub.context.noBackupFilesDir,
            Build.FINGERPRINT + "/" + Build.DISPLAY,
            Device.image,
            file,
        )
    }

    private val worker =
        Executors.newSingleThreadExecutor { work ->
            Thread(work, "room file").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }

    // Only the file worker changes this identity. A limited fit can leave a different,
    // exact room on disk. Withdrawing the fit must preserve that room.
    private var installed: VisitStart? = null

    fun withdraw(visit: VisitStart) =
        worker.execute {
            if (installed === visit) {
                installed = null
                clearPending()
                remove()
            }
        }

    fun savePending(s: PendingSweep, visit: VisitStart, complete: (Boolean) -> Unit) =
        worker.execute {
            try {
                waiting.save(s)
                installed = visit
                complete(true)
            } catch (e: IOException) {
                Log.e(TAG, "could not save the pending survey", e)
                complete(false)
            }
        }

    private fun clearPending() {
        try {
            waiting.clear()
        } catch (e: IOException) {
            Log.e(TAG, "could not clear the pending survey", e)
        }
    }

    fun save(s: Survey, visit: VisitStart, complete: (Boolean) -> Unit) =
        worker.execute {
            // A room without surroundings can still be placed by two fresh station views.
            try {
                if (waiting.saveRoom(s.stored())) {
                    installed = visit
                    Hub.note("the room is remembered: %d kB".format(file.length() / 1000))
                } else {
                    installed = null
                    Hub.note("limited measurement in use, exact room kept")
                }
            } catch (e: IOException) {
                Log.e(TAG, "the room is not remembered", e)
                complete(false)
                return@execute
            }
            complete(true)
        }

    /** The stations do not stand there any more. */
    fun forget() =
        worker.execute {
            installed = null
            clearPending()
            remove()
        }

    private fun remove() {
        if (file.exists() && !file.delete()) Log.e(TAG, "could not remove the remembered room")
    }

    /** [outdated]: there was a room, and an update of the system has ended its use. */
    fun load(pending: (PendingSweep) -> Unit, outdated: () -> Unit, use: (Survey) -> Unit) =
        worker.execute {
            try {
                waiting.load()?.let {
                    pending(it)
                    return@execute
                }
            } catch (e: IOException) {
                Log.e(TAG, "cannot restore the pending survey", e)
                // A failure to remove an obsolete crop file cannot invalidate a complete room.
            }
            val there = file.exists()
            val begun = bootTime()
            val s =
                try {
                    waiting.readRoom(::survey)
                } catch (e: IOException) {
                    Log.e(TAG, "no remembered room", e)
                    null
                } catch (e: JSONException) {
                    Log.e(TAG, "no remembered room", e)
                    null
                }
            if (s != null) {
                use(s)
                Hub.note(
                    "a room is known from before: %d views, read in %.2f s, direct=%s"
                        .format(
                            s.backdrops.sumOf { it.size },
                            bootTime() - begun,
                            s.backdrops.joinToString("/") { it.directCount.toString() },
                        )
                )
                return@execute
            }
            remove()
            if (there) Hub.note("the remembered room is of no use here")
            if (waiting.outdated) {
                outdated()
                Hub.note("the system has changed since the last measurement")
            }
        }

    private fun Survey.stored() =
        Stored(
            known,
            floor,
            headY,
            backdrops,
            JSONObject()
                .put("system", Build.DISPLAY)
                .put("list", Station.json(fit.list))
                .put("stations", Station.json(fit.stations))
                .apply {
                    stationary?.let {
                        put(
                            "stationary",
                            JSONObject().put("p", json(it.p)).put("q", json(wxyz(it.r))),
                        )
                    }
                }
                .apply {
                    if (fit.confirmed.isNotEmpty()) put("confirmed", JSONObject(fit.confirmed))
                }
                .apply { fit.misplaced?.let { put("misplaced", it) } }
                .put("others", JSONArray().apply { fit.others.forEach { put(Station.json(it)) } })
                .put("margin", fit.margin)
                .put("sd", fit.sd)
                .apply { known.housing?.writeFields { key, value -> put(key, value) } }
                .toString(),
            rivals,
        )

    private fun survey(s: Stored): Survey? {
        val o = JSONObject(s.answer)
        if (o.getString("system") != Build.DISPLAY) throw OtherSystem()
        val list = Station.list(o.getJSONArray("list"))
        val stations = Station.list(o.getJSONArray("stations"))
        val others =
            o.getJSONArray("others").let { a ->
                List(a.length()) { Station.list(a.getJSONArray(it)) }
            }
        val count = stations.size
        if (
            count < 2 ||
                s.known.bodies.size != count ||
                s.backdrops.size != count ||
                others.any { it.size != count }
        )
            return null
        val fit =
            Found(
                "",
                stations,
                others,
                o.getDouble("margin"),
                list,
                o.getDouble("sd"),
                misplaced = o.opt("misplaced") as? String,
                confirmed = stations.confirmedViews(o.optJSONObject("confirmed")?.let { it::opt }),
                at = bootTime(),
            )
        val frame =
            try {
                o.optJSONObject("stationary")?.let { Station.pose(it) }
            } catch (_: JSONException) {
                Hub.note("invalid stationary frame in saved room")
                null
            }
        return Survey(fit, s.known.readHousing(o::opt), s.floor, s.headY, s.backdrops, frame, s.rivals)
    }
}
