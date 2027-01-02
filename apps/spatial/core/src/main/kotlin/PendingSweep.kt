package io.github.haor.overlap.core

import io.github.haor.overlap.core.Stored.Companion.backdrop
import io.github.haor.overlap.core.Stored.Companion.checkImage
import io.github.haor.overlap.core.Stored.Companion.put
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** The system of the headset was updated after this measurement: its cameras can be others now. */
class OtherSystem : IOException("different system")

/**
 * A completed sweep that has not yet met a confirmed PC list. The pictures are the two small finder
 * crops only. A different tracking frame must place the room again.
 */
class PendingSweep(
    source: Sightings,
    val count: Int,
    val floor: Double,
    val headY: Double,
    val surroundings: BackdropMemory = source.backdrops,
) {
    // A lens change can run while the guide saves the pair. Read one publication.
    internal class Capture(source: Sightings, val shots: List<List<Spot>>) {
        val rig = source.rig
        val lens = source.calibration?.takeIf { it.verified }
        val shift = source.eyeShift
        val uncertain = source.unverified
    }

    private val capture = source.retained
    private val seasoned = source.seasoned
    private val views = surroundings.saved()

    val complete
        get() = count in 2..MAX_STATIONS && capture.shots.size >= count

    /** Reopen the same groups as the file, without holding on to a running capture. */
    val sight by lazy {
        with(capture) {
            Sightings(rig, saved = shift, calibration = lens, seasoned = seasoned).also { copy ->
                for (group in shots) copy.restore(group)
                copy.restored(uncertain)
                copy.backdrops.keep(surroundings)
            }
        }
    }

    fun write(out: OutputStream, system: String) = with(capture) {
        if (!complete) throw IOException("incomplete sweep")
        DataOutputStream(GZIPOutputStream(out.buffered(), 65536).buffered()).use { d ->
            val tagged = rig.image != ImageSize.PICO
            d.writeInt(if (tagged) FORM else 1)
            if (tagged) d.put(rig.image)
            d.writeUTF(system)
            d.writeInt(count)
            d.writeDouble(floor)
            d.writeDouble(headY)
            d.writeBoolean(seasoned)
            d.writeBoolean(uncertain)
            val camera = lens?.let { LensRecord.bytes(it, system) } ?: byteArrayOf()
            d.writeInt(camera.size)
            d.write(camera)
            if (lens == null) {
                rig.n.forEach(d::writeDouble)
                d.writeDouble(rig.sizeBias)
                d.writeDouble(rig.skew)
            }
            d.writeBoolean(shift != null)
            shift?.let {
                doubleArrayOf(it.x, it.y, it.sd, it.roll, it.scale).forEach(d::writeDouble)
            }
            d.writeInt(shots.size)
            var remaining = MAX_BYTES
            for (group in shots) {
                d.writeInt(group.size)
                for (s in group) {
                    val f = s.detection ?: throw IOException("missing detection")
                    val t = s.sight
                    d.writeInt(t.id)
                    d.writeDouble(t.pose.t)
                    for (v in listOf(t.pose.r, t.pose.p, t.pose.w, t.pose.v)) v.forEach(
                        d::writeDouble
                    )
                    if (f.points.size != Live.POINTS * 2 || t.eyes.size != 2)
                        throw IOException("incomplete detection")
                    d.writeFloat(f.score)
                    f.points.forEach(d::writeFloat)
                    for (patch in t.eyes) {
                        remaining -= patch.rgb.size
                        if (remaining < 0 || patch.rgb.size != 3 * patch.w * patch.h)
                            throw IOException("invalid crop size")
                        d.writeInt(patch.x)
                        d.writeInt(patch.y)
                        d.writeInt(patch.w)
                        d.writeInt(patch.h)
                        d.write(patch.rgb)
                    }
                }
            }
            d.writeInt(views.size)
            for ((position, view) in views) {
                d.writeBoolean(position != null)
                position?.forEach(d::writeDouble)
                d.put(view)
            }
        }
    }

    companion object {
        private const val FORM = 2
        internal const val MAX_STATIONS = 16
        private const val MAX_BYTES = 96 * 1024 * 1024

        private fun Sightings.restore(group: List<Spot>) {
            places += Place(group.first()).also { p -> group.drop(1).forEach { p.take(it) } }
        }

        private fun DataInputStream.bounded(range: IntRange) =
            readInt().also { if (it !in range) throw IOException("invalid sweep size") }

        /**
         * Validate the complete stream, including its checksum, before offering any observations.
         */
        fun read(
            input: InputStream,
            system: String,
            image: ImageSize = ImageSize.PICO,
        ): PendingSweep =
            DataInputStream(GZIPInputStream(input.buffered(), 65536).buffered()).use { d ->
                val form = d.readInt()
                if (form !in 1..FORM) throw IOException("different form")
                d.checkImage(image, form == FORM)
                if (d.readUTF() != system) throw OtherSystem()
                val count = d.bounded(2..MAX_STATIONS)
                val floor = d.readDouble()
                val height = d.readDouble()
                val seasoned = d.readBoolean()
                val uncertain = d.readBoolean()
                fun numbers(n: Int) = DoubleArray(n) { d.readDouble() }
                val length = d.bounded(0..8192)
                val lens =
                    if (length == 0) null
                    else
                        LensRecord.read(ByteArray(length).also(d::readFully), system, image)
                            ?: throw IOException("invalid camera")
                val rig = lens?.rig ?: Rig(numbers(33), d.readDouble(), d.readDouble(), image)
                val shift =
                    if (d.readBoolean())
                        EyeShift(
                            d.readDouble(),
                            d.readDouble(),
                            d.readDouble(),
                            d.readDouble(),
                            d.readDouble(),
                        )
                    else null
                val sight = Sightings(rig, saved = shift, calibration = lens, seasoned = seasoned)
                var remaining = MAX_BYTES
                repeat(d.bounded(2..MAX_STATIONS)) {
                    val group =
                        List(d.bounded(1..Live.KEEP)) {
                            val id = d.readInt()
                            val pose =
                                Pose(d.readDouble(), numbers(9), numbers(3), numbers(3), numbers(3))
                            val find =
                                Find(d.readFloat(), FloatArray(Live.POINTS * 2) { d.readFloat() })
                            val eyes =
                                List(2) {
                                    val x = d.bounded(0 until image.width)
                                    val y = d.bounded(0 until image.height)
                                    val w = d.bounded(1..image.width - x)
                                    val h = d.bounded(1..image.height - y)
                                    val size = w * h * 3
                                    remaining -= size
                                    if (remaining < 0) throw IOException("too many crops")
                                    Patch(x, y, w, h, ByteArray(size).also(d::readFully))
                                }
                            sight
                                .spots(id, pose, listOf(find)) { e, _, _, _, _ -> eyes[e] }
                                .singleOrNull() ?: throw IOException("invalid projection")
                        }
                    sight.restore(group)
                }
                sight.restored(uncertain)
                var left = Stored.MAX_POINTS
                repeat(d.bounded(0..512)) {
                    val at = if (d.readBoolean()) numbers(3) else null
                    val backdrop = d.backdrop(image)
                    left -= backdrop.size
                    if (left < 0) throw IOException("too many points")
                    if (at == null) sight.backdrops.add(backdrop)
                    else sight.backdrops.add(at, backdrop)
                }
                if (d.read() != -1) throw IOException("trailing data")
                PendingSweep(sight, count, floor, height)
            }
    }
}
