package io.github.haor.overlap.core

/** A new camera fit must own all the rays and caches of the solver that uses it. */
internal fun lensSurveyChecks(
    fit: SelfCal.Estimate,
    keep: SelfCal.Estimate,
    wait: SelfCal.Estimate,
) {
    val base = Rig.design(ImageSize.PICO)
    val stale = EyeShift(2.5, .3, .6)
    val sight = Sightings(base, saved = stale)
    val pose = Pose(.0, Move.NONE.r, DoubleArray(3), DoubleArray(3), DoubleArray(3))
    val u = FloatArray(22) { if (it % 2 == 0) 800f + (it / 2 % 4) * 16 else 620f - it }
    val detection = Find(.96f, u)
    fun frame(by: Sightings, id: Int) =
        by.spots(id, pose, listOf(detection)) { _, x, y, w, h ->
                Patch(x, y, w, h, ByteArray(w * h * 3))
            }
            .single()
    val first = frame(sight, 1)
    sight.take(listOf(first))
    val logs = ArrayList<String>()
    val trial = LensSurvey(sight) { logs += it }
    val replacement = Sightings(base, saved = stale, calibration = fit)
    val rerun = replacement.from(sight).single()
    val expected = frame(Sightings(fit.rig), 1)
    check(
        "new optics mean fresh readings of the original patches",
        sight.rig === base &&
            sight.places.single().spots.single() === first &&
            replacement.rig === fit.rig &&
            replacement.eyeShift == null &&
            rerun.sight !== first.sight &&
            rerun.sight.eyes[0] === first.sight.eyes[0] &&
            rerun.sight.eyes[1] === first.sight.eyes[1] &&
            expected.r.contentEquals(rerun.r) &&
            expected.o.contentEquals(rerun.o) &&
            expected.z == rerun.z,
    )
    replacement.clear()
    check("a new set of measurements has no previous eye shift", replacement.eyeShift == null)
    val closed = sight.recalibrated(fit)
    check(
        "a closing trial owns its caches, but reuses the captured crop",
        closed.rig === fit.rig &&
            closed.places.single().spots.single().sight.eyes[0] === first.sight.eyes[0] &&
            sight.places.single().spots.single() === first &&
            sight.rig === base,
    )
    val oldShot = frame(sight, 2)
    check(
        "an invalid lens does not discard existing crops",
        !sight.updateLens(null) { error("unverified") } && sight.unverified && sight.rig === base,
    )
    val projected = replacement.project(listOf(oldShot)).single()
    check(
        "a picture queued before the change uses the same optics as the new solver",
        projected.projection === fit.rig &&
            projected.sight.eyes.first() === oldShot.sight.eyes.first() &&
            projected.r.contentEquals(expected.r) &&
            replacement.project(listOf(projected)).single() === projected,
    )
    val invalid = Progress(Live.Phase.LOOKING, emptyList(), emptyList(), false, incompatible = true)
    val cue = Guide(null).next(.0, Move.NONE, invalid)
    check(
        "incompatible stereo does not wait for two stations",
        cue.step == Step.RETRY && cue.hint == Hint.CAMERA,
    )
    val rgb = ByteArray(PW * PH * 3)
    val uv = DoubleArray(3)
    for (at in listOf(uv, vec(1.0, .0, .0))) {
        for (i in 0..LensSurvey.LIMIT / 2) {
            val moved = Pose(i.toDouble(), pose.r, vec(.08 * i, .0, .0), uv, uv)
            trial.capture(at, moved, rgb, rgb)
        }
    }
    check(
        "both sweeps leave space for the natural turn between the stations",
        trial.count == 3 * LensSurvey.LIMIT / 4 && trial.wants(null, pose),
    )
    for (i in 0..LensSurvey.LIMIT / 4) {
        val turn = Pose(18.0 + i, rot(.15 * i, .3 * i, .0), uv, uv, uv)
        trial.capture(null, turn, rgb, rgb)
    }
    check(
        "the visit only takes a bounded set of copies",
        trial.count == LensSurvey.LIMIT && logs.isEmpty(),
    )
    check(
        "a closed world releases the copies without reading features",
        trial.read(true) { false } == null && trial.count == 0 && !trial.wants(uv, pose),
    )
    val narrow = LensSurvey(sight)
    for (i in 0 until LensSurvey.LIMIT / 2 - 1) {
        val moved = Pose(i.toDouble(), pose.r, vec(.08 * i, .0, .0), uv, uv)
        narrow.capture(if (i < 12) uv else null, moved, rgb, rgb)
    }
    check("a straight pass alone is not a good early calibration", !narrow.ready(6.0))
    narrow.extraction().invoke()
    val prefix = narrow.snapshot()
    check("overlapping fits share one identity", prefix.visitId == narrow.visitId)
    prefix.read(false) { true }
    narrow.capture(vec(1.0, .0, .0), Pose(24.0, rot(.0, .6, .0), uv, uv, uv), rgb, rgb)
    check("rotation and parallax allow an early calibration", narrow.ready(6.0))
    val next = narrow.snapshot()
    next.reuse(prefix)
    check("a second read reuses all the original descriptors", next.count == 1)
    val clock = LensPlan()
    check(clock.submit(9.2, 8, true))
    clock.steady(10.1)
    check("a cold fit is still in flight", clock.poll(12.1) == null)
    check(clock.complete(12.7, fit, false))
    check(clock.poll(12.8)?.fit === fit && clock.finished())
    fun estimate(decision: SelfCal.Decision, spread: Double) =
        SelfCal.Estimate(
            fit.rig,
            fit.skew,
            fit.covariance,
            spread,
            fit.originSD,
            fit.directionSD,
            fit.before,
            fit.after,
            fit.used,
            fit.held,
            decision,
        )
    val local = estimate(SelfCal.Decision.LOCAL, fit.spread)
    fun collecting(): LensPlan {
        val plan = LensPlan()
        check(plan.submit(6.0, 10, true) && plan.complete(7.0, fit, false))
        check(plan.poll(7.1)?.fit === fit && !plan.finished())
        check(!plan.submit(7.2, 13, true) && plan.submit(8.0, 15, true))
        return plan
    }
    val optional = collecting()
    optional.steady(8.1)
    check(
        "a verified placement never waits for another fit",
        optional.poll(8.2)?.apply == false &&
            optional.finished() &&
            !optional.complete(9.0, keep, false),
    )
    val overdue = collecting()
    val better = estimate(SelfCal.Decision.REFIT, fit.spread / 2)
    check(
        "a slow second fit can still correct an unsteady placement",
        overdue.poll(18.1) == null &&
            overdue.complete(18.2, better, false) &&
            overdue.poll(18.3)?.fit === better &&
            overdue.finished(),
    )
    val noUpgrade = collecting()
    check(noUpgrade.complete(8.5, local, false))
    check(
        "a local estimate cannot replace a verified prefix",
        noUpgrade.poll(8.6)?.apply == false && noUpgrade.finished(),
    )
    val retry = LensPlan()
    check(retry.submit(6.0, 8, true))
    check(!retry.submit(8.0, 11, true))
    check(retry.complete(9.0, local, false))
    check(
        "a first correction can make the room stable",
        retry.poll(9.1)?.fit === local && !retry.finished(),
    )
    check("three more frames cannot represent a second sweep", !retry.submit(9.2, 11, true))
    check(retry.submit(9.3, 12, true))
    check(retry.complete(12.2, keep, false))
    check(retry.poll(12.3)?.fit === keep && retry.finished())
    val stalled = LensPlan()
    check(stalled.submit(9.0, 5, true))
    check(stalled.complete(12.0, local, false))
    check(stalled.poll(12.1)?.apply == true)
    check(
        "without more views the guide can still detect a stalled pair",
        stalled.surveyed() && stalled.poll(21.0) == null,
    )
    check("a late second sweep still counts", stalled.submit(25.0, 9, true))
    check(stalled.complete(26.0, keep, false) && stalled.poll(26.1)?.fit === keep)
    val late = LensPlan()
    check(late.submit(6.0, 12, true))
    late.steady(7.0)
    check(late.poll(13.0)?.expired == true)
    check(
        "an overdue fit cannot republish",
        !late.complete(13.1, fit, false) && late.poll(13.2) == null,
    )
    val empty = LensPlan()
    empty.steady(.0)
    check("no empty six-second wait", empty.poll(.1)?.apply == true && empty.finished())
    val lens = stale.applyTo(fit.rig)
    val body = Move(Move.NONE.r, vec(.0, .0, -2.0))
    val known = Known(lens, Shape("2.box", DoubleArray(0)), listOf(body), DoubleArray(1), .0)
    val second = Move(Move.NONE.r, vec(.0, .0, 2.0))
    fun pair(first: Move, last: Move, error: Double = .01) =
        Known(lens, known.shape, listOf(first, last), DoubleArray(2), .0, handSpread = error)
    val initial = pair(body, second)
    fun corrects(k: Known, settled: Boolean = true) =
        Progress(Live.Phase.ALIGNED, emptyList(), emptyList(), settled, known = k).corrects(initial)
    check(
        "the closed solve can refine the same stations",
        corrects(pair(Move(body.r, add(body.p, vec(.02, .0, .0))), second)),
    )
    check(
        "no correction can reverse the stations or bypass the tracking gate",
        !corrects(pair(second, body)) &&
            !corrects(pair(body, second, LOST_SD)) &&
            !corrects(initial, false),
    )
    fun mayReplace(old: Double, next: Double, station: Double = .02, hand: Double = .02): Boolean {
        fun measured(sd: Double, a: Accuracy) =
            Known(
                lens,
                known.shape,
                listOf(body, second),
                DoubleArray(2),
                .0,
                handSpread = sd,
                accuracy = a,
            )
        val p =
            Progress(
                Live.Phase.ALIGNED,
                emptyList(),
                emptyList(),
                true,
                known = measured(next, Accuracy(station, hand)),
            )
        check(p.trackable)
        return p.corrects(measured(old, Accuracy(.02, .02)))
    }
    check(
        "a correction cannot introduce a limited-precision warning",
        !mayReplace(.049, .05) && !mayReplace(.036, .045) && mayReplace(.08, .06),
    )
    check(
        "sampling noise can raise an estimate a little but cannot hide a larger radius",
        mayReplace(.0179, .0183, hand = .0205, station = .0204) &&
            !mayReplace(.04, .03, station = .022) &&
            !mayReplace(.04, .03, hand = .022),
    )
    val placed = DriftTracker.Estimate(.052, .049)
    check(
        "a small total change cannot introduce a placement warning",
        DriftTracker.Estimate(.053, .049).canReplace(placed) &&
            !DriftTracker.Estimate(.053, .05).canReplace(placed) &&
            !DriftTracker.Estimate(.056, .048).canReplace(placed),
    )
    val bytesOfRoom = Stored(known, .0, 1.5, listOf(emptyList()), "").bytes()
    val recalled = Recall(checkNotNull(Stored.read(bytesOfRoom, ImageSize.PICO)).known).rig
    check(
        "a measured exposure interval survives eye adjustment, storage and recall",
        kotlin.math.abs(
            recalled.late(812.0, 800.5, 1) - recalled.late(812.0, 800.5, 0) - fit.skew
        ) < 1e-10 && Rig.design(ImageSize.PICO).skew == .0,
    )
    val bytes = LensRecord.bytes(fit, "test")
    // An intact profile from the short-survey format must not seed a new device fit.
    val legacy = bytes.copyOf()
    val data = java.nio.ByteBuffer.wrap(legacy)
    data.putInt(0, 2)
    data.putLong(
        legacy.size - 8,
        java.util.zip.CRC32().apply { update(legacy, 0, legacy.size - 8) }.value,
    )
    check("short survey profiles expire", LensRecord.read(legacy, "test", ImageSize.PICO) == null)
    val loaded = checkNotNull(LensRecord.read(bytes, "test", ImageSize.PICO))
    val resumed = Sightings(base, saved = stale, calibration = loaded)
    check(
        "a stored measurement has its own camera and no stale shift",
        resumed.eyeShift == null &&
            resumed.rig.n.contentEquals(fit.rig.n) &&
            loaded.skew == fit.skew &&
            loaded.rig.skew == fit.skew &&
            loaded.sd.contentEquals(fit.sd) &&
            loaded.covariance.indices.all { i ->
                (0..i).all { j -> loaded.covariance[i][j] == fit.covariance[i][j] }
            } &&
            loaded.spread == fit.spread &&
            loaded.used == fit.used &&
            loaded.after == fit.after,
    )
    fun inconclusive(contradicted: Boolean) =
        SelfCal.Estimate(
            fit.rig,
            fit.skew,
            fit.covariance,
            fit.spread,
            fit.originSD,
            fit.directionSD,
            4.5,
            4.5,
            fit.used,
            fit.held,
            SelfCal.Decision.WAIT,
            contradicted = contradicted,
        )
    repeat(3) {
        check(!resumed.updateLens(inconclusive(false)) { error("do not rebuild") })
        check(
            "a consistent repeat cannot invalidate a verified lens",
            !resumed.unverified && resumed.calibration === loaded,
        )
    }
    val conflict = inconclusive(true)
    check(!resumed.updateLens(conflict) { error("no verified replacement") })
    check("contradictory observations must still warn", resumed.unverified)
    resumed.updateLens(null) { error("no new evidence") }
    check(
        "an empty retry cannot cancel the warning",
        resumed.unverified && resumed.alternative === conflict,
    )
    check(
        "a different system, a short write and damage all discard the profile",
        LensRecord.read(bytes, "next", ImageSize.PICO) == null &&
            LensRecord.read(bytes.copyOf(17), "test", ImageSize.PICO) == null &&
            LensRecord.read(
                bytes.copyOf().also { it[47] = (it[47].toInt() xor 8).toByte() },
                "test",
                ImageSize.PICO,
            ) == null,
    )
    check(
        "a verified repeat can add information but an uncertain model cannot be stored",
        runCatching { LensRecord.bytes(wait, "test") }.isFailure &&
            LensRecord.read(LensRecord.bytes(keep, "test"), "test", ImageSize.PICO) != null,
    )
}
