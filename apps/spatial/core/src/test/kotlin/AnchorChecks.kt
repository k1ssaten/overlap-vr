package io.github.haor.overlap.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.UUID
import java.util.zip.CRC32
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

internal fun anchorFrames() {
    fun checkMove(actual: Move?, expected: Move, limit: Double = 1e-8) {
        val difference = checkNotNull(actual) * expected.back()
        check(norm(difference.p) < limit && norm(turnOf(difference.r)) < limit)
    }
    val a = .4
    val first =
        AnchorReading.trackingPose(vec(1.1, -2.0, .7), doubleArrayOf(cos(a), sin(a), .0, .0))
    checkMove(first, Move(rot(.0, 2 * a, .0), vec(2.0, 1.1, .7)))
    val stage = Move(rot(.01, -.8, .002), vec(-.6, 1.2, .1))
    val drawing = stage * first
    val headset = Move(rot(.2, .2, -.1), vec(.6, .1, -.7))
    val localHead = Move(rot(-.1, -1.2, .05), vec(.3, .4, -.5))
    val localFromWorld = localHead * headset.back()
    val old = Move(rot(.01, -.6, .0), vec(.3, -.3, .1))
    val before = AnchorReading(7.0, 7.005, first, localFromWorld * first, old, true)
    checkMove(before.joined(localFromWorld, stage.back() * drawing), first)
    check(before.joined(localFromWorld, drawing) == null)
    val trial = AnchorTrial(before.joined(localFromWorld), old)
    val shift = Move(rot(-.02, 2.05, .01), vec(.4, .17, 1.4))
    val other = Move(rot(.0, .25, .0), vec(-.2, .1, .8))
    val current = shift * first
    val newMap = old * shift.back()
    fun read(p: Move, same: Boolean, local: Move = other * p) =
        AnchorReading(8.0, 8.008, p, local, newMap, same)
    val row = read(current, true)
    check(row.fresh(7.9, 8.006, 8.01))
    check(!row.fresh(8.001, 8.006, 8.01) && !row.fresh(7.9, 7.8, 8.01))
    check(!AnchorReading(8.0, 8.5, current, other * current, newMap, true).fresh(8.0, 8.5, 8.51))
    check(!row.fresh(7.9, 8.006, 9.0))
    val answers = trial.compare(row, other)
    checkMove(answers.anchor, shift)
    checkMove(answers.map, shift)
    check(!answers.unchanged)
    check(trial.compare(row, localFromWorld).anchor == null)
    val noise = Move(rot(.0004, .001, .0), vec(.002, .0, -.001))
    checkMove(
        trial.compare(read(noise * current, false, other * current), other).anchor,
        shift,
        .01,
    )
    val stale = trial.compare(read(first, false), other)
    check(stale.unchanged && stale.anchor == null)
    check(trial.compare(read(first, true), other).unchanged)
    check(trial.compare(read(current, true, other * first), other).anchor == null)
    checkMove(trial.compare(row, null).map, shift)
    val hand = handError(Move(Move.NONE.r, vec(.005, -.012, .0)) * shift, shift, headset)
    check(abs(hand.mm - 13) < 1e-7 && hand.yaw < 1e-7)
    val turn = handError(Move(rot(.0, -PI / 2, .0), DoubleArray(3)) * shift, shift, Move.NONE)
    check(abs(turn.yaw - 90) < 1e-7 && abs(turn.mm - 1000 * kotlin.math.sqrt(.68)) < 1e-6)
}

internal fun anchorStop() {
    val dir = Files.createTempDirectory("anchor").toFile()
    try {
        val crash = File(dir, "crash")
        check(guardedRead(crash) { true })
        check(guardedRead(crash) { true })
        val failed = runCatching { guardedRead(crash) { error("reader died") } }
        check(failed.isFailure)
        check(!guardedRead(File(dir, "crash")) { error("restarted") })
        val invalid = File(dir, "layout")
        check(!guardedRead(invalid) { false })
        check(!guardedRead(File(dir, "layout")) { error("bad layout called again") })
    } finally {
        dir.deleteRecursively()
    }
}

internal fun anchorBaseline() {
    val dir = Files.createTempDirectory("anchor").toFile()
    try {
        val file = File(dir, "anchor-baseline.bin")
        val log = ArrayList<String>()
        val a = Move(rot(.1, .7, .0), vec(.3, .5, -.2))
        val b = Move(rot(.0, -.2, .0), vec(1.2, .8, .7))
        val stations =
            listOf(
                AnchorBaseline.Station("left", 2, b, a),
                AnchorBaseline.Station("right", 2, a, b),
            )
        val id = UUID.randomUUID()
        val measured = 1700000000000L
        val before = AnchorReading(9000.0, 9000.01, a, a, b, true)
        val base =
            AnchorBaseline(
                "same",
                stations,
                false,
                "2.test",
                id,
                AnchorTrial(before.joined(Move.NONE), before.stationary),
                measured,
            )
        base.save(file, log::add)
        val saved = file.readBytes()
        val old = checkNotNull(AnchorBaseline.load(file, log::add))
        check(old.restored && old.room == "same" && old.id == id && old.shape == "2.test")
        check(old.stations.first().listed.p.contentEquals(b.p))
        check(old.between(mapOf("left" to a)) == null)
        val shift = Move(rot(.0, .4, .0), vec(.4, .0, -.8))
        val fit = checkNotNull(old.between(mapOf("right" to shift * b, "left" to shift * a)))
        val observed = Move(Move.NONE.r, vec(.003, .004, .0)) * shift * a
        // The boot clock restarted. Even a reader that still reports a map match is untrusted.
        val row = AnchorReading(2.0, 2.01, observed, observed, b * shift.back(), true)
        val observation = old.observe(row, Move.NONE, "2.01s", measured + 86400000L)
        val line = observation.compare("recall", fit, Move.NONE)
        check(
            line ==
                "anchor vs recall +2.01s sameMap=unknown hand=5.0mm/0.00deg mapHand=0.0mm/0.00deg restored=true age=86400s"
        ) {
            line
        }
        check(
            old.observe(row, Move.NONE, "2.01s", measured - 1)
                .compare("survey", fit, Move.NONE)
                .endsWith("age=unknown")
        )
        val ambiguous = observation.compare("survey", null, Move.NONE)
        check("hand=n/a mapHand=n/a" in ambiguous && ambiguous.endsWith("incomparable"))
        check(base.sameMap(row) == true && old.sameMap(row) == null)
        check(log.isEmpty())
        // A valid checksum on another format must not make it readable.
        val other = saved.copyOf()
        val buf = ByteBuffer.wrap(other)
        buf.putInt(0)
        buf.putLong(other.size - 8, CRC32().apply { update(other, 0, other.size - 8) }.value)
        val corrupt = saved.copyOf().also { it[11] = (it[11].toInt() xor 1).toByte() }
        for (bad in listOf(corrupt, saved.copyOf(20), other, ByteArray(32769))) {
            file.writeBytes(bad)
            check(AnchorBaseline.load(file, log::add) == null && !file.exists())
            check(log.single().startsWith("anchor baseline"))
            log.clear()
            base.save(file, log::add)
            check(AnchorBaseline.load(file, log::add)?.id == id && log.isEmpty())
        }
    } finally {
        dir.deleteRecursively()
    }
}
