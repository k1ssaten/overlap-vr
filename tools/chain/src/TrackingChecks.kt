package io.github.haor.overlap

import io.github.haor.overlap.core.*
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

// A pose provider may change quaternion signs even when the turn is smooth.
// The camera uses angular velocity to predict the pose during sensor readout.
private fun continuousTurn() {
    val track = PoseTrack()
    for (i in 0..20) {
        val t = i * .01
        val sign = if (i < 10) 1.0 else -1.0
        track.add(t, vec(t, .0, .0), doubleArrayOf(.0, sign * sin(t), .0, sign * cos(t)))
    }
    val pose = checkNotNull(track.at(.1))
    check(norm(sub(pose.w, vec(.0, 2.0, .0))) < .001)
    check(norm(sub(pose.v, vec(1.0, .0, .0))) < .001)
}

// T4. Exercise the path from finder coordinates to both crops, before
// any synthetic outline can help. A partial second eye must not create a sight.
private fun clippedStation() {
    val lens = DoubleArray(33)
    for (eye in listOf(0, 9)) {
        lens[eye] = 800.0
        lens[eye + 1] = 800.0
        lens[eye + 2] = PW * .5
        lens[eye + 3] = PH * STRETCH * .5
    }
    lens[27] = .08
    val sight = Sightings(Rig(lens, 1.0, image = ImageSize.PICO))
    val pose = Pose(.0, Move.NONE.r, Move.NONE.p, DoubleArray(3), DoubleArray(3))
    val cropped = mutableListOf<Int>()
    fun seen(x: Double, radius: Double, score: Float = .95f): List<Spot> {
        val xy = FloatArray(2 * Live.POINTS)
        for (k in 0 until Live.POINTS) {
            val a = k * PI / 4
            val r = if (k < 3) .0 else radius
            xy[2 * k] = (x + r * cos(a)).toFloat()
            xy[2 * k + 1] = (PH * .5 + r * sin(a) / STRETCH).toFloat()
        }
        return sight.spots(1, pose, listOf(Find(score, xy))) { eye, u, v, w, h ->
            cropped += eye
            check(u >= 0 && v >= 0 && u + w <= PW && v + h <= PH)
            Patch(u, v, w, h, ByteArray(w * h * 3))
        }
    }
    val centre = PW * .5
    check(seen(centre, 20.0, .1f).isEmpty())
    check(seen(centre, .5).isEmpty())
    check(cropped.isEmpty())
    check(seen(-30.0, 20.0).isEmpty() && cropped == listOf(0))
    val spot = seen(centre, 20.0).single()
    check(spot.z in 1.9..2.2 && norm(sub(spot.r, vec(.0, .0, -1.0))) < .001)
    val (left, right) = spot.sight.eyes
    check(left.holds(810.0, 614.0, 814.0, 618.0))
    val shift = (left.x + left.w * .5) - (right.x + right.w * .5)
    check(shift in 29.0..34.0)
}

fun main() {
    continuousTurn()
    clippedStation()
}
