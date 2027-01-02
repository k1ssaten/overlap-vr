package io.github.haor.overlap.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.zip.CRC32

/** One device's camera fit. No room, account, pose, descriptor or image goes in this file. */
object LensRecord {
    // Change this when the rectification convention or the order of the parameters changes.
    private const val FORM = 3

    fun bytes(fit: SelfCal.Estimate, system: String): ByteArray {
        require(fit.verified)
        val out = ByteArrayOutputStream()
        DataOutputStream(out).run {
            writeInt(FORM)
            writeUTF(system)
            writeInt(fit.rig.image.width)
            writeInt(fit.rig.image.height)
            writeDouble(fit.rig.image.stretch)
            fit.rig.n.forEach(::writeDouble)
            writeDouble(fit.rig.sizeBias)
            writeDouble(fit.skew)
            // The sign of the correlation between mounting and optical centre matters.
            for ((i, row) in fit.covariance.withIndex()) for (j in 0..i) writeDouble(row[j])
            writeDouble(fit.spread)
            writeDouble(fit.originSD)
            writeDouble(fit.directionSD)
            writeDouble(fit.before)
            writeDouble(fit.after)
            writeInt(fit.used)
            writeInt(fit.held)
            writeLong(fit.visitId)
            writeLong(CRC32().apply { update(out.toByteArray()) }.value)
        }
        return out.toByteArray()
    }

    /** A change of system or projection invalidates all corrections, including the eye shift. */
    fun read(
        bytes: ByteArray,
        system: String,
        image: ImageSize = ImageSize.PICO,
    ): SelfCal.Estimate? {
        if (bytes.size < 8) return null
        val checksum = CRC32().apply { update(bytes, 0, bytes.size - 8) }.value
        return try {
            DataInputStream(ByteArrayInputStream(bytes)).run {
                if (
                    readInt() != FORM ||
                        readUTF() != system ||
                        readInt() != image.width ||
                        readInt() != image.height ||
                        readDouble() != image.stretch
                )
                    return null
                val n = DoubleArray(33) { readDouble() }
                val bias = readDouble()
                val skew = readDouble()
                val covariance = Array(34) { DoubleArray(34) }
                for (i in covariance.indices) for (j in 0..i) {
                    val v = readDouble()
                    if (!v.isFinite()) return null
                    covariance[i][j] = v
                    covariance[j][i] = v
                }
                if (cholesky(DoubleArray(34 * 34) { covariance[it / 34][it % 34] }, 34) == null)
                    return null
                val spread = readDouble()
                val position = readDouble()
                val direction = readDouble()
                val before = readDouble()
                val after = readDouble()
                val used = readInt()
                val held = readInt()
                val visitId = readLong()
                if (
                    readLong() != checksum ||
                        available() != 0 ||
                        !n.all(Double::isFinite) ||
                        listOf(n[0], n[1], n[9], n[10], n[27], bias).any {
                            !it.isFinite() || it <= 0
                        } ||
                        !skew.isFinite() ||
                        !(spread >= 0 && spread < SelfCal.SPREAD) ||
                        !position.isFinite() ||
                        position < 0 ||
                        !direction.isFinite() ||
                        direction < 0 ||
                        !after.isFinite() ||
                        after < 0 ||
                        !(before >= .0) ||
                        used < 24 ||
                        held < 6
                )
                    return null
                SelfCal.Estimate(
                    Rig(n, bias, skew, image),
                    skew,
                    covariance,
                    spread,
                    position,
                    direction,
                    before,
                    after,
                    used,
                    held,
                    SelfCal.Decision.REFIT,
                    visitId = visitId,
                )
            }
        } catch (_: IOException) {
            null
        }
    }
}
