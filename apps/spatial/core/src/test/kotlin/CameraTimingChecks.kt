package io.github.haor.overlap.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

// Project observations with a different clock and lens from the ones used to read them.
internal fun cameraTimingChecks() {
    // Boot and monotonic are 40 ms apart. A fast delivery identifies boot.
    val session = CameraClock()
    check(session.time(99.030, 99.0, 99.040, 1.7e9) == null) { "one picture dated itself" }
    check(session.time(99.030, 99.0, 99.040, 1.7e9) == null) { "the same picture counted twice" }
    check(abs(session.time(99.065, 99.035, 99.075, 1.7e9)!! - 99.065) < 1e-6)
    check(session.source == CameraClock.Source.BOOT)
    val time = session.time(99.990, 100.0, 100.040, 1.7e9 + 1)!!
    check(abs(time - 99.990) < 1e-6) { "boot frame read at $time" }

    // A few bad stamps must not switch an established source, even if another clock fits.
    for (i in 0..1) check(session.time(1.7e9 + i, 101.0, 101.040, 1.7e9 + 2) == null)
    check(session.source == CameraClock.Source.BOOT)
    check(abs(session.time(101.0, 101.0, 101.040, 1.7e9 + 2)!! - 101.0) < 1e-6)

    // Both fit until a fast delivery shows which one it is.
    val fresh = CameraClock()
    check(fresh.time(99.950, 99.960, 100.0, 1.7e9) == null)
    check(abs(fresh.time(99.990, 100.0, 100.040, 1.7e9)!! - 100.030) < 1e-6)
    check(fresh.source == null)
    check(fresh.time(0.0, 101.0, 101.04, 1.7e9) == null)
    check(fresh.time(101.03, 101.0, 101.04, 1.7e9) != null)
    check(abs(fresh.time(101.99, 102.0, 102.04, 1.7e9)!! - 101.99) < 1e-6)
    val steady = CameraClock()
    check(steady.time(99.94, 99.97, 699.97, 1.7e9) == null)
    check(steady.time(99.97, 100.0, 700.0, 1.7e9) != null)
    check(steady.source == CameraClock.Source.MONOTONIC)
    check(steady.time(700.1, 101.0, 701.0, 1.7e9) == null)

    // The user's headset, 2026-12-27: only the first picture had the wall clock.
    val odd = CameraClock()
    val dated =
        (0 until 30).map { i ->
            val t = i / 30.0
            val stamp = if (i == 0) 1.7e9 - .03 else 100.0 + t - .03
            odd.time(stamp, 100.0 + t, 700.0 + t, 1.7e9 + t)
        }
    check(dated.take(2).all { it == null } && dated.drop(2).all { it != null }) { "$dated" }
    check(abs(dated.last()!! - (700.0 + 29 / 30.0 - .03)) < 1e-6)
    // Even two wrong pictures at the start end after three right ones.
    val worse = CameraClock()
    val late =
        (0 until 30).map { i ->
            val t = i / 30.0
            val stamp = (if (i < 2) 1.7e9 else 100.0) + t - .03
            worse.time(stamp, 100.0 + t, 700.0 + t, 1.7e9 + t)
        }
    check(late.drop(6).all { it != null } && worse.source == CameraClock.Source.MONOTONIC)

    // The same exposure, 30 ms old, after the headset has spent 600 s asleep.
    for (stamp in listOf(99.97, 699.97, 1.7e9 - .03)) {
        val clock = CameraClock()
        check(clock.time(stamp - .03, 99.97, 699.97, 1.7e9 - .03) == null)
        check(abs(clock.time(stamp, 100.0, 700.0, 1.7e9)!! - 699.97) < 1e-6)
    }
    for (stamp in listOf(0.0, 5.0, 701.0, 1.8e9)) {
        val clock = CameraClock()
        for (i in 0..5) check(clock.time(stamp + i * 1e-3, 100.0, 700.0, 1.7e9) == null)
    }

    // The user's headset, 2026-12-27: the finder held the first or the second call for 9.9 s.
    for (slow in 0..1) {
        val still = Standstill(3000)
        var now = 0L
        for (i in 0..5) {
            val asked = now
            now += if (i == slow) 9870 else 13
            check(!still.goesOn(asked, now)) { "call $i of a camera that works" }
        }
    }
    val frozen = Standstill(3000)
    check((0L..4000L step 50).first { frozen.goesOn(it, it + 10) } == 3000L)
    frozen.over()
    check(!frozen.goesOn(5000, 5010))

    val n = DoubleArray(33)
    for (i in listOf(0, 9)) {
        n[i] = 900.0
        n[i + 1] = 900.0
        n[i + 2] = PW * .5
        n[i + 3] = PH * STRETCH * .5
    }
    n[27] = .06
    n[31] = .006
    val model = Rig(n, 1.0, image = ImageSize.PICO)
    val actual = EyeShift(6.0, -2.0, .1, scale = .01).applyTo(model)
    actual.n[31] = .009
    val station = Move(Move.NONE.r, vec(0.0, 0.0, -2.0))
    fun pair(i: Int, skew: Double, moving: Boolean): Pair<ImageMotion, ImageMotion> {
        val a = i * PI / 8
        val w = if (moving) vec(.25 * sin(2 * a), .7 * cos(a), .0) else DoubleArray(3)
        val pose =
            Pose(i * .1, rot(.15 * cos(3 * a), .30 * sin(a), .0), DoubleArray(3), w, DoubleArray(3))
        fun eye(e: Int): ImageMotion {
            val y = DoubleArray(3 * DOTS)
            val t = DoubleArray(2 * DOTS)
            val normal = DoubleArray(2 * DOTS)
            fun pixel(p: DoubleArray, delay: Double): DoubleArray {
                val c = actual.camera(pose, e, null, 0, delay)
                val v = tv(c.r, sub(p, c.o))
                return DoubleArray(2).also { actual.project(v[0], v[1], v[2], e, it, 0) }
            }
            val centre = pixel(station.p, .0)
            val dt = actual.late(centre[0], centre[1]) + (e - .5) * skew * .001
            repeat(DOTS) { m ->
                val theta = 2 * PI * m / DOTS
                val point = vec(.04 * cos(theta), .04 * sin(theta), .0)
                point.copyInto(y, 3 * m)
                normal[2 * m] = cos(theta)
                normal[2 * m + 1] = sin(theta)
                pixel(station.at(point), dt).copyInto(t, 2 * m)
            }
            return model.motion(
                pose,
                Obs(i, e, 0, y, t, normal, DoubleArray(DOTS) { 1.0 }, .0),
                station,
            )!!
        }
        return eye(0) to eye(1)
    }
    for (skew in listOf(-2.2, .0, 1.3)) {
        val pairs = List(16) { pair(it, skew, true) }
        val fit = timingFit(pairs, true)!!
        check(abs(fit.value[0] - skew) < .06) { timingReport(pairs, 6.0) }
        check(abs(fit.value[1] - .01) < .0003)
        check(fit.spread[0].isFinite() && fit.spread[0] > 0)
        val bare = List(16) { i -> pair(i, skew, false) }
        check(timingFit(bare, true) == null)
        check(timingFit(bare.drop(1) + pairs[0], true) == null)
        check(timingFit(pairs.take(2), true) == null)
    }
    val readout = List(16) { pair(it, .0, true) }
    check(abs(timingFit(readout, false)!!.value[1] - 3.0) < .1) { timingReport(readout, 6.0) }
}
