package io.github.haor.overlap

import android.content.Context
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.haor.overlap.core.Accuracy
import io.github.haor.overlap.core.EyeShift
import io.github.haor.overlap.core.LensRecord
import io.github.haor.overlap.core.Live
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.SelfCal
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.quatMatrix
import io.github.haor.overlap.core.sub
import java.io.File
import java.io.IOException
import kotlin.math.sqrt
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Turn off both learning and loading a learned camera model. */
internal const val SELF_CALIBRATION = true

/** Rotation w x y z of a matrix. */
fun wxyz(r: DoubleArray): DoubleArray {
    val trace = r[0] + r[4] + r[8]
    if (trace > 0) {
        val d = 2 * sqrt(1 + trace)
        return doubleArrayOf(d / 4, (r[7] - r[5]) / d, (r[2] - r[6]) / d, (r[3] - r[1]) / d)
    }
    // At half a turn w is zero. Use the largest axis component instead.
    val i = if (r[0] > r[4] && r[0] > r[8]) 0 else if (r[4] > r[8]) 1 else 2
    val j = (i + 1) % 3
    val k = (i + 2) % 3
    val d = 2 * sqrt(1 + r[4 * i] - r[4 * j] - r[4 * k])
    val q = DoubleArray(4)
    q[0] = (r[3 * k + j] - r[3 * j + k]) / d
    q[i + 1] = d / 4
    q[j + 1] = (r[3 * i + j] + r[3 * j + i]) / d
    q[k + 1] = (r[3 * i + k] + r[3 * k + i]) / d
    return q
}

fun matrix(q: DoubleArray) = quatMatrix(doubleArrayOf(q[1], q[2], q[3], q[0]))

internal fun JSONObject.text(key: String, max: Int): String {
    val v = get(key)
    if (v !is String || v.length > max) throw JSONException("invalid $key")
    return v
}

internal fun JSONObject.number(key: String): Double {
    val v = (get(key) as? Number)?.toDouble() ?: throw JSONException("invalid $key")
    if (!v.isFinite() || v < 0) throw JSONException("invalid $key")
    return v
}

internal fun JSONObject.integer(key: String, range: IntRange, default: Int? = null): Int {
    if (!has(key) && default != null) return default
    val v = (get(key) as? Number)?.toDouble() ?: throw JSONException("invalid $key")
    if (v.toInt().toDouble() != v || v.toInt() !in range) throw JSONException("invalid $key")
    return v.toInt()
}

private fun JSONArray.numbers(n: Int): DoubleArray {
    if (length() != n) throw JSONException("wrong vector size")
    return DoubleArray(n) {
        val v = (get(it) as? Number)?.toDouble() ?: throw JSONException("invalid coordinate")
        if (v !in -10000.0..10000.0) throw JSONException("invalid coordinate")
        v
    }
}

fun json(v: DoubleArray) = JSONArray().apply { v.forEach { put(if (it.isFinite()) it else 0.0) } }

/**
 * A base station: as the PC lists it, or at its place in the headset's world. [number] is what the
 * user reads beside it during the measurement, 0: nothing.
 */
class Station(
    val id: String,
    val kind: Int,
    val at: Move,
    val seen: Int = 0,
    internal val number: Int = 0,
) {
    fun json(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("kind", kind)
            .put("p", json(at.p))
            .put("q", json(wxyz(at.r)))
            .put("seen", seen)
            .apply { if (number > 0) put("n", number) }

    companion object {
        fun pose(o: JSONObject): Move {
            val q = o.getJSONArray("q").numbers(4)
            if (q.sumOf { it * it } !in .99..1.01) throw JSONException("invalid rotation")
            return Move(matrix(q), o.getJSONArray("p").numbers(3))
        }

        fun list(a: JSONArray): List<Station> {
            // OpenHouse and Lighthouse 2.0 have at most 16 station slots.
            if (a.length() > 16) throw JSONException("too many stations")
            val ids = HashSet<String>()
            return List(a.length()) {
                val o = a.getJSONObject(it)
                val station =
                    Station(
                        o.text("id", 128),
                        o.integer("kind", 0..2, 0),
                        pose(o),
                        o.integer("seen", 0..Int.MAX_VALUE, 0),
                    )
                if (station.id.isBlank() || !ids.add(station.id))
                    throw JSONException("invalid station id")
                station
            }
        }

        fun json(l: List<Station>) = JSONArray().apply { l.forEach { put(it.json()) } }
    }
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
    val at: Double = bootTime(),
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
    internal val surveyId: Any = Any(),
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

    fun message(
        revision: Long,
        trackingSD: Double?,
        rollback: Boolean = false,
        current: Accuracy? = null,
    ): JSONObject =
        JSONObject()
            .put("t", "a")
            .put("revision", revision)
            .put("room", room)
            .put("from", "camera")
            .put("sd", sd)
            .put("age", bootTime() - at)
            .put("stations", Station.json(stations))
            .apply {
                if (misplaced != null) put("misplaced", misplaced)
                if (trackingSD != null) put("trackingSD", trackingSD)
                if (!rollback) errors(current)
                if (rollback) put("rollback", true)
                if (others.isNotEmpty()) {
                    put("others", JSONArray().apply { others.forEach { put(Station.json(it)) } })
                    put("margin", margin)
                }
            }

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

internal fun JSONObject.errors(accuracy: Accuracy?) {
    if (accuracy == null) return
    put("stationError", accuracy.stationError)
    put("handError", accuracy.handError)
}

data class AllowedPC(val id: String, val name: String)

/** What the app keeps between two starts. */
class Memory(context: Context) : Host.Keys {
    private val file = File(context.filesDir, "memory.json")
    private val data: JSONObject =
        runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())

    private val cameraFile = File(context.noBackupFilesDir, "cameras.bin")
    private val cameraSystem = Build.FINGERPRINT + "/" + Build.DISPLAY
    @Volatile
    var calibration: SelfCal.Estimate? =
        if (SELF_CALIBRATION && cameraFile.exists()) readCamera() else null
        private set

    private fun readCamera(): SelfCal.Estimate? {
        try {
            if (cameraFile.length() <= 8192)
                LensRecord.read(cameraFile.readBytes(), cameraSystem, Device.image)?.let {
                    return it
                }
            android.util.Log.w(TAG, "camera record changed or damaged")
            if (!cameraFile.delete()) android.util.Log.w(TAG, "could not remove camera record")
        } catch (e: IOException) {
            android.util.Log.e(TAG, "could not read camera record", e)
        }
        return null
    }

    /** The cameras of this headset, for each later measurement. A room keeps its own, see Known. */
    @Synchronized
    internal fun saveCamera(fit: SelfCal.Estimate): Boolean {
        if (!SELF_CALIBRATION) return false
        if (calibration === fit) return true
        val part = File(cameraFile.path + ".new")
        try {
            part.writeBytes(LensRecord.bytes(fit, cameraSystem))
            // A crash between these writes may lose a shift but cannot apply it twice.
            if (!put("eyes", null)) return false
            if (!part.renameTo(cameraFile)) throw IOException("camera rename")
            calibration = fit
            return true
        } catch (e: IOException) {
            android.util.Log.e(TAG, "could not save camera record", e)
            return false
        } finally {
            if (part.exists() && !part.delete()) android.util.Log.w(TAG, "camera cleanup failed")
        }
    }

    val id: String
        @Synchronized get() = data.optString("id").ifEmpty { Host.secret(8).also { put("id", it) } }

    /** Record the request before showing it, even if the activity is recreated on refusal. */
    @Synchronized
    internal fun firstEyeRequest() = !data.optBoolean("askedEyes") && put("askedEyes", true)

    @Synchronized
    private fun put(name: String, value: Any?): Boolean {
        val previous = data.opt(name)
        data.put(name, value)
        try {
            val part = File(file.path + ".new")
            part.writeText(data.toString())
            if (!part.renameTo(file)) throw IOException("rename")
            return true
        } catch (e: IOException) {
            data.put(name, previous)
            android.util.Log.e(TAG, "memory is not written", e)
            return false
        }
    }

    private val application = context.applicationContext

    override fun canAsk() = Foreground.visible

    override fun outdated(app: Host.Old) {
        android.os.Handler(application.mainLooper).post {
            android.widget.Toast.makeText(
                    application,
                    if (app == Host.Old.PC) R.string.update_pc else R.string.update_headset,
                    android.widget.Toast.LENGTH_LONG,
                )
                .show()
        }
    }

    private fun pcs() = data.optJSONObject("pcs") ?: JSONObject()

    private fun allowed(list: JSONObject) =
        list
            .keys()
            .asSequence()
            .map { id ->
                AllowedPC(id, list.optJSONObject(id)?.optString("name").orEmpty().ifBlank { "PC" })
            }
            .toList()

    var allowedPCs by mutableStateOf(allowed(pcs()))
        private set

    @Synchronized
    override fun key(pc: String): String? =
        pcs().optJSONObject(pc)?.optString("key")?.takeIf { value ->
            value.startsWith(Host.PREFIX) &&
                value.length == Host.PREFIX.length + 64 &&
                value.drop(Host.PREFIX.length).all { it in '0'..'9' || it in 'a'..'f' }
        }

    // Publish a changed list only after the atomic file replacement succeeds.
    private fun savePCs(next: JSONObject): Boolean {
        if (!put("pcs", next)) return false
        allowedPCs = allowed(next)
        return true
    }

    @Synchronized
    override fun keep(pc: String, name: String, key: String) {
        if (key(pc) == key && pcs().optJSONObject(pc)?.optString("name") == name) return
        val next = JSONObject(pcs().toString())
        next.put(pc, JSONObject().put("name", name).put("key", key))
        if (!savePCs(next)) throw IOException("could not save PC")
    }

    @Synchronized
    override fun forget(pc: String): Boolean {
        if (!pcs().has(pc)) return true
        val next = JSONObject(pcs().toString())
        next.remove(pc)
        return savePCs(next)
    }

    /**
     * How the right eye of this headset differs from the usual one. A system update may bring other
     * camera pictures, so the value belongs to one build. Every measurement checks it again.
     */
    var eyes: EyeShift?
        @Synchronized
        get() {
            if (calibration != null) return null
            val o = data.optJSONObject("eyes") ?: return null
            if (o.optString("system") != cameraSystem) return null
            val v = runCatching { o.getJSONArray("shift").numbers(4) }.getOrNull() ?: return null
            return EyeShift(v[0], v[1], v[2], v[3])
        }
        @Synchronized
        set(v) {
            if (calibration != null) return
            val shift = v?.let { json(doubleArrayOf(it.x, it.y, it.sd, it.roll)) }
            put("eyes", JSONObject().put("system", cameraSystem).put("shift", shift))
        }
}
