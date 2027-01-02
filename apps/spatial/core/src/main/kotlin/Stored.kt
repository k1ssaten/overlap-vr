package io.github.haor.overlap.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.zip.CRC32

/**
 * A measured room as bytes, so that one look is enough after the app has started again. There are
 * no pictures in it: only places, and numbers that describe what is around them. Another form of
 * these bytes gets another number. Version one had station views only.
 */
class Stored(
    val known: Known,
    val floor: Double,
    val headY: Double,
    backdrops: List<List<Backdrop>>,
    /** The answer and the station list, in words of the app. */
    val answer: String,
    rivals: List<BackdropMemory.Rival> = emptyList(),
) {
    // Old files had a limit per station only. Keep their coverage when the sum is large.
    private val points =
        backdrops.sumOf { group -> group.sumOf { it.size } } +
            rivals.sumOf { group -> group.views.sumOf { it.size } }

    private fun limit(views: List<Backdrop>) =
        ViewSet(views.directCount, views.map { it.limit(it.size * MAX_POINTS / points) })

    val backdrops = if (points <= MAX_POINTS) backdrops else backdrops.map(::limit)
    val rivals =
        if (points <= MAX_POINTS) rivals
        else rivals.map { BackdropMemory.Rival(it.at, limit(it.views)) }

    fun bytes(): ByteArray {
        val body = ByteArrayOutputStream()
        DataOutputStream(body).run {
            val form =
                when {
                    rivals.isNotEmpty() -> WITH_RIVALS
                    known.rig.image != ImageSize.PICO -> WITH_IMAGE
                    known.rig.skew != .0 -> 4
                    known.accuracy != null -> 3
                    backdrops.all { it.directCount == it.size } -> 1
                    else -> 2
                }
            writeInt(form)
            if (form >= WITH_IMAGE) put(known.rig.image)
            put(known)
            if (form >= 4) {
                writeDouble(known.rig.skew)
                writeBoolean(known.accuracy != null)
            }
            known.accuracy?.let {
                writeDouble(it.stationError)
                writeDouble(it.handError)
            }
            writeDouble(floor)
            writeDouble(headY)
            writeInt(backdrops.size)
            for (views in backdrops) {
                writeInt(views.size)
                if (form >= 2) writeInt(views.directCount)
                views.forEach { put(it) }
            }
            if (form >= WITH_RIVALS) {
                writeInt(rivals.size)
                for (rival in rivals) {
                    put(rival.at)
                    writeInt(rival.views.size)
                    rival.views.forEach { put(it) }
                }
            }
            val words = answer.toByteArray()
            writeInt(words.size)
            write(words)
        }
        val b = body.toByteArray()
        val all = ByteArrayOutputStream(b.size + 8)
        DataOutputStream(all).run {
            write(b)
            writeLong(CRC32().apply { update(b) }.value)
        }
        return all.toByteArray()
    }

    companion object {
        private const val WITH_IMAGE = 5
        private const val WITH_RIVALS = 6
        private const val STATIONS = 16
        /** The corners of a housing are the longest list. */
        private const val NUMBERS = 1 shl 16
        private const val VIEWS = 64
        private const val PLACES = 4000
        /** Two eyes, each with x, y and the size of the thing. */
        private const val PLACE = 6
        // Each point takes six floats plus its description. Leave room for the survey and poses.
        internal const val MAX_POINTS = 2_500_000 / (MARK + 4 * PLACE)

        /** Null: these are not the bytes of such a room, or not all of them. */
        fun read(all: ByteArray, image: ImageSize = ImageSize.PICO): Stored? =
            try {
                val size = all.size - 8
                if (size < 8) throw IOException("too short")
                val sum = CRC32().apply { update(all, 0, size) }.value
                if (DataInputStream(ByteArrayInputStream(all, size, 8)).readLong() != sum)
                    throw IOException("damaged")
                DataInputStream(ByteArrayInputStream(all, 0, size)).run {
                    val form = readInt()
                    if (form !in 1..WITH_RIVALS) throw IOException("another form")
                    checkImage(image, form >= WITH_IMAGE)
                    val known = known(form, image)
                    val floor = readDouble()
                    val headY = readDouble()
                    val backdrops =
                        List(count(STATIONS)) {
                            val n = count(VIEWS)
                            val direct = if (form == 1) n else count(n)
                            ViewSet(direct, List(n) { backdrop(image) })
                        }
                    val rivals =
                        if (form < WITH_RIVALS) emptyList()
                        else List(count(STATIONS)) {
                            BackdropMemory.Rival(numbers(3), List(count(VIEWS)) { backdrop(image) })
                        }
                    val words = ByteArray(count(1 shl 16)).also(::readFully)
                    Stored(known, floor, headY, backdrops, String(words), rivals)
                }
            } catch (_: IOException) {
                null
            }

        private fun DataInputStream.count(most: Int) =
            readInt().also { if (it !in 0..most) throw IOException("wrong size") }

        private fun DataOutputStream.put(v: DoubleArray) {
            writeInt(v.size)
            v.forEach(::writeDouble)
        }

        private fun DataInputStream.numbers(size: Int? = null) =
            DoubleArray(count(NUMBERS)) { readDouble() }
                .also { if (size != null && it.size != size) throw IOException("wrong size") }

        private fun DataOutputStream.put(v: Double?) = writeDouble(v ?: Double.NaN)

        private fun DataInputStream.optional() = readDouble().takeIf { it.isFinite() }

        private fun DataOutputStream.put(k: Known) {
            put(k.rig.n)
            writeDouble(k.rig.sizeBias)
            writeUTF(k.shape.name)
            put(k.shape.points)
            writeInt(k.bodies.size)
            for (b in k.bodies) {
                put(b.r)
                put(b.p)
            }
            put(k.fat)
            writeDouble(k.squint)
            writeInt(k.seen.size)
            k.seen.forEach(::writeInt)
            put(k.initialVariance)
            put(k.handSpread)
        }

        internal fun DataOutputStream.put(image: ImageSize) {
            writeInt(image.width)
            writeInt(image.height)
            writeDouble(image.stretch)
        }

        internal fun DataInputStream.checkImage(image: ImageSize, tagged: Boolean) {
            val same =
                if (tagged)
                    readInt() == image.width &&
                        readInt() == image.height &&
                        readDouble() == image.stretch
                else image == ImageSize.PICO
            if (!same) throw IOException("different camera image")
        }

        private fun DataInputStream.known(form: Int, image: ImageSize): Known {
            val lens = numbers(33)
            val bias = readDouble()
            val shape = Shape(readUTF(), numbers())
            val bodies = List(count(STATIONS)) { Move(numbers(9), numbers(3)) }
            val fat = numbers(bodies.size)
            val squint = readDouble()
            val seen = List(count(STATIONS)) { count(bodies.size - 1) }
            val variance = optional()
            val hand = optional()
            val skew = if (form >= 4) readDouble() else .0
            val accuracy = if (form >= 4) readBoolean() else form == 3
            return Known(
                Rig(lens, bias, skew, image),
                shape,
                bodies,
                fat,
                squint,
                seen,
                variance,
                hand,
                if (accuracy) Accuracy(readDouble(), readDouble()) else null,
            )
        }

        // Places are in pixels: a float tells them to a thousandth.
        internal fun DataOutputStream.put(b: Backdrop) {
            writeDouble(b.pose.t)
            for (v in listOf(b.pose.r, b.pose.p, b.pose.w, b.pose.v)) put(v)
            writeInt(b.size)
            for (p in b.places) {
                check(p.size == PLACE)
                p.forEach { writeFloat(it.toFloat()) }
            }
            writeInt(b.marks.size)
            write(b.marks)
        }

        internal fun DataInputStream.backdrop(image: ImageSize): Backdrop {
            val pose = Pose(readDouble(), numbers(9), numbers(3), numbers(3), numbers(3))
            val places = List(count(PLACES)) { DoubleArray(PLACE) { readFloat().toDouble() } }
            val marks = ByteArray(count(PLACES * MARK))
            if (marks.size != places.size * MARK) throw IOException("wrong size")
            readFully(marks)
            return Backdrop(pose, places, marks, image)
        }
    }
}
