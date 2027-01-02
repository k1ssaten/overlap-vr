package io.github.haor.overlap

import io.github.haor.overlap.core.Accuracy
import io.github.haor.overlap.core.Guide
import io.github.haor.overlap.core.Housing
import io.github.haor.overlap.core.ImageSize
import io.github.haor.overlap.core.Known
import io.github.haor.overlap.core.Live
import io.github.haor.overlap.core.Measured
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Progress
import io.github.haor.overlap.core.Rig
import io.github.haor.overlap.core.Shape
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.Step
import io.github.haor.overlap.core.Stored
import io.github.haor.overlap.core.rot
import io.github.haor.overlap.core.vec
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** Run without a device. The original survey and the trial use different optics and bodies. */
fun main() {
    stereoFrame()
    val visit = SurveyVisit("home", 12)
    check(visit.current(visit, "home", 12))
    check(!visit.current(SurveyVisit("home", 12), "home", 12))
    check(!visit.current(visit, "other", 12))
    check(!visit.current(visit, "home", 13))

    val layout = List(2) { Station("s$it", 2, Move(Move.NONE.r, vec(it * 2.0, 1.7, -1.0))) }
    fun original() = Found("home", layout, list = layout, at = 4.0)
    val first = original()
    fun adjusted(dx: Double) =
        layout.take(1) + Station("s1", 2, Move(Move.NONE.r, vec(2.0 + dx, 1.7, -1.0)))
    check(!sameLayout(layout, adjusted(.006)) && first.canCheck(adjusted(.006)))
    check(!first.canCheck(adjusted(.1)) && !first.canCheck(layout.reversed()))
    val base = Rig.design(ImageSize.PICO)
    val old = Known(base, Shape("2.old", DoubleArray(0)), layout.map { it.at }, DoubleArray(2), .0)
    // Sample payload after the two comparison magnitudes, in the native tracking basis.
    val row = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
    row.position(16)
    row.putLong(4_000_000_000L).putLong(4_005_000_000L)
    for (v in floatArrayOf(1f, -2f, 3f, .8f, .6f, 0f, 0f)) row.putFloat(v)
    row.position(16)
    val sample = row.mapSample()
    check(sample.start == 4.0 && abs(sample.end - 4.005) < 1e-9)
    val frame = sample.stationary
    check(frame.p.contentEquals(vec(2.0, 1.0, 3.0)))
    val expectedRotation = rot(.0, 2 * kotlin.math.atan2(.6, .8), .0)
    check(frame.r.indices.all { abs(frame.r[it] - expectedRotation[it]) < 1e-6 })
    val initial = Survey(first, old, -.2, 1.6, List(2) { emptyList() }, frame)
    val rig = Rig(base.n.copyOf().also { it[2] += 1.0 }, 1.0, image = base.image)
    val bodies = layout.map { Move(it.at.r, it.at.p.copyOf().also { p -> p[1] += .015 }) }
    val now =
        Known(
            rig,
            Shape("2.new", DoubleArray(0)),
            bodies,
            DoubleArray(2),
            .0,
            initialVariance = .0001,
            handSpread = .014,
            accuracy = Accuracy(.012, .018),
        )
    val progress =
        Progress(
            Live.Phase.ALIGNED,
            emptyList(),
            bodies.map { Measured(it, 12, .35) },
            true,
            shape = now.shape,
            known = now,
        )
    val guide = Guide(layoutOf(layout))
    val waiting = progress.duringRefit()
    check(!waiting.steady && waiting.known == null)
    for (i in 0..100) {
        val cue = guide.next(.1 * i, Move.NONE, waiting)
        check(cue.targets.size == 2 && cue.targets.all { it.outlined && it.part == 1.0 })
        val expected = if (i < 25) R.string.checking else R.string.check_still
        check(
            cue.step == Step.HOLD &&
                cueWords(cue, listed = 2, advice = guide.advice).title == expected
        )
    }
    check(guide.next(10.1, Move.NONE, progress).step == Step.DONE)
    val rejected = Progress(Live.Phase.LOOKING, emptyList(), emptyList(), false)
    check(
        guide.next(10.2, Move.NONE, rejected).let { it.step == Step.FIND && it.targets.isEmpty() }
    )

    val change = ClosedSurvey.Result(Sightings(rig), progress)
    val final = change.survey(initial, emptyList())
    check(final.stationary === frame && final.seeing(final.backdrops).stationary === frame)
    check(Survey(original(), old, -.2, 1.6, initial.backdrops).stationary == null)
    check(final.known === now && final.fit.at == first.at && final.fit.list === first.list)
    check(final.fit.hand == .014 && final.fit.sd == .01)
    check(final.known.accuracy === now.accuracy)
    check(final.fit.bodies.all { it.shape === now.shape })
    check(bodies.indices.all { final.fit.stations[it].at.p.contentEquals(bodies[it].p) })
    check(final.backdrops.size == bodies.size)
    val bytes = Stored(final.known, final.floor, final.headY, final.backdrops, "").bytes()
    val restored = checkNotNull(Stored.read(bytes, ImageSize.PICO)).known
    check(restored.rig.n.contentEquals(rig.n) && restored.shape.name == now.shape.name)
    check(restored.bodies.indices.all { restored.bodies[it].p.contentEquals(bodies[it].p) })
    check(restored.handSpread == now.handSpread)
    val unchanged = ClosedSurvey.Result(Sightings(base), null).survey(initial, emptyList())
    check(unchanged.fit === first && unchanged.known === old)

    val vote = checkNotNull(Housing.read("2.new", .7))
    val recorded =
        Survey(final.fit, now.withHousing(vote), final.floor, final.headY, final.backdrops)
    check(recorded.housingFor(layout.reversed()) === vote)
    check(recorded.housingFor(layout.drop(1)) == null)
    val replacement = Station("another", 2, layout[0].at)
    check(recorded.housingFor(layout + replacement) == null)
    check(recorded.housingFor(listOf(replacement, layout[1])) == null)
    check(recorded.housingFor(layout.map { Station(it.id, 1, it.at) }) == null)
    // The legacy reader looks up only the six original keys. Its binary envelope
    // and its station identities survive the addition of both optional fields.
    val legacy =
        mapOf(
            "system" to "test",
            "list" to layout,
            "stations" to final.fit.stations,
            "others" to final.fit.others,
            "margin" to final.fit.margin,
            "sd" to final.fit.sd,
        )
    val fields = legacy.toMutableMap()
    vote.writeFields { key, value -> fields[key] = value }
    check(fields.filterKeys { it in legacy } == legacy)
    check(
        restored.readHousing(fields::get).housing?.let { it.name == "2.new" && it.logOdds == .7 } ==
            true
    )
    check(restored.readHousing(legacy::get) === restored)
    for (bad in listOf(null, "invalid", Double.NaN, Double.POSITIVE_INFINITY, 1e100)) {
        val damaged = fields + ("housingLogOdds" to bad)
        check(restored.readHousing(damaged::get) === restored)
    }
    for (bad in listOf(null, 42, "1.other", "")) {
        val damaged = fields + ("housing" to bad)
        check(restored.readHousing(damaged::get) === restored)
    }

    println("Closed survey checks passed")
}

// A non-square source exposes a swapped axis or a crop that uses the finder row stride.
private fun stereoFrame() {
    val frame = Vision.Frame(ImageSize(8, 4, 1.0), side = 4)
    frame.left.fill(1)
    frame.right.indices.forEach { frame.right[it] = it.toByte() }
    val left = frame.cut(0, 6, 2, 2, 2)
    val right = frame.cut(1, 6, 2, 2, 2)
    frame.right.fill(0)
    check(left.rgb.all { it == 1.toByte() })
    check(right.rgb.contentEquals(byteArrayOf(66, 67, 68, 69, 70, 71, 90, 91, 92, 93, 94, 95)))
    val hit = Detection(.8f, FloatArray(2 * POINTS) { if (it % 2 == 0) 3f else 2f })
    val found = frame.inPicture(hit)
    check(found.score == .8f && found.points[0] == 6f && found.points[1] == 2f)
}
