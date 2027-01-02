package io.github.haor.overlap.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** A station below the last row of the original camera must survive a save and reload. */
internal fun squareCamera() {
    val image = ImageSize(1728, 1728, 1.0)
    val n = DoubleArray(33)
    for (i in listOf(0, 9)) {
        n[i] = 1170.0
        n[i + 1] = 1170.0
        n[i + 2] = 864.0
        n[i + 3] = 864.0
    }
    n[21] = -.032
    n[27] = .064
    n[31] = .002
    n[32] = .006
    val rig = Rig(n, 1.0, .001, image)
    check(abs(rig.late(864.0, 1296.0, 1) - .002) < 1e-12)
    val shifted = EyeShift(1.0, 2.0, .1).applyTo(rig)
    check(shifted.image == image && shifted.skew == rig.skew)
    val pose = Pose(.0, Move.NONE.r, Move.NONE.p, DoubleArray(3), DoubleArray(3))
    val gray =
        Backdrops(rig).view(pose) { eye, x, y, w, h ->
            check(x == 0 && w == 1728 && y + h <= 1728)
            Patch(x, y, w, h, ByteArray(w * h * 3) { (y / 56 + eye).toByte() })
        }
    check(gray.eyes.map { it.v.last() } == listOf(30f, 31f))

    val sight = Sightings(rig)
    val points = FloatArray(22)
    for (j in 0..10) {
        val a = j * PI / 4
        points[2 * j] = 864f + if (j < 3) 0f else (30 * cos(a)).toFloat()
        points[2 * j + 1] = 1470f + if (j < 3) 0f else (30 * sin(a)).toFloat()
    }
    repeat(24) { id ->
        val r = rot(.0, if (id < 12) .0 else PI, .0)
        val p = Pose(id * .35, r, pose.p, pose.w, pose.v)
        val spots =
            sight.spots(id, p, listOf(Find(.95f, points))) { _, x, y, w, h ->
                check(y > PH && y + h <= image.height)
                Patch(x, y, w, h, ByteArray(w * h * 3))
            }
        check(spots.size == 1)
        sight.take(spots)
    }
    val sweep = PendingSweep(sight, 2, .0, 1.6)
    val bytes = ByteArrayOutputStream().also { sweep.write(it, "test") }.toByteArray()
    check(
        runCatching { PendingSweep.read(bytes.inputStream(), "test", ImageSize.PICO) }.exceptionOrNull()
            is IOException
    )
    val loaded = PendingSweep.read(bytes.inputStream(), "test", image)
    check(loaded.complete && loaded.sight.rig.image == image && loaded.sight.rig.n.contentEquals(n))

    val shape = Shape("box", DoubleArray(24))
    val known = Known(rig, shape, listOf(Move.NONE), doubleArrayOf(.0), .0)
    val stored = Stored(known, .0, 1.6, emptyList(), "").bytes()
    check(Stored.read(stored, ImageSize.PICO) == null)
    check(Stored.read(stored, image)?.known?.rig?.image == image)
}
