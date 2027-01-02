package io.github.haor.overlap.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.zip.CRC32

/** The two placements of each station let a later survey check the layout and align the worlds. */
class AnchorBaseline(
    val room: String,
    val stations: List<Station>,
    val uncertain: Boolean,
    val shape: String?,
    val id: UUID?,
    private val trial: AnchorTrial,
    private val measuredMs: Long,
    val restored: Boolean = false,
) {
    class Station(val id: String, val kind: Int, val listed: Move, val at: Move)

    /** Only the optical placement changed. The anchor and its time still refer to this visit. */
    fun withStations(stations: List<Station>, uncertain: Boolean, shape: String?) =
        AnchorBaseline(room, stations, uncertain, shape, id, trial, measuredMs, restored)

    fun between(next: Map<String, Move>): Move? {
        val pairs = stations.mapNotNull { s -> next[s.id]?.let { s.at to it } }
        if (pairs.size < 2) return null
        return settle(pairs.map { it.first }, pairs.map { it.second })
    }

    class Observation(
        private val time: String,
        private val map: String,
        val guess: AnchorTrial.Guess,
        private val age: String,
    ) {
        fun compare(source: String, by: Move?, head: Move): String {
            val line = "anchor vs $source +$time sameMap=$map"
            if (by == null) return "$line hand=n/a mapHand=n/a $age incomparable"
            fun error(move: Move?) = difference(move, by, head)
            return "$line hand=${error(guess.anchor)} mapHand=${error(guess.map)} $age"
        }
    }

    // A surviving reader may still have a map ID, but we cannot tie it to this file.
    fun sameMap(row: AnchorReading?) = if (restored) null else row?.sameMap

    fun observe(row: AnchorReading, local: Move?, time: String, nowMs: Long): Observation {
        val map = sameMap(row)
        val age = if (nowMs >= measuredMs) "${(nowMs - measuredMs) / 1000}s" else "unknown"
        return Observation(
            time,
            map?.toString() ?: "unknown",
            trial.compare(row, local, map),
            "restored=$restored age=$age",
        )
    }

    fun save(file: File, note: (String) -> Unit) {
        val part = File(file.path + ".new")
        try {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).run {
                writeInt(FORM)
                writeLong(measuredMs)
                writeUTF(room)
                writeBoolean(uncertain)
                writeUTF(shape.orEmpty())
                writeInt(stations.size)
                for (s in stations) {
                    writeUTF(s.id)
                    writeInt(s.kind)
                    put(s.listed)
                    put(s.at)
                }
                writeBoolean(id != null)
                if (id != null) {
                    writeLong(id.mostSignificantBits)
                    writeLong(id.leastSignificantBits)
                }
                for (pose in listOf(trial.first, trial.stationary)) {
                    writeBoolean(pose != null)
                    if (pose != null) put(pose)
                }
                writeLong(CRC32().apply { update(bytes.toByteArray()) }.value)
            }
            part.writeBytes(bytes.toByteArray())
            if (!part.renameTo(file)) throw IOException("rename")
        } catch (_: IOException) {
            note("anchor baseline write failed")
            if (part.exists() && !part.delete()) note("anchor baseline cleanup failed")
        }
    }

    companion object {
        private const val FORM = 1

        fun difference(by: Move?, truth: Move, head: Move): String {
            val e = handError(by ?: return "n/a", truth, head)
            return "%.1fmm/%.2fdeg".format(Locale.ROOT, e.mm, e.yaw)
        }

        private fun DataOutputStream.put(pose: Move) {
            pose.r.forEach(::writeDouble)
            pose.p.forEach(::writeDouble)
        }

        private fun DataInputStream.pose(): Move {
            val r = DoubleArray(9) { readDouble().also { require(it in -1.01..1.01) } }
            val p = DoubleArray(3) { readDouble().also { require(it in -10000.0..10000.0) } }
            return Move(r, p)
        }

        fun load(file: File, note: (String) -> Unit): AnchorBaseline? {
            if (!file.exists()) return null
            try {
                require(file.length() in 12..32768)
                val bytes = file.readBytes()
                val sum = CRC32().apply { update(bytes, 0, bytes.size - 8) }.value
                return DataInputStream(ByteArrayInputStream(bytes)).run {
                    require(readInt() == FORM)
                    val measured = readLong().also { require(it > 0) }
                    val room = readUTF().also { require(it.isNotBlank()) }
                    val uncertain = readBoolean()
                    val shape = readUTF().ifEmpty { null }
                    val stations =
                        List(readInt().also { require(it in 2..16) }) {
                            val name =
                                readUTF().also { require(it.isNotBlank() && it.length <= 128) }
                            val kind = readInt().also { require(it in 0..2) }
                            Station(name, kind, pose(), pose())
                        }
                    require(stations.distinctBy { it.id }.size == stations.size)
                    val id = if (readBoolean()) UUID(readLong(), readLong()) else null
                    fun optional() = if (readBoolean()) pose() else null
                    val trial = AnchorTrial(optional(), optional())
                    require(readLong() == sum && available() == 0)
                    require(id != UUID(0, 0) && (id != null || trial.first == null))
                    AnchorBaseline(room, stations, uncertain, shape, id, trial, measured, true)
                }
            } catch (_: IOException) {
                note("anchor baseline read failed")
            } catch (_: IllegalArgumentException) {
                note("anchor baseline invalid")
            }
            if (!file.delete()) note("anchor baseline cleanup failed")
            return null
        }
    }
}
