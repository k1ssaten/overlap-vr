package io.github.haor.overlap.core

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

internal fun selfCalibration() {
    check(
        "an apparent gain among good matches cannot hide a worse held-out median",
        !SelfCal.improves(doubleArrayOf(1.5, 4.0, 6.0), doubleArrayOf(.1, 4.5, 6.0)),
    )
    check(
        "two tiny gains cannot pay for losing a good match",
        !SelfCal.improves(doubleArrayOf(.1, 1.0, 1.1), doubleArrayOf(4.0, .8, .9)),
    )
    val random = Random(6047)
    val n = DoubleArray(33)
    doubleArrayOf(1124.0, 1121.0, 819.0, 795.0).copyInto(n)
    doubleArrayOf(1146.0, 1143.0, 804.0, 806.0).copyInto(n, 9)
    doubleArrayOf(.012, -.009, .006, -.031, .001, -.048, .003, -.005, .002, .0636).copyInto(n, 18)
    n[30] = -.001
    n[31] = .009
    val design = Rig.design(ImageSize.PICO)
    val truth = Rig(n, 1.0, image = ImageSize.PICO)
    val skew = .002
    fun head(t: Double) =
        Move(
            rot(.22 * sin(1.5 * t), .48 * cos(t), .09 * sin(.7 * t)),
            vec(.22 * sin(t), .04 * cos(t), .0),
        )
    val poses =
        List(18) {
            val t = it * .42
            val a = head(t - .005)
            val b = head(t + .005)
            Pose(
                t,
                head(t).r,
                head(t).p,
                mul(turnOf(mm(b.r, transpose(a.r))), 100.0),
                mul(sub(b.p, a.p), 100.0),
            )
        }
    fun view(pitch: Double, yaw: Double, x: Double, y: Double) =
        Pose(.0, rot(pitch, yaw, .0), vec(x, y, .0), DoubleArray(3), DoubleArray(3))
    val centre = view(.0, .0, .0, .0)
    val rise = view(.0, .0, .0, .3)
    val pan = view(.0, .15, .0, .0)
    val tilt = view(.15, .0, .0, .0)
    val side = view(.0, .0, .3, .0)
    check(
        "pitch and horizontal motion constrain the mounting yaw",
        SelfCal.choose(listOf(centre, rise, side), 2) == listOf(0, 2) &&
            SelfCal.choose(listOf(centre, pan, tilt), 2) == listOf(0, 2),
    )
    fun observations(poses: List<Pose>, count: Int = 160) =
        List(count) { i ->
                val p =
                    vec(
                        random.nextDouble(-2.0, 2.0),
                        random.nextDouble(-1.3, 1.3),
                        random.nextDouble(-3.8, -1.0),
                    )
                poses.flatMapIndexed { f, pose ->
                    (0..1).mapNotNull { e ->
                        if (random.nextBoolean()) return@mapNotNull null
                        val uv = doubleArrayOf(PW * .5, PH * STRETCH * .5)
                        repeat(3) {
                            val cam =
                                truth.camera(
                                    pose,
                                    e,
                                    null,
                                    0,
                                    truth.late(uv[0], uv[1]) + (e - .5) * skew,
                                )
                            val q = tv(cam.r, sub(p, cam.o))
                            truth.project(q[0], q[1], q[2], e, uv, 0)
                        }
                        if (uv[0] !in 10.0..1614.0 || uv[1] !in 10.0..1591.0) return@mapNotNull null
                        val wrong = if (i % 13 == 0 && f == 2) 50.0 else .0
                        SelfCal.Point(
                            f,
                            e,
                            uv[0] + random.nextDouble(-.2, .2) + wrong,
                            uv[1] + random.nextDouble(-.2, .2),
                        )
                    }
                }
            }
            .filter { it.size >= 4 }
    val tracks = observations(poses)
    val fit = checkNotNull(SelfCal.fit(poses, tracks, design))
    check("independent points support a new calibration", fit.decision == SelfCal.Decision.REFIT)
    check(
        "a change in focal length cannot hide a change in camera angle",
        (18..20).all { abs(fit.rig.n[it] - n[it]) < .002 } &&
            abs(fit.rig.n[9] / fit.rig.n[0] - n[9] / n[0]) < .002,
    )
    check(
        "the eye times have a sign",
        abs(fit.skew - skew) < .0003 && abs(fit.rig.n[31] - n[31]) < .0006,
    )
    val keep = checkNotNull(SelfCal.fit(poses, tracks, design, truth, skew))
    check("a good camera is left alone", keep.decision == SelfCal.Decision.KEEP)
    val good = Rig(n.copyOf().also { it[12] += .4 }, 1.0, image = ImageSize.PICO)
    check(
        "a subpixel gain alone does not replace a good lens",
        SelfCal.fit(poses, tracks, design, good, skew)?.decision == SelfCal.Decision.KEEP,
    )
    val shifted = Rig(n.copyOf().also { it[11] += 2.0 }, 1.0, image = ImageSize.PICO)
    check(
        "a small horizontal offset that EyeShift can resolve does not replace the cameras",
        SelfCal.fit(poses, tracks, design, shifted, skew)?.decision == SelfCal.Decision.KEEP,
    )
    val moving =
        tracks.mapIndexed { i, t ->
            if (i % 4 == 0) t
            else
                t.map { p ->
                    SelfCal.Point(
                        p.frame,
                        p.eye,
                        p.u + 14 * sin(p.frame * 1.3),
                        p.v + 11 * cos(p.frame * 1.7),
                    )
                }
        }
    val wrong =
        Rig(
            n.copyOf().also {
                it[11] += 25
                it[12] -= 20
            },
            1.0,
            image = ImageSize.PICO,
        )
    val unsettled = checkNotNull(SelfCal.fit(poses, moving, design, wrong))
    check(
        "most held-out points still have to stand still",
        unsettled.decision != SelfCal.Decision.REFIT,
    )
    // The validation set includes many gross mismatches. Each direction of the
    // comparison must face the same outliers; a small moving set cannot win alone.
    val contaminated =
        observations(poses, 1200).mapIndexed { i, t ->
            if (i % 5 != 0 || i / 5 % 5 < 2) t
            else
                t.map { p ->
                    SelfCal.Point(
                        p.frame,
                        p.eye,
                        p.u + 80 * sin(p.frame * 2.7 + i),
                        p.v + 110 * cos(p.frame + i.toDouble()),
                        p.scale,
                    )
                }
        }
    val recovered = checkNotNull(SelfCal.fit(poses, contaminated, design))
    check("a wide sweep can recover a stationary consensus under mismatches", recovered.verified)
    check(
        "the same mismatches cannot discredit the correct lens in favour of a new one",
        SelfCal.fit(poses, contaminated, design, truth, skew)?.decision != SelfCal.Decision.REFIT,
    )
    val saved = checkNotNull(LensRecord.read(LensRecord.bytes(recovered, "room"), "room", ImageSize.PICO))
    val repeated = checkNotNull(SelfCal.fit(poses, contaminated, design, saved.rig, previous = saved))
    check(
        "the same static minority can confirm the lens it established",
        repeated.decision == SelfCal.Decision.KEEP && repeated.rig.n.contentEquals(saved.rig.n),
    )
    // Corrupt training links as well as test links. Keep four in ten stationary.
    val noisy =
        observations(poses, 900).mapIndexed { i, track ->
            if (i / 5 % 5 < 2) track
            else
                track.map { p ->
                    SelfCal.Point(
                        p.frame,
                        p.eye,
                        p.u + 14 * sin(p.frame * 1.3 + i),
                        p.v + 11 * cos(p.frame * 1.7 + i),
                        p.scale,
                    )
                }
        }
    fun revisit(offset: Double): SelfCal.Estimate {
        val moved =
            noisy.map { t ->
                t.map { p -> SelfCal.Point(p.frame, p.eye, p.u + p.eye * offset, p.v, p.scale) }
            }
        return checkNotNull(SelfCal.fit(poses, moved, design, saved.rig, previous = saved))
    }
    check(
        "outliers in both sets do not cancel a saved lens",
        revisit(.0).decision == SelfCal.Decision.KEEP,
    )
    check(
        "the same static minority can detect a new disparity",
        revisit(2.0).decision == SelfCal.Decision.REFIT,
    )
    val slide =
        poses.map { Pose(it.t, Move.NONE.r, vec(it.p[0], .0, .0), DoubleArray(3), DoubleArray(3)) }
    val partial = checkNotNull(SelfCal.fit(slide, observations(slide), design))
    check(
        "an incorrect stereo model does not become trustworthy when mounting is unknown",
        !partial.verified,
    )
    val stored = checkNotNull(LensRecord.read(LensRecord.bytes(fit, "repeat"), "repeat", ImageSize.PICO))
    check(
        "a reloaded prefix must not count twice",
        stored.visitId == fit.visitId &&
            SelfCal.fit(poses, tracks, design, stored.rig, previous = stored, visitId = fit.visitId) ===
                stored,
    )
    check(
        "the published optical uncertainty includes the horizontal component",
        stored.horizontalSD > 0 && stored.horizontalSD <= stored.atRange(2.2),
    )
    val information = stored.information()
    val nLens = information.size
    val factor =
        checkNotNull(
            cholesky(DoubleArray(nLens * nLens) { information[it / nLens][it % nLens] }, nLens)
        )
    fun variance(i: Int) = back(factor, nLens, DoubleArray(nLens).also { it[i] = 1.0 })[i]
    check(
        "static camera geometry retains its full joint information",
        listOf(0, 2, 9, 11, 18, 19, 20, 21, 27).all {
            abs(variance(it) - stored.covariance[it][it]) < 1e-7 * stored.covariance[it][it]
        },
    )
    check(
        "convergence and timing can change between measurements",
        variance(25) > stored.covariance[25][25] && variance(33) > stored.covariance[33][33],
    )
    val later = checkNotNull(SelfCal.fit(poses, observations(poses), design, stored.rig, previous = stored))
    check(
        "new views refine the profile instead of fixing it in place",
        later.verified && later.spread < fit.spread && later.rig !== stored.rig,
    )
    val bent =
        observations(poses).map { t ->
            t.map {
                SelfCal.Point(it.frame, it.eye, it.u + if (it.eye == 1) 2.0 else .0, it.v, it.scale)
            }
        }
    val changed = checkNotNull(SelfCal.fit(poses, bent, design, stored.rig, previous = stored))
    fun disparity(rig: Rig): Double {
        val ray = rig.ray(812.0, 800.5, 0)
        val v = tv(rig.between, sub(mul(ray, 2.5), rig.offset))
        return DoubleArray(2).also { rig.project(v[0], v[1], v[2], 1, it, 0) }[0]
    }
    check(
        "new stereo observations can overturn an old profile",
        changed.verified && disparity(changed.rig) - disparity(stored.rig) in 1.5..2.5,
    )
    val rotating = poses.map { Pose(it.t, it.r, DoubleArray(3), it.w, DoubleArray(3)) }
    val pureTurn = SelfCal.fit(rotating, observations(rotating), design, stored.rig, previous = stored)
    check(
        "a saved lens cannot establish a metric baseline in a pure turn",
        pureTurn?.verified != true,
    )
    lensSurveyChecks(fit, keep, partial)
    check(
        "a still head cannot tell where the camera is",
        SelfCal.fit(List(poses.size) { poses.first() }, tracks, design)?.decision != SelfCal.Decision.REFIT,
    )
}
