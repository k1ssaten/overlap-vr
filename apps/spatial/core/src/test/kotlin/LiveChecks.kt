package io.github.haor.overlap.core

import kotlin.math.PI
import kotlin.math.sin

private val square =
    Shape("square", doubleArrayOf(-.04, -.04, 0.0, .04, -.04, 0.0, .04, .04, 0.0, -.04, .04, 0.0))

internal fun idealRoom(
    places: List<DoubleArray>,
    visible: Int,
    clip: Boolean = false,
    reading: Net? = null,
    overlap: Boolean = false,
    saved: Sightings? = null,
): Live {
    val lenses = DoubleArray(33)
    for (i in listOf(0, 9)) {
        lenses[i] = 800.0
        lenses[i + 1] = 800.0
        lenses[i + 2] = PW * .5
        lenses[i + 3] = PH * STRETCH * .5
    }
    val layout = Layout(places.mapIndexed { k, p -> Listed("s$k", facing(p, Move.NONE.p).r, p) })
    // The outline is exactly where the projection puts it.
    val net =
        object : Net {
            private val maps = Array(2) { FloatArray(48 * 48 * 2) { if (it % 2 == 0) 0f else -1f } }

            override fun run(left: FloatArray, right: FloatArray) = maps
        }
    val rig = Rig(lenses, 1.0, image = ImageSize.PICO)
    val live =
        Live(
            rig,
            layout,
            listOf(square),
            reading ?: net,
            sight = saved ?: Sightings(rig),
            overlap = overlap,
        )
    val patch = Patch(700, 500, 224, 232, ByteArray(224 * 232 * 3))
    repeat(10 * visible) { i ->
        val k = i / 10
        val pose =
            Pose(
                i * .4,
                facing(Move.NONE.p, places[k]).r,
                Move.NONE.p,
                DoubleArray(3),
                DoubleArray(3),
            )
        val right = if (!clip || i % 10 % 3 == 0) patch else Patch(0, 0, 1, 1, ByteArray(3))
        val sight = Sight(i, pose, listOf(patch, right), .9)
        live.sight.take(
            listOf(Spot(.9, pose.p, unit(places[k]), norm(places[k]), sight, emptyList()))
        )
    }
    return live
}

/** Two stations can be close in direction but well apart in depth. */
internal fun twoInOnePicture() {
    val places = listOf(vec(0.0, .0, -2.5), vec(.22, .0, -4.5))
    val live = idealRoom(places, 0)
    val patch = Patch(700, 500, 224, 232, ByteArray(224 * 232 * 3))
    repeat(12) { i ->
        val eye = vec(.04 * sin(i.toDouble()), .0, .0)
        val pose = Pose(.4 * i, Move.NONE.r, eye, DoubleArray(3), DoubleArray(3))
        live.sight.take(
            places.map {
                val v = sub(it, eye)
                val sight = Sight(i, pose, listOf(patch, patch), .9)
                Spot(.9, eye, unit(v), norm(v), sight, emptyList())
            }
        )
    }
    check(
        "two detections per picture can finish a measurement",
        live.settle() && live.seen.all { it >= Guide.PICTURES },
    ) {
        "${live.sight.groups} groups, ${live.seen} pictures"
    }
}

/** A full sweep starts at the pose found from four samples per station. */
internal fun tiltedSweep() {
    val places = listOf(vec(.0, .0, -2.0), vec(.0, .0, 2.0), vec(2.0, .0, -.5), vec(-1.5, .0, .8))
    for (count in listOf(2, 4)) {
        val live = idealRoom(places.take(count), 0)
        val q = DoubleArray(size(live.layout))
        q[1] = 1.4 * PI / 180
        mv(worldTurn(q), places.first()).copyInto(q, 3)
        // Both outlines fit, but a 1.4 degree turn about station zero would miss the far crop.
        val patch = Patch(776, 590, 72, 52, ByteArray(72 * 52 * 3))
        val views =
            List(count * 10) { i ->
                val k = i / 10
                val at = stationPlace(q, live.layout, k)
                val head = facing(Move.NONE.p, at)
                val pose = Pose(.25 * i, head.r, head.p, DoubleArray(3), DoubleArray(3))
                k to Sight(i, pose, listOf(patch, patch), .9)
            }
        val fit = live.refine(q, views, 0, 3)
        check("all $count stations survive a tilted sweep", fit?.seen == List(count) { 10 }) {
            "seen ${fit?.seen}"
        }
        check(
            "the pose still places the far station",
            norm(sub(stationPlace(fit!!.q, live.layout, 1), stationPlace(q, live.layout, 1))) < .005,
        )
        check(
            "a tilt cannot make exchanged views fit",
            live.refine(q, views.map { (k, v) -> (k xor 1) to v }, 0, 3) == null,
        )
    }
}

internal fun sweep(
    places: List<DoubleArray>,
    step: Double,
    listed: List<DoubleArray> = places,
): Live {
    val live = idealRoom(listed, 0)
    val patch = Patch(700, 500, 224, 232, ByteArray(224 * 232 * 3))
    for ((k, p) in places.withIndex()) repeat(12) { i ->
        val side = unit(cross(p, vec(.0, 1.0, .0)))
        val eye = mul(side, step * (i / 11.0 - .5))
        val id = 12 * k + i
        val pose = Pose(.25 * id, facing(eye, p).r, eye, DoubleArray(3), DoubleArray(3))
        val view = Sight(id, pose, listOf(patch, patch), .9)
        val ray = sub(p, eye)
        live.sight.take(listOf(Spot(.9, eye, unit(ray), norm(ray), view, emptyList())))
    }
    return live
}

internal fun confirmedViews() {
    queuedOutlines()
    val points = listOf(vec(-1.3, .2, -1.7), vec(1.4, .1, -1.2), vec(-.9, .1, 1.6))
    val sight = sweep(points, 1.6).sight
    fun checkAt(offset: Double, extra: Boolean = false, late: Boolean = true): Map<Int, Int> {
        val positions = points.dropLast(1) + listOf(add(points.last(), vec(offset, .0, .0)))
        val all = if (extra) positions + listOf(points.last()) else positions
        val p =
            Progress(
                Live.Phase.ALIGNED,
                emptyList(),
                all.mapIndexed { k, at -> Measured(Move(Move.NONE.r, at), if (k < 2) 12 else 0, .0) },
                true,
                lateFit = if (late) LateFit(1.0, .0) else null,
            )
        return sight.confirmedViews(p)
    }
    check("separate rays can complete the picture", checkAt(.02) == mapOf(2 to 12))
    for (m in listOf(.1, .2, .5)) {
        check("a moved station stays uncounted", checkAt(m).isEmpty())
    }
    check("one witness cannot confirm two places", checkAt(.02, extra = true).isEmpty())
    check("the guide still decides during a visit", checkAt(.0, late = false).isEmpty())
}

/** The solver receives two sweeps together. The last picture of each clips its outline. */
private fun queuedOutlines() {
    val points = listOf(vec(-1.3, .2, -1.7), vec(1.4, .1, -1.2))
    val source = sweep(points, 1.0).sight
    val net =
        object : Net {
            override fun run(left: FloatArray, right: FloatArray) =
                Array(2) { FloatArray(48 * 48 * 2) { if (it % 2 == 0) 0f else -1f } }
        }
    val shapes = listOf(Shape("1.0", square.points), Shape("2.0", square.points))
    val sight = Sightings(source.rig, Judge(source.rig, shapes, square.points, net))
    val batch = source.places.flatMapIndexed { k, place ->
        val station = facing(points[k], Move.NONE.p)
        place.spots.map { s ->
            val rays = square.points.toList().chunked(3).map { unit(sub(station.at(it.toDoubleArray()), s.o)) }
            val t = s.sight
            val view =
                if (s !== place.spots.last()) t
                else Sight(t.id, t.pose, List(2) { Patch(0, 0, 1, 1, ByteArray(3)) }, .55)
            Spot(view.score, s.o, s.r, s.z, view, rays)
        }
    }
    sight.take(batch, lens = false)
    check("both sweeps have usable outlines in this batch", sight.spotted.count { it.enoughAlone } == 2)
}

internal fun staleStation() {
    lostPlacement()
    val places =
        listOf(vec(-1.3, .25, -1.7), vec(1.4, .05, -1.2), vec(-.9, .1, 1.6), vec(.5, .4, 2.5))
    for (count in 3..4) {
        val actual = places.take(count)
        // A station near the same ray but 65 cm too far away.
        val list = actual.dropLast(1) + mul(unit(actual.last()), norm(actual.last()) + .65)
        val live = sweep(actual, 1.6, list)
        check("use the consistent stations", live.settle() && live.seen.last() == 0) {
            live.report().joinToString()
        }
        val answer = surveyProgress(live, true)
        check("only the bad listing is marked", live.sight.misplaced(answer) == count - 1) {
            live.report().joinToString() + live.sight.witnesses.map { it.rangeSD }
        }
        val trusted = checkNotNull(answer.known).without(count - 1)
        check(
            "only the measured positions can serve for recovery",
            trusted.bodies.size == count - 1 && trusted.seen == (0 until count - 1).toList(),
        )
        check(live.sight.outlier(answer.stations.map { it.at.p }, live.seen, .0) == null)
        check(
            "the bad range cannot pull the room",
            actual.dropLast(1).indices.all { norm(sub(live.place(it)!!, actual[it])) < .005 },
        )
        val fixed = idealRoom(actual, 0, saved = live.sight)
        check(
            "a corrected list uses the same pictures",
            fixed.settle() && fixed.seen.all { it >= 8 },
        )
        check(fixed.sight.misplaced(surveyProgress(fixed, true)) == null)
        val hidden = sweep(actual.dropLast(1), 1.6, list)
        check(
            "a hidden station is not a bad listing",
            hidden.settle() && hidden.sight.misplaced(surveyProgress(hidden, true)) == null,
        )
        if (count == 4) {
            // The first pair cannot exclude a bad fourth station. The other three can.
            val pair = sweep(actual.take(2), 1.6, list)
            check(pair.settle())
            val saved = surveyProgress(pair, true)
            for (place in live.sight.places)
                place.measured(Judge.Seen(.0, facing(place.at, Move.NONE.p), trusted.shape))
            live.sight.take(emptyList(), most = 0)
            val bad = live.sight.conflictingStation(live.layout)
            check(
                "new evidence rules out the saved pair",
                bad == 3 && live.sight.misplaced(saved) != bad,
            )
            check(live.sight.misplaced(answer) == bad)
            check(live.sight.conflictingStation(fixed.layout) == null)
        }
    }
}

private fun lostPlacement() {
    val pair = listOf(vec(-1.0, .0, -1.8), vec(1.0, .0, -1.8))
    val live = sweep(pair, .8, pair + vec(.0, .0, 2.0))
    check(live.settle())
    val eyes = live.result!!.used.first().second.eyes
    fun look(i: Int, eye: DoubleArray): Spot {
        val at = pair[i % 2]
        val pose = Pose(6.0 + .4 * i, facing(eye, at).r, eye, DoubleArray(3), DoubleArray(3))
        val ray = sub(at, eye)
        return Spot(.9, eye, unit(ray), norm(ray), Sight(24 + i, pose, eyes, .9), emptyList())
    }
    repeat(5) { live.feed(listOf(look(it, Move.NONE.p))) }
    val guide = Guide(live.layout)
    val saved = surveyProgress(live).refreshed(listOf(look(5, Move.NONE.p)), 8.1)
    check(guide.next(8.1, Move.NONE, saved).canFinish)
    live.feed(listOf(look(9, vec(.0, .0, -1.5))))
    check(live.result == null && live.sight.groups == 0)
    check("a cleared survey cannot finish with the old pair", !saved.trackable)
    check(guide.next(31.0, Move.NONE, surveyProgress(live)).step != Step.DONE)
    check(guide.finish == null)
}

internal fun correctedList() {
    val places =
        listOf(vec(-1.9, .0, -1.0), vec(1.7, .0, -1.3), vec(-1.4, .0, 1.6), vec(.5, .0, 2.0))
    val tilt = rot(1.4 * PI / 180, .0, .0)
    val early = places.mapIndexed { k, p -> mv(tilt, if (k == 3) add(p, vec(.65, .0, .0)) else p) }
    val poor = idealRoom(early, 0)
    // Only the centred outlines fit these crops. No other view is available after this sweep.
    val patch = Patch(772, 596, 80, 40, ByteArray(80 * 40 * 3))
    for ((k, p) in places.withIndex()) repeat(10) { i ->
        val id = 10 * k + i
        val pose =
            Pose(.3 * id, facing(Move.NONE.p, p).r, Move.NONE.p, DoubleArray(3), DoubleArray(3))
        val t = Sight(id, pose, listOf(patch, patch), .9)
        poor.sight.take(listOf(Spot(.9, pose.p, unit(p), norm(p), t, emptyList())))
    }
    check("the provisional list cannot place the pictures", !poor.settle()) {
        poor.report().joinToString()
    }
    val fixed = idealRoom(places, 0, saved = poor.sight)
    check(
        "the level list can finish without new views",
        fixed.settle() && fixed.seen.all { it == 10 },
    ) {
        fixed.report().joinToString()
    }
}

/** The same completed sweep must still work as the PC lists more stations. */
internal fun lateSweep() {
    growingList(clip = false)
    growingList(clip = true)
}

private fun growingList(clip: Boolean) {
    val mounts =
        listOf(vec(-1.6, .1, -1.5), vec(1.7, .2, -1.7), vec(.0, .0, 1.2), vec(1.7, .2, 1.3))
    // The centre stripe marks the true outline. A crop that misses it has no usable reading.
    val net =
        object : Net {
            val clear = Array(2) { FloatArray(48 * 48 * 2) { if (it % 2 == 0) 0f else -2f } }
            val blurred = Array(2) { FloatArray(48 * 48 * 2) { if (it % 2 == 0) 0f else 1f } }

            override fun run(left: FloatArray, right: FloatArray) =
                if (left[6 * (CROP * (CROP / 2) + CROP / 2)] > 0f) clear else blurred
        }
    val rgb = ByteArray(200 * 200 * 3) { if (it / 3 % 200 in 86..113) 100 else 0 }
    val patch = Patch(712, 516, 200, 200, rgb)
    val clipped = Patch(0, 0, 1, 1, ByteArray(3))
    fun frame(k: Int, i: Int): List<Spot> {
        val p = mounts[k]
        val eye = vec(i / 10.0 - .55, .0, .0)
        val id = k * 12 + i
        val pose = Pose(.3 * id, facing(eye, p).r, eye, DoubleArray(3), DoubleArray(3))
        val right = if (clip && k == 2 && i in listOf(1, 2, 4, 6, 9)) clipped else patch
        val view = Sight(id, pose, listOf(patch, right), .9)
        // The finder consistently puts the third station to one side.
        val ray = sub(if (k == 2) add(p, vec(.027, .0, .0)) else p, eye)
        return listOf(Spot(.9, eye, unit(ray), norm(ray), view, emptyList()))
    }
    // The order is already known when the new rays first give a reliable range.
    if (!clip) {
        val live = idealRoom(mounts, 0, reading = net)
        for (k in 0..1) repeat(12) { live.sight.take(frame(k, it)) }
        check(live.settle())
        for (k in 2..3) {
            repeat(12) { live.feed(frame(k, it)) }
            check(
                "new views must not displace a steady fit",
                live.steady && live.seen[k] == 12 &&
                    (0..k).all { norm(sub(live.place(it)!!, mounts[it])) < .03 },
            ) { live.report().joinToString() }
        }
    }
    val sight = idealRoom(mounts, 0).sight
    for (k in mounts.indices) repeat(12) { sight.take(frame(k, it)) }
    for (count in 2..4) {
        val live = idealRoom(mounts.take(count), 0, reading = net, saved = sight)
        val ok = live.settle() && live.confirmHousing()
        check(
            "keep the order and use the full sweep with $count stations",
            ok &&
                surveyProgress(live, true, late = true).trackable &&
                live.seen.indices.all {
                    if (clip && it == 2) live.seen[it] == 7 else live.seen[it] >= Live.MIN_VIEWS
                } &&
                live.seen.indices.all { norm(sub(live.place(it)!!, mounts[it])) < .03 },
        ) {
            live.report().joinToString()
        }
    }
}

internal fun inclinedTriangle() {
    val centres = listOf(vec(-1.2, .1, -1.3), vec(1.6, .2, -.8), vec(.1, -.2, 1.5))
    val turn = rot(1.4 * PI / 180, .0, .0)
    val live = sweep(centres, 1.2, centres.map { mv(turn, it) })
    check(
        "a level initial guess must not pin the triangle",
        live.settle() && centres.indices.all { norm(sub(live.place(it)!!, centres[it])) < .005 },
    ) {
        live.report().first()
    }
    // A crop centred on each observed mount must still show its outline even when
    // the rigid prediction is several centimetres away.
    val fit = checkNotNull(live.result)
    val start = fit.q.copyOf().also { it[4] += .07 }
    val small = Patch(756, 582, 112, 68, ByteArray(112 * 68 * 3))
    val views = fit.used.map { (k, v) -> k to Sight(v.id, v.pose, listOf(small, small), v.score) }
    val fixed = live.refine(start, views, 0, 3)
    check(
        "rays centre the crops but the observations determine the room",
        fixed != null &&
            fixed.seen.all { it >= 8 } &&
            centres.indices.all {
                norm(sub(stationPlace(fixed.q, live.layout, it), centres[it])) < .005
            },
    )
}

internal fun measuredTriangle() {
    val places = listOf(vec(-1.2, .1, -1.3), vec(1.6, .2, -.8), vec(.1, -.2, 1.5))
    fun survey(step: Double): Live {
        val live = sweep(places, step)
        check(live.settle() && live.margin >= Live.PLAIN) { live.report().first() }
        return live
    }
    val good = survey(1.2)
    val q = good.result!!.solution.q
    q[8] = 3 * PI / 180
    check("independent centres confirm the placement despite one tilted body", good.sound)
    q[11] = -q[8]
    check("two suspect directions still need another measurement", !good.sound)
    q[11] = .0
    q[3] += .07
    check("the independent placement disagrees at the hand", !good.sound)
    val still = survey(.0)
    still.result!!.solution.q[8] = 3 * PI / 180
    check("the rigid list cannot confirm itself", !still.sound)
}

internal fun croppedViews() {
    val points = listOf(vec(0.0, 0.0, -2.0), vec(0.0, 0.0, 2.0))
    val live = idealRoom(points, 2, clip = true)
    val ready = live.settle()
    check("discarded crops cannot fill the guide", !ready && live.seen == listOf(4, 4)) {
        "ready=$ready, seen=${live.seen}, used=${live.result?.n}"
    }
    val trial = idealRoom(points, 2, clip = true, overlap = true)
    check(
        "early network reads keep the same views after clipping",
        trial.settle() == ready &&
            trial.seen == live.seen &&
            trial.result!!.q.contentEquals(live.result!!.q),
    )
    val oneSide =
        live.result!!.used.map { (k, s) ->
            k to if (k == 0) s else Sight(s.id, s.pose, emptyList(), s.score)
        }
    val unused =
        object : Net {
            override fun run(left: FloatArray, right: FloatArray): Array<FloatArray> =
                error("the other station has no usable crops")
        }
    val empty = idealRoom(points, 0, reading = unused, overlap = true)
    check(empty.refine(live.result!!.q, oneSide, 0, 2) == null)
    val sample = live.result!!.used.first().second
    // While the first fit ran, the camera kept going. Its first queued view is too soon.
    val last = live.result!!.used.last().second.pose
    val batch =
        List(6) { i ->
            val p = Pose(last.t + (i + 1) * .125, last.r, last.p, last.w, last.v)
            Spot(.9, p.p, unit(points[1]), 2.0, Sight(20 + i, p, sample.eyes, .9), emptyList())
        }
    var shown = emptyList<Int>()
    live.feed(batch) { shown = live.seen }
    check("show the sweep before comparing station orders", shown == listOf(4, 7))
    check("keep spaced views from the queue", live.seen == listOf(4, 7)) { "${live.seen}" }
    repeat(20) { i ->
        val at = live.place(i % 2)!!
        val pose =
            Pose(
                10 + i * .4,
                facing(Move.NONE.p, at).r,
                Move.NONE.p,
                DoubleArray(3),
                DoubleArray(3),
            )
        val sight = Sight(30 + i, pose, sample.eyes, .9)
        live.feed(listOf(Spot(.9, pose.p, unit(at), norm(at), sight, emptyList())))
    }
    check("clear views can replace the discarded ones", live.sound && live.seen.all { it >= 8 })
}

/** A wall mirror at z = 0.25 shows a second pair with the same spacing. */
internal fun reflectedPair() {
    val actual = listOf(vec(-1.2, .0, -1.4), vec(1.2, .0, -1.4))
    val reflected = actual.map { vec(it[0], it[1], .5 - it[2]) }
    val patch = Patch(700, 500, 224, 232, ByteArray(224 * 232 * 3))
    // Mark the reflected crops red so the network can report a different spread.
    val red = Patch(700, 500, 224, 232, ByteArray(224 * 232 * 3) { if (it % 3 == 0) 100 else 0 })
    fun room(spread: Float) =
        idealRoom(
            actual,
            0,
            reading =
                object : Net {
                    override fun run(left: FloatArray, right: FloatArray): Array<FloatArray> {
                        val blur = if (left[0] > left[1]) spread else -1f
                        return Array(2) {
                            FloatArray(48 * 48 * 2) { if (it % 2 == 0) 0f else blur }
                        }
                    }
                },
        )
    var id = 0
    fun pictures(pair: List<DoubleArray>, crosses: Boolean = false) =
        pair.flatMap { at ->
            List(10) {
                val head = vec(.4 * (it / 9.0 - .5), .0, if (crosses && it == 2) .45 else .0)
                val pose = Pose(.25 * id, facing(head, at).r, head, DoubleArray(3), DoubleArray(3))
                val crop = if (at[2] > 0) red else patch
                val shot = Sight(id++, pose, listOf(crop, crop), .9)
                val ray = sub(at, head)
                Spot(.9, pose.p, unit(ray), norm(ray), shot, emptyList())
            }
        }
    fun real(live: Live, expected: List<DoubleArray> = actual) =
        live.sound &&
            (listOf(live.result!!.q) + live.others).all { q ->
                expected.all { p ->
                    expected.indices.any { k ->
                        norm(sub(stationPlace(q, live.layout, k), p)) < .001
                    }
                }
            }
    for (spread in listOf(-1f, -1.2f, .1f)) {
        val together = room(spread)
        together.sight.take(pictures(reflected) + pictures(actual))
        check(
            "the real pair survives even a sharper reflection",
            together.settle() && real(together),
        ) {
            together.report().first()
        }
    }

    // Across the mirror, a real station and a reflection can also fit the listed span.
    val near = actual.map { vec(it[0], .0, -1.1) }
    val mixed = idealRoom(near, 0)
    mixed.sight.take(pictures(near) + pictures(near.map { vec(it[0], .0, 1.6) }))
    check("a mixed pair still contains an image", mixed.settle() && real(mixed, near))

    // No picture proves the side of a plane through the observer.
    val uncertain = room(-1f)
    uncertain.sight.take(pictures(actual.map { vec(it[0], it[1], -it[2]) }) + pictures(actual))
    check(
        "equidistant pairs stay undecided",
        !uncertain.settle() && uncertain.phase == Live.Phase.UNSURE,
    )

    // The four views sampled for ranking miss a step across the proposed mirror.
    val crossed = room(-1f)
    crossed.sight.take(pictures(reflected, crosses = true) + pictures(actual))
    check(
        "a camera crossed the proposed mirror",
        !crossed.settle() && crossed.phase == Live.Phase.UNSURE,
    )

    // A closer lookalike is no basis for a decision unless the same plane explains both bodies.
    val shifted = room(-1f)
    shifted.sight.take(pictures(reflected.map { add(it, vec(.45, .0, .0)) }) + pictures(actual))
    check(
        "one plane must explain both images",
        !shifted.settle() && shifted.phase == Live.Phase.UNSURE,
    )

    for (imageFirst in listOf(true, false)) {
        val live = room(-1f)
        live.sight.take(pictures(if (imageFirst) reflected else actual))
        check("one pair alone fits", live.settle())
        val initial = live.result
        val later = pictures(if (imageFirst) actual else reflected)
        for (frame in later.chunked(4)) live.feed(frame)
        check("the real pair survives either viewing order", real(live)) { live.report().first() }
        if (!imageFirst) check("the mirror must not restart a real fit", live.result === initial)
    }
}

internal fun manyOrders() {
    fun ring(n: Int) =
        idealRoom(List(n) { mv(rot(0.0, it * 2 * PI / n, 0.0), vec(0.0, 0.0, -2.0)) }, n)
    val four = ring(4)
    check("four orders fit the link", four.settle() && four.others.size == 3)
    // The coarse range can drift towards a different pair while the stereo fit stays put.
    val opposite = listOf(vec(.0, .0, -2.0), vec(.0, .0, 2.0), vec(2.0, .0, .0), vec(-2.0, .0, .0))
    val pair = idealRoom(opposite, 2)
    check("four orders from two opposite mounts", pair.settle() && pair.others.size == 3)
    val eyes = pair.result!!.used.first().second.eyes
    repeat(32) { i ->
        val p = opposite[i / 16]
        val head = Move.NONE.p
        val pose = Pose(10 + i * .4, facing(head, p).r, head, DoubleArray(3), DoubleArray(3))
        val sight = Sight(20 + i, pose, eyes, .91)
        pair.feed(listOf(Spot(.91, head, unit(p), 1.5, sight, emptyList())))
        check(
            "an unrelated pair cannot decide the order",
            pair.sound && pair.margin < Live.PLAIN && pair.others.size == 3,
        ) {
            "frame $i, ${pair.report().first()}"
        }
    }
    val five = ring(5)
    check("do not discard a tied fifth order", !five.settle()) { five.report().first() }
    for (n in listOf(4, 6)) faintStation(n)
}

/** A small height error can give a faint station enough support in just one order. */
private fun faintStation(n: Int) {
    val room =
        listOf(
            vec(-1.6, .0, -2.0),
            vec(1.6, .0, 2.0),
            vec(-1.6, .0, 2.0),
            vec(1.6, .0, -2.0),
            vec(-1.6, .0, .0),
            vec(1.6, .0, .0),
        ).take(n)
    val eye = Move.NONE.p
    val layout =
        Layout(
            room.mapIndexed { k, p ->
                val listed = if (k == n - 2) add(p, vec(.0, .005, .0)) else p
                Listed("s$k", facing(p, eye).r, listed)
            }
        )
    val memory =
        room.mapIndexed { k, p ->
            fun spot(i: Int): Spot {
                val pose = Pose(i * .4, facing(eye, p).r, eye, DoubleArray(3), DoubleArray(3))
                val score = if (k == n - 1) .76 else .9
                val sight = Sight(k * 10 + i, pose, emptyList(), score)
                return Spot(score, eye, unit(p), norm(p), sight, emptyList())
            }
            Place(spot(0)).apply { repeat(if (k == n - 1) 1 else 9) { take(spot(it + 1)) } }
        }
    val ways = Placements(layout, listOf(Shape("square", DoubleArray(0)))).candidates(memory)
    for (order in 0..1) {
        check(
            "stereo sees all pictures in order $order of $n",
            ways.any { w ->
                w.sights.size == memory.sumOf { it.spots.size } &&
                    w.sights.all { (k, s) -> s in memory[k xor order].spots }
            },
        )
    }
}

/** A half turn exchanges the two visible stations. The third is in a closet. */
internal fun hiddenStation() {
    val live = idealRoom(listOf(vec(0.0, 0.0, -2.0), vec(0.0, 0.0, 2.0), vec(3.0, 1.0, .5)), 2)
    val layout = live.layout
    check("two visible stations suffice", live.settle()) { live.report().first() }
    check(
        "both orders reach the PC",
        live.margin < Live.PLAIN &&
            live.others.any { norm(sub(stationPlace(it, layout, 0), live.place(1)!!)) < .01 },
    )
    val answer = live.result ?: return
    val q = answer.q
    val one = answer.used.filter { it.first == 0 }
    val cut = Sight(30, one.first().second.pose, emptyList(), .9)
    val before = live.reads
    check("one station left after cropping", live.refine(q, one + (1 to cut), 0, 1) == null)
    check("no network reads for a lone crop", live.reads == before)
    // Both stations are level here. Opposite yaw errors do not rotate the room.
    q[7] = 4 * PI / 180
    q[10] = -q[7]
    check("independent yaw corrections", live.sound)
    // The user's room, 2026-12-27: a limit of 3 degrees held a correct answer back for 8 s.
    q[7] = -4.2 * PI / 180
    q[10] = -2.1 * PI / 180
    check("listed directions can be off the same way", live.sound)
    q[7] = 7 * PI / 180
    q[10] = q[7]
    check("the stations disagree with the room turn", !live.sound)
}

internal fun sameDirection() {
    val sight = Sightings(Rig(DoubleArray(33), 1.0, image = ImageSize.PICO))
    for ((i, range) in listOf(1.5, 3.5, 1.5, 3.5).withIndex()) {
        val pose = Pose(i * .4, Move.NONE.r, Move.NONE.p, DoubleArray(3), DoubleArray(3))
        val s = Sight(i, pose, emptyList(), .9)
        sight.take(listOf(Spot(.9, pose.p, vec(0.0, 0.0, -1.0), range, s, emptyList())))
    }
    check(
        "a second range alone cannot create a station",
        sight.spotted.size == 1 && sight.groups == 1,
    )

    val live = idealRoom(listOf(vec(0.0, 0.0, -2.0), vec(0.0, 0.0, 2.0), vec(.02, 0.0, -4.0)), 2)
    check("initial pair", live.settle())
    val near = live.place(0)!!
    val sample = live.result!!.used.first { it.first == 0 }.second
    repeat(10) { i ->
        val pose =
            Pose(
                10 + i * .4,
                facing(Move.NONE.p, near).r,
                Move.NONE.p,
                DoubleArray(3),
                DoubleArray(3),
            )
        val sight = Sight(30 + i, pose, sample.eyes, .9)
        live.feed(listOf(Spot(.9, pose.p, unit(near), norm(near), sight, emptyList())))
    }
    check(
        "a station behind the visible one gets no pictures",
        live.sound && live.seen == listOf(14, 10, 0),
    )
}

internal fun sweepViews() {
    val station = vec(0.0, .3, -3.0)
    val positions =
        listOf(
            .0,
            .1,
            .2,
            .199,
            .14,
            .07,
            .0,
            -.1,
            -.2,
            -.199,
            -.1,
            .0,
            .05,
            .1,
            .11,
            .12,
            .13,
            .14,
        )
    val views = ArrayList<Sight>()
    for ((i, x) in positions.withIndex()) {
        val p = vec(x, .0, .0)
        val pose = Pose(.21 * i, facing(p, station).r, p, DoubleArray(3), DoubleArray(3))
        views += Sight(i, pose, emptyList(), .9)
        if (views.size > Live.KEEP) trimViews(views, station)
    }
    check(
        "both turning points survive the return to the middle",
        views.size == Live.KEEP && views.any { it.id == 2 } && views.any { it.id == 8 },
    )
    check("the last two pictures stay current", views.takeLast(2).map { it.id } == listOf(16, 17))
}

internal fun independentUpdates() {
    val live = idealRoom(listOf(vec(.0, .0, -2.0), vec(.0, .0, 2.0)), 2)
    check("the pair fits", live.settle())
    val initial = live.result!!
    val eyes = initial.used.first().second.eyes
    fun look(i: Int, p: DoubleArray) {
        val pose =
            Pose(10 + i * .3, facing(Move.NONE.p, p).r, Move.NONE.p, DoubleArray(3), DoubleArray(3))
        live.feed(
            listOf(Spot(.9, pose.p, unit(p), norm(p), Sight(25 + i, pose, eyes, .9), emptyList()))
        )
    }
    repeat(5) { look(it, vec(2.0, .0, .0)) }
    check("unrelated views cannot confirm the pair", live.result === initial && !live.steady)
    val guide = Guide(live.layout)
    guide.next(20.0, Move.NONE, surveyProgress(live))
    val times = listOf(22.6, 27.4, 32.6, 38.8, 44.3)
    repeat(5) {
        look(it + 5, live.place(0)!!)
        check("only updates to this fit count", live.steady == (it == 4))
        val shown = surveyProgress(live)
        val cue = guide.next(times[it], Move.NONE, shown)
        check("only the fifth solve can finish", (cue.step == Step.DONE) == (it == 4))
        if (it == 3) {
            check("wait for the last solve", guide.next(40.1, Move.NONE, shown).step != Step.RETRY)
        }
    }
}

/** The small sample can favour a housing that loses the other outlines of the sweep. */
internal fun otherHousing() {
    val places = listOf(vec(-1.4, .0, -1.0), vec(1.7, .0, -.8), vec(.0, .0, 1.5))
    val base = idealRoom(places, 0)
    fun box(height: Double) =
        Shape(
            "2.$height",
            doubleArrayOf(-.04, -height, .0, .04, -height, .0, .04, height, .0, -.04, height, .0),
        )
    val black = Patch(700, 500, 224, 232, ByteArray(224 * 232 * 3))
    val red = Patch(700, 500, 224, 232, ByteArray(224 * 232 * 3) { if (it % 3 == 0) 100 else 0 })
    val network =
        object : Net {
            override fun run(left: FloatArray, right: FloatArray): Array<FloatArray> {
                // Both shapes have the same width in the normalized crop.
                val square = left[(20 * CROP + 48) * 6 + 3] < 1f
                val blur = if (!square) -1f else if (left[0] > left[1]) 4f else -2f
                return Array(2) { FloatArray(48 * 48 * 2) { if (it % 2 == 0) 0f else blur } }
            }
        }
    val live = Live(base.rig, base.layout, listOf(box(.04), box(.02)), network)
    repeat(36) { i ->
        val p = places[i / 12]
        val pose =
            Pose(.3 * i, facing(Move.NONE.p, p).r, Move.NONE.p, DoubleArray(3), DoubleArray(3))
        val patch = if (i % 12 in listOf(0, 3, 7, 11)) black else red
        val view = Sight(i, pose, listOf(patch, patch), .9)
        live.sight.take(listOf(Spot(.9, pose.p, unit(p), norm(p), view, emptyList())))
    }
    check(
        "the other housing can explain the full set in the same order",
        live.settle() &&
            live.confirmHousing() &&
            live.result!!.shape == 1 &&
            places.indices.all { norm(sub(places[it], live.place(it)!!)) < .005 },
    ) {
        live.report().first()
    }
}

/** The head turns to a station and away from it. Those two views are blurred, the others are not. */
internal fun turningViews() {
    val places = listOf(vec(-1.4, .2, -1.6), vec(1.6, .1, 1.5))
    val base = idealRoom(places, 0)
    fun patch(red: Int) =
        Patch(700, 500, 224, 232, ByteArray(224 * 232 * 3) { if (it % 3 == 0) red.toByte() else 0 })
    val clear = patch(0)
    val smeared = patch(100)
    val network =
        object : Net {
            override fun run(left: FloatArray, right: FloatArray): Array<FloatArray> {
                val blur = if (left[0] > left[1]) 1f else -1f
                return Array(2) { FloatArray(48 * 48 * 2) { if (it % 2 == 0) 0f else blur } }
            }
        }
    fun look(smear: Set<Int>, turning: Double): Live {
        val live = Live(base.rig, base.layout, listOf(square), network)
        repeat(24) { i ->
            val p = places[i / 12]
            val turns = i % 12 in smear
            val eye = vec(.8 * (i % 12 / 11.0 - .5), .0, .0)
            val pose =
                Pose(
                    .3 * i,
                    facing(eye, p).r,
                    eye,
                    vec(.0, if (turns) turning else .1, .0),
                    DoubleArray(3),
                )
            val view = (if (turns) smeared else clear).let { Sight(i, pose, listOf(it, it), .9) }
            val ray = sub(p, eye)
            live.sight.take(listOf(Spot(.9, eye, unit(ray), norm(ray), view, emptyList())))
        }
        return live
    }
    val ends = look(setOf(0, 11), 2.4)
    check("views from a turn cannot hide a clear pair", ends.settle()) { ends.report().first() }
    check(places.indices.all { norm(sub(places[it], ends.place(it)!!)) < .005 })
    // Without a turn the same blur is all that is known of these stations.
    val still = look((0..11).toSet() - 5, .1)
    check("a place that stays unclear is refused", !still.settle())
}
