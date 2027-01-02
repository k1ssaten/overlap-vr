package io.github.haor.overlap.core

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

internal fun stereoShift() {
    val n = DoubleArray(33)
    for (eye in listOf(0, 9)) {
        n[eye] = 800.0
        n[eye + 1] = 800.0
        n[eye + 2] = PW / 2.0
        n[eye + 3] = PH * STRETCH / 2
    }
    n[27] = .06
    val rig = Rig(n, 1.0, image = ImageSize.PICO)
    val pose = Pose(0.0, Move.NONE.r, Move.NONE.p, DoubleArray(3), DoubleArray(3))
    val at = vec(0.0, 0.0, -2.0)
    val rgb = Random(4251).nextBytes(96 * 96 * 3)
    val left = Patch(PW / 2 - 48, PH / 2 - 48, 96, 96, rgb)
    // At 2 m the nominal disparity is 24 pixels. Move the image independently of it.
    for (dx in listOf(-12, 0, 12)) {
        val saved = EyeShift(if (dx > 0) -9.0 else 9.0, 0.0, .2)
        val stereo = Stereo(rig, saved)
        val flat = Patch(left.x, left.y, 96, 96, ByteArray(rgb.size))
        stereo.add(Sight(0, pose, listOf(flat, flat), .9)) { at }
        check("a blank patch cannot replace a saved correction", stereo.shift === saved)
        for ((i, shift) in listOf(5, dx, dx, dx).withIndex()) {
            val right = Patch(left.x - 24 + shift, left.y + 2, 96, 96, rgb)
            stereo.add(Sight(i + 1, pose, listOf(left, right), .9)) { at }
        }
        val correction = stereo.shift!!
        val corrected = correction.applyTo(rig)
        val p = DoubleArray(2)
        corrected.project(-.06, 0.0, 2.0, 1, p, 0)
        check("recover $dx px after a wrong first match", abs(p[0] - (PW / 2 - 24 + dx)) < .6)
        check("correct native rows in square pixels", abs(p[1] / STRETCH - PH / 2 - 2) < .01)
        check(
            "leave the original calibration intact",
            n[11] == PW / 2.0 && n[12] == PH * STRETCH / 2,
        )
    }
    // One stationary target, seen at several heights. Its range is always two metres in z.
    fun sweep(zoom: Double, roll: Double = 0.0, outlier: Boolean = false): EyeShift {
        val stereo = Stereo(rig, null)
        for ((i, row) in listOf(-220, -140, 160, 230, 190, -180, 120, -90).withIndex()) {
            val x = if (outlier) 0 else if (i % 2 == 0) 180 else -180
            val y = if (outlier && i > 0) 0 else row
            val u = x - 24.0
            val v = y * STRETCH
            val dx = (4 + zoom * u + roll * v).roundToInt()
            val dy = if (outlier && i == 0) 4 else ((zoom * v - roll * u) / STRETCH).roundToInt()
            val l = Patch(left.x + x, left.y + y, 96, 96, rgb)
            val r = Patch(l.x - 24 + dx, l.y + dy, 96, 96, rgb)
            stereo.add(Sight(i, pose, listOf(l, r), .9)) { vec(x / 400.0, -v / 400, -2.0) }
        }
        return stereo.shift!!
    }
    for (zoom in listOf(-.012, .012)) {
        val shift = sweep(zoom)
        val lens = shift.applyTo(rig)
        val uv = DoubleArray(2)
        lens.project(.4, -.5, 2.0, 1, uv, 0)
        check(
            "a scale change of $zoom moves both axes about the right principal point",
            abs(uv[0] - (n[11] + 4 + 160 * (1 + zoom))) < 1 &&
                abs(uv[1] - (n[12] - 200 * (1 + zoom))) < 1 &&
                lens.n[0] == n[0] &&
                n[9] == 800.0,
        )
    }
    check("a roll alone must not change focal length", sweep(.0, .005).scale == .0)
    check("one bad match cannot set the scale", sweep(.0, outlier = true).scale == .0)

    // A wrong object fills all samples first. The stations that follow it must win.
    val stereo = Stereo(rig, null)
    for (i in 0 until 40) {
        val now = Pose(i * .5, pose.r, pose.p, DoubleArray(3), DoubleArray(3))
        val right = Patch(left.x - 24 + if (i < 12) 9 else 1, left.y, 96, 96, rgb)
        stereo.add(Sight(i, now, listOf(left, right), .9)) { at }
        if (i == 11) check("the wrong object gives a wrong offset", stereo.shift!!.x > 8)
    }
    check("later looks correct an offset from a wrong object", abs(stereo.shift!!.x - 1) < 1)
    // The finder's distance is rough. Outlines tell the offset much better, and at once.
    val rough = Stereo(rig, null)
    fun wide(i: Int) =
        rough.add(Sight(i, pose, listOf(left, Patch(left.x - 27, left.y, 96, 96, rgb)), .9)) { at }
    wide(0)
    check("the outlines must tell the distance at first", rough.unsure == 3.0)
    rough.read(0, .8)
    rough.read(1, 1.2)
    check("two clear looks give the offset", abs(rough.shift!!.x - 1) < .01 && rough.unsure < 1)
    wide(2)
    check("the finder does not change it any more", abs(rough.shift!!.x - 1) < .01)
    // The saved value is wrong, but not by more than a bad estimate could be.
    val stale = Stereo(rig, EyeShift(-3.0, 0.0, .1))
    for (i in 0 until 90) {
        val now = Pose(i * .5, pose.r, pose.p, DoubleArray(3), DoubleArray(3))
        val right = Patch(left.x - 23, left.y, 96, 96, rgb)
        stale.add(Sight(i, now, listOf(left, right), .9)) { at }
        if (i == 9) check("a saved correction is tried first", stale.shift!!.x == -3.0)
    }
    check("a saved correction without an answer is given up", abs(stale.shift!!.x - 1) < 1)

    // The network reads an outline only when both crops fit. Its failures with the wrong
    // correction must not keep the station out afterwards.
    val net =
        object : Net {
            override fun run(left: FloatArray, right: FloatArray): Array<FloatArray> {
                val off = left.indices.sumOf { abs(left[it] - right[it]).toDouble() }
                val spread = if (off / left.size < .06) -1f else 0f
                return Array(2) { FloatArray(48 * 48 * 2) { if (it % 2 == 0) 0f else spread } }
            }
        }
    val key = doubleArrayOf(-.04, -.04, .0, .04, -.04, .0, .04, .04, .0, -.04, .04, .0)
    val judge = Judge(rig, listOf(Shape("square", key)), key, net)
    val sight = Sightings(rig, judge, EyeShift(3.0, 0.0, .2))
    val body = facing(at, pose.p)
    val rays = List(4) { unit(body.at(key.copyOfRange(3 * it, 3 * it + 3))) }
    val right = Patch(left.x - 24, left.y, 96, 96, rgb)
    for (i in 0 until 80) {
        val now = Pose(i * 1.01, pose.r, pose.p, DoubleArray(3), DoubleArray(3))
        val s = Sight(i, now, listOf(left, right), .9)
        sight.take(listOf(Spot(.9, now.p, unit(at), 2.0, s, rays)))
        if (i == 30) check("a wrong correction hides the station", sight.places[0].clear == 0)
    }
    check("the station is read after the correction is given up", sight.places[0].clear >= 2)
}
