package io.github.haor.overlap

import io.github.haor.overlap.core.*

// The replay fits saved pictures without a guide that has already marked stations as done.
internal object Hub {
    val places = emptyList<Station>()
}

private val rig =
    Rig(
        DoubleArray(33).apply {
            for (eye in listOf(0, 9)) {
                this[eye] = 800.0
                this[eye + 1] = 800.0
                this[eye + 2] = PW * .5
                this[eye + 3] = PH * STRETCH * .5
            }
        },
        1.0,
        image = ImageSize.PICO,
    )

// An ideal finder and outline network, as in the core's idealRoom. No station IDs here.
private val square =
    Shape("2.square", doubleArrayOf(-.04, -.04, 0.0, .04, -.04, 0.0, .04, .04, 0.0, -.04, .04, 0.0))
private val outlines =
    object : Net {
        override fun run(left: FloatArray, right: FloatArray) =
            Array(2) { FloatArray(48 * 48 * 2) { if (it % 2 == 0) 0f else -1f } }
    }

val points = listOf(vec(-1.6, .74, -1.2), vec(1.4, .32, 1.6))

fun pictures(world: Move): Sightings {
    val sight = Sightings(rig)
    val patch = Patch(700, 500, 224, 232, ByteArray(224 * 232 * 3))
    for ((k, point) in points.withIndex()) repeat(10) { n ->
        val i = 10 * k + n
        val target = world.at(point)
        val h = facing(world.p, target)
        val pose = Pose(i * .4, h.r, h.p, DoubleArray(3), DoubleArray(3))
        val ray = sub(target, h.p)
        val crop = Sight(i, pose, listOf(patch, patch), .9)
        sight.take(listOf(Spot(.9, h.p, unit(ray), norm(ray), crop, emptyList())))
    }
    check(sight.spotted.size == 2)
    return sight
}

fun solve(sight: Sightings, list: List<Station>): Progress? {
    val shape =
        if (kindOf(list) == 1)
            Shape("1.square", DoubleArray(square.points.size) { square.points[it] * 1.02 })
        else square
    val live = Live(rig, layoutOf(list), listOf(shape), outlines, sight = sight)
    val ok = live.settle() && live.confirmHousing()
    System.err.println("solve $ok ${live.report()}")
    return if (ok) surveyProgress(live, true) else null
}

// A wrong initial layout must not contaminate a later fit of the same observations.
fun checkPictures() {
    val raw = Move(rot(0.0, Math.toRadians(116.0), 0.0), vec(.46, -.97, -.37))
    val list = points.mapIndexed { i, p -> Station("test$i", 2, raw * facing(p, Move.NONE.p)) }
    lateGeneration(list)
    for (world in listOf(Move.NONE, afterSleep)) {
        val sight = pictures(world)
        val bad =
            list.mapIndexed { i, s ->
                if (i == 0) s
                else Station(s.id, s.kind, Move(s.at.r, add(s.at.p, vec(.6, .45, .0))))
            }
        solve(sight, bad)
        val result = checkNotNull(solve(sight, list))
        check(result.others.isEmpty() || result.margin >= 12)
        answerOf(list, result).forEachIndexed { i, s ->
            check(norm(sub(s.at.p, world.at(points[i]))) < .002)
        }
    }
}

// The PC learns the generation after the cameras have closed, one station at a time.
private fun lateGeneration(list: List<Station>) {
    val unknown = list.map { Station(it.id, 0, it.at) }
    val first = unknown.mapIndexed { i, s -> if (i == 0) Station(s.id, 1, s.at) else s }
    val sight = pictures(Move.NONE)
    val measured = checkNotNull(solve(sight, unknown))
    check(measured.shape?.generation == "2")
    val fit =
        Found("room", answerOf(unknown, measured), list = unknown, bodies = bodiesOf(measured), at = bootTime())
    check(fit.fits(unknown) && fit.fits(list))
    check(!fit.fits(first)) { "kept the 2.0 fit for a 1.0 station" }
    check(fit.canRefit(first) && fit.canRefit(first.take(1)))
    check(!fit.moved("next", afterSleep).fits(first))
    check(!fit.canRefit(listOf(Station("other", 1, Move.NONE))))
    val corrected = checkNotNull(solve(sight, first))
    check(corrected.shape?.generation == "1")
    check(corrected.stations.map { it.seen } == measured.stations.map { it.seen })
    val next = Found("room", answerOf(first, corrected), list = first, bodies = bodiesOf(corrected), at = bootTime())
    check(next.fits(first) && next.fits(unknown) && !next.fits(list))

    // Only a newly reported third station tells the generation of this system.
    val third = unknown + Station("third", 2, Move.NONE)
    check(fit.fits(third))
    check(!next.fits(third) && next.canRefit(third)) { "ignored the generation of a new station" }
    val refit = checkNotNull(solve(sight, third))
    check(refit.shape?.generation == "2" && refit.stations.map { it.seen } == listOf(10, 10, 0))
}
