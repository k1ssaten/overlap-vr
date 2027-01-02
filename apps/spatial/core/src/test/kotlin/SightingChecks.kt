package io.github.haor.overlap.core

/**
 * Measured in a real room: a box on the wall under a station, a third of its size. Its outline put
 * it 5.4 m away, on a ray where the listed distance to the other station fitted.
 */
internal fun smallThing() {
    fun place(at: DoubleArray, size: Double, way: Double, first: Int = 0): Place {
        var p: Place? = null
        for (i in 0..11) {
            val eye = vec(way * i / 11, .01 * (i % 3), .0)
            val pose = Pose(i * .3, Move.NONE.r, eye, DoubleArray(3), DoubleArray(3))
            val to = sub(at, eye)
            val sight = Sight(first + i, pose, emptyList(), .6)
            val s = Spot(.6, eye, unit(to), norm(to) * size, sight, emptyList())
            p?.take(s) ?: Place(s).also { p = it }
        }
        return checkNotNull(p)
    }
    val box = vec(-.75, .36, -2.0)
    check("a thing a third of a station is none", place(box, 2.6, .14).strange)
    check("nor is one of twice the size", place(box, .45, .14).strange)
    check("a rough size after a small movement excludes nothing", !place(box, 1.65, .08).strange)
    check("without movement nobody can tell", !place(box, 2.6, .01).strange)
    for (size in listOf(.75, 1.0, 1.3)) for (way in listOf(.05, .14, .5))
        check("a station stays one", !place(box, size, way).strange)
    val far = place(vec(-.5, 1.0, -5.5), 1.1, .3)
    check("so does one far away", !far.strange)

    // The same angular size can be a small object nearby or a station far away.
    val near = place(box, 3.3, .02)
    val distant = place(mul(box, 3.3), 1.0, .02)
    fun preview(p: Place): List<Spotted> {
        val sight = Sightings(Rig.design(ImageSize.PICO))
        p.spots.forEach { sight.take(listOf(it), lens = false) }
        val last = p.spots.last()
        return sight.preview(listOf(last), last.sight.pose.t)
    }
    check(
        "a small object loses its dots before the solver can decide",
        !near.strange && near.crossing == null && preview(near).isEmpty(),
    )
    check("a station of the same apparent size keeps its dots", preview(distant).size == 1)
    // From another viewpoint the finder puts the same object on a new ray.
    val guide = Sightings(Rig.design(ImageSize.PICO))
    place(box, 3.3, .14).spots.forEach { guide.take(listOf(it), lens = false) }
    val moved = place(box, 3.3, .55).spots.last()
    check(
        "a new direction does not revive the dots",
        guide.preview(listOf(moved), moved.sight.pose.t).isEmpty(),
    )
    guide.clear()
    check(
        "a new survey has no rejected places",
        guide.preview(listOf(moved), moved.sight.pose.t).size == 1,
    )
    near.measured(Judge.Seen(.2, facing(box, Move.NONE.p), Shape("test", DoubleArray(0))))
    check("parallax alone cannot remove a measured outline", !near.tooSmall)

    // The other station of a list with 3.62 m between them, just behind the box.
    val station = vec(-.49, 1.05, -1.6)
    val layout =
        Layout(
            listOf(vec(.0, .0, .0), vec(1.95, .05, 3.05)).map {
                Listed("station", Move.NONE.r, it)
            }
        )
    val ways = Placements(layout, listOf(Shape("2.0-step", DoubleArray(0))))
    fun fits(way: Double) =
        ways.candidates(listOf(place(station, 1.0, way), place(box, 2.6, way, 100))).size
    check("a list can fit such a pair from one place", fits(.01) > 0)
    check("but not after some centimetres of movement", fits(.14) == 0)
}

/** A low finder score need not mean a poor outline. */
internal fun weakDetections() {
    blurredReturn()
    fun station(z: Double, count: Int): Spotted {
        val at = vec(0.0, 0.0, z)
        fun spot(i: Int): Spot {
            val eye = vec(.02 * i, .0, .0)
            val pose = Pose(i * .4, Move.NONE.r, eye, DoubleArray(3), DoubleArray(3))
            return Spot(
                .55,
                eye,
                unit(sub(at, eye)),
                norm(sub(at, eye)),
                Sight(i, pose, emptyList(), .55),
                emptyList(),
            )
        }
        val place = Place(spot(0))
        place.measured(Judge.Seen(.2, facing(at, Move.NONE.p), Shape("test", DoubleArray(0))))
        for (i in 1 until count) place.take(spot(i))
        return place.spotted()
    }
    // Before the PC has told the kind, a 2.0 can pass for a 1.0 at a wrong distance.
    fun shape(name: String) = Shape(name, DoubleArray(0))
    val mixed =
        Place(
            Spot(
                .9,
                vec(0.0, 0.0, 0.0),
                unit(vec(0.0, 0.0, -1.0)),
                2.0,
                Sight(
                    0,
                    Pose(0.0, Move.NONE.r, Move.NONE.p, DoubleArray(3), DoubleArray(3)),
                    emptyList(),
                    .9,
                ),
                emptyList(),
            )
        )
    for ((name, z) in listOf("1.0" to -2.3, "2.0-step" to -2.01, "1.0" to -2.31)) {
        mixed.clear++
        mixed.measured(Judge.Seen(.2, facing(vec(0.0, 0.0, z), Move.NONE.p), shape(name)))
    }
    mixed.narrow(setOf("2.0-step", "2.0-one-piece"))
    check(
        "only what was read as the listed kind counts",
        mixed.best[2] == -2.01 && mixed.clear == 1,
    )
    mixed.narrow(setOf("1.0"))
    check(
        "nothing is left of a wrong kind",
        !mixed.sharp && mixed.clear == 0 && mixed.best[2] == -2.0,
    )
    val guide = Guide(null)
    fun step(n: Int) =
        guide.next(
            6.0,
            Move.NONE,
            Progress(
                Live.Phase.LOOKING,
                listOf(station(-2.0, n), station(2.0, n)),
                emptyList(),
                false,
            ),
        )
    check("keep looking until enough pictures", step(8).step == Step.HOLD)
    val ready = step(16)
    check(
        "two full sets of clear pictures",
        ready.step == Step.MORE && ready.targets.count { it.part == 1.0 } == 2,
    )
}

/** In a four-station sweep the last outline went from 2 clear and 1 blurred to 2 of each. */
private fun blurredReturn() {
    val points =
        listOf(vec(-1.3, .2, -1.7), vec(1.4, .1, -1.2), vec(-.9, .1, 1.6), vec(1.3, .3, 1.5))
    val sight = sweep(points, 1.0).sight
    val shape = Shape("2.0", DoubleArray(0))
    val net = object : Net {
        override fun run(left: FloatArray, right: FloatArray) = error("already read")
    }
    sight.judge = Judge(sight.rig, listOf(shape), DoubleArray(0), net)
    for ((k, p) in sight.places.withIndex()) {
        val body = facing(points[k], Move.NONE.p)
        p.restore(Place.Reading(listOf(body, body), listOf(shape, shape), 0))
        p.judged = p.last
    }
    val last = sight.places.last()
    val guide = Guide(null)
    fun measured(t: Double, blurred: Int): Int {
        last.vague = blurred
        sight.take(emptyList(), most = 0, lens = false)
        val p = Progress(Live.Phase.LOOKING, sight.preview(emptyList(), t), emptyList(), false)
        return guide.next(t, Move.NONE, p).targets.count { it.known && it.part >= 1 }
    }
    check(measured(12.0, 1) == 4)
    check("a blurred return cannot undo two clear outlines at the measured range", measured(14.0, 2) == 4)
    check(measured(16.0, 4) == 4 && sight.rejected.isEmpty())
    check(sight.groups == 4 && PendingSweep(sight, 4, .0, 1.6).complete)

    // A single lucky outline on a lamp still loses to repeated unclear readings.
    val body = facing(points.last(), Move.NONE.p)
    last.restore(Place.Reading(listOf(body), listOf(shape), 0))
    last.judged = last.last
    check(measured(18.0, 3) == 3 && sight.groups == 3 && sight.rejected.size == 1)
}

/**
 * The finder's distance is rough, and it can be too long from one side and too short from the
 * other. One user saw three marks for two stations.
 */
internal fun onePlaceEach() {
    fun marks(stations: List<DoubleArray>, eyes: List<DoubleArray>, range: List<Double>): Int {
        val sight = Sightings(Rig(DoubleArray(33) { 1.0 }, 1.0, image = ImageSize.PICO))
        var n = 0
        for ((i, eye) in eyes.withIndex()) for (at in stations) repeat(6) {
            val o = add(eye, vec(.02 * it, 0.0, 0.0))
            val to = sub(at, o)
            val pose = Pose(n * .4, Move.NONE.r, o, DoubleArray(3), DoubleArray(3))
            val s = Sight(n++, pose, emptyList(), .9)
            sight.take(listOf(Spot(.9, o, unit(to), norm(to) * range[i], s, emptyList())))
        }
        return sight.spotted.size
    }
    val a = vec(-1.8, 2.0, -1.8)
    val b = vec(1.8, 2.0, -1.8)
    val walk = listOf(vec(-.6, 1.5, 0.0), vec(.7, 1.5, .4))
    val one = marks(listOf(a, b), walk, listOf(1.18, .84))
    check("one mark for each station after a walk", one == 2) { "$one marks" }
    // From the two eyes the directions cross between these stations.
    val crossed =
        marks(listOf(a, b), listOf(vec(-1.0, 2.0, 1.0), vec(1.0, 2.0, 1.0)), listOf(1.0, 1.0))
    check("two stations stay two", crossed == 2) { "$crossed marks" }
    val near = marks(listOf(a, add(a, vec(.4, 0.0, 0.0))), walk, listOf(1.0, 1.0))
    check("two things beside each other stay two", near == 2) { "$near marks" }
}

/** What the precise network has found from a wrong distance must not outlive a second viewpoint. */
internal fun wrongDistance() {
    val at = vec(0.0, 0.0, -2.0)
    fun seen(from: DoubleArray, range: Double, first: Int): Place {
        val to = sub(at, from)
        val spots =
            List(6) {
                val pose =
                    Pose((first + it) * .4, Move.NONE.r, from, DoubleArray(3), DoubleArray(3))
                val sight = Sight(first + it, pose, emptyList(), .9)
                Spot(.9, from, unit(to), norm(to) * range, sight, emptyList())
            }
        val p = Place(spots[0])
        for (i in 1..5) p.take(spots[i])
        val body = Move(Move.NONE.r, add(from, to, range))
        repeat(2) { p.measured(Judge.Seen(.3, body, Shape("test", DoubleArray(0)))) }
        p.clear = 2
        return p
    }
    for (range in listOf(.8, 1.0)) {
        val a = seen(vec(-.5, 0.0, 0.0), range, 0)
        a.take(seen(vec(.5, 0.0, 0.0), 1.0, 10))
        val off = norm(sub(a.best, at))
        check("places that agree are kept", a.clear == if (range < 1) 2 else 4) { "${a.clear}" }
        check("a wrong distance does not outlive a second side", off < .05) { "$off m" }
    }
    // Two clear readings can stop the judge before the user takes a step. Later pictures
    // can still reach the same place without starting a second one.
    val first = seen(vec(-.5, .0, .0), .95, 0)
    val initial = first.best
    val other = seen(vec(.5, .0, .0), .95, 10)
    for ((i, s) in other.spots.withIndex()) {
        first.take(s)
        if (i == 0)
            check(
                "one stray direction cannot move an outline",
                first.spotted().body!!.p.contentEquals(initial),
            )
    }
    val preview = first.spotted()
    check(
        "a step corrects the outline before the second station is known",
        norm(sub(preview.body!!.p, at)) < .01,
    )
    check("the preview leaves the measured position alone", preview.at.contentEquals(initial))
}

/** Without a list a 2.0 can pass for a 1.0, which would stand an eighth farther away. */
internal fun wrongSize() {
    val near = vec(.0, .0, -2.0)
    fun walk(first: Double, wide: Double, at: DoubleArray = near): Place {
        fun spot(i: Int): Spot {
            val eye = vec(wide * (i / 13.0 - .5), .0, .0)
            val pose = Pose(i * .3, Move.NONE.r, eye, DoubleArray(3), DoubleArray(3))
            val to = sub(at, eye)
            return Spot(.9, eye, unit(to), norm(to) * 1.05, Sight(i, pose, emptyList(), .9), emptyList())
        }
        val p = Place(spot(0))
        for (i in 1..13) {
            if (i in 2..3) {
                val eye = p.spots.last().o
                val body = Move(Move.NONE.r, add(eye, sub(at, eye), first))
                p.measured(Judge.Seen(.3, body, Shape(if (first > 1.05) "1.0" else "2.0", DoubleArray(0))))
                p.clear++
            }
            p.take(spot(i))
        }
        return p
    }
    val at = near
    val eye = vec(.12, .0, .0)
    fun slip(p: DoubleArray) = angle(sub(p, eye), sub(at, eye))
    val small = walk(1.13, .24)
    check("the first outlines slide off the station", slip(small.best) > .5)
    // The rough distances of the finder still pull a little: 5 mm at this station.
    val drawn = slip(small.spotted().body!!.p)
    check("the drawn outline follows all directions", drawn < .15) { "$drawn deg" }
    val wide = walk(1.13, .5)
    check("the movement shows the wrong size", wide.misjudged())
    check("the stored pictures are not read in a loop", !wide.misjudged())
    val shapes = wide.shapes.toList()
    fun look(z: Double) {
        val eye = wide.spots.last().o
        val body = Move(Move.NONE.r, add(eye, sub(at, eye), z))
        wide.measured(Judge.Seen(.3, body, Shape("2.0", DoubleArray(0))))
        wide.clear++
    }
    wide.again {}
    check("an unclear second look keeps the outline", wide.sharp && wide.shapes == shapes && wide.clear == 2)
    wide.again { look(1.4) }
    check("a worse one as well", wide.shapes == shapes)
    wide.vague = 1
    wide.again { look(1.0) }
    check("a clear one replaces it", wide.shapes.single().name == "2.0" && slip(wide.best) < .01)
    check("and is no further vote", wide.clear == 1 && wide.vague == 1)
    check("the right size stays", !walk(1.02, .5).misjudged())

    // A late look can pick the other generation without moving the median.
    val mixed = walk(1.02, .5)
    val larger = Shape("1.0", DoubleArray(0))
    val tilted = Move(rot(.0, .3, .0), mul(at, 1.12))
    mixed.measured(Judge.Seen(.3, tilted, larger))
    mixed.clear++
    val preview = mixed.spotted()
    check(
        "draw the shell and turn that fit the crossing",
        preview.shape!!.name == "2.0" && preview.body!!.r.contentEquals(Move.NONE.r),
    )
    mixed.narrow(setOf("1.0"))
    check("the list still has the original reading", mixed.spotted().shape === larger)

    // The same 10 cm range error looks smaller from farther away. No new shell was read.
    val steady = walk(1.0, .65)
    steady.measured(Judge.Seen(.5, Move(tilted.r, mul(at, 1.05)), larger))
    steady.clear++
    fun move(i: Int, z: Double) {
        val here = vec(.0, .0, z)
        val pose = Pose(.3 * i, Move.NONE.r, here, DoubleArray(3), DoubleArray(3))
        val ray = sub(at, here)
        steady.take(Spot(.9, here, unit(ray), norm(ray), Sight(i, pose, emptyList(), .9), emptyList()))
    }
    for ((i, z) in listOf(-.2, .1, -.3).withIndex()) {
        move(14 + i, z)
        check("a step alone cannot change the shell", steady.spotted().shape!!.name == "2.0")
    }
    val repeatView = Judge.Seen(.4, Move(tilted.r, at), larger)
    repeat(4) { steady.measured(repeatView) }
    check("rereading one picture does not give it four votes", steady.spotted().shape!!.name == "2.0")
    // Clearer views can still establish that this was a 1.0.
    for (i in 17..20) {
        move(i, -.3)
        steady.measured(Judge.Seen(.2, Move(tilted.r, at), larger))
        steady.clear++
    }
    check("stronger evidence can change the shell", steady.spotted().shape === larger)

    // Four percent is plausible at first. The same depth error is clear from closer up.
    val late = walk(.96, .5)
    check("the first crossing accepts the outline", late.away(eye) != null && !late.misjudged())
    val closer = vec(.55, .0, -.9)
    val pose = Pose(4.2, Move.NONE.r, closer, DoubleArray(3), DoubleArray(3))
    val ray = sub(at, closer)
    late.take(Spot(.9, closer, unit(ray), norm(ray), Sight(14, pose, emptyList(), .9), emptyList()))
    val measured = late.best
    val right = Move(rot(.0, .1, .0), at)
    late.redraw { Judge.Seen(.3, tilted, larger) }
    check("an outline at the wrong distance cannot replace it", late.spotted().shape!!.name == "2.0")
    late.redraw { Judge.Seen(.3, right, larger) }
    late.redraw { error("the correction still fits") }
    val corrected = late.spotted()
    check(
        "a later view corrects the drawing",
        corrected.shape === larger && corrected.body!!.r.contentEquals(right.r),
    )
    check("a drawing adds no measurement", measured.contentEquals(corrected.at) && late.clear == 2)
    late.narrow(setOf("2.0"))
    check("a list supersedes the drawing", late.spotted().shape!!.name == "2.0")

    // The back of a chair had the clear outline of a station of half the size.
    check("a station that is too small for its place is none", walk(1.6, .5).strange)
    check("without movement nobody can tell", !walk(1.6, .02).strange)
    check("a 1.0 in place of a 2.0 is still a station", !wide.strange && !walk(1.13, .5).strange)
    // Without a list a place is only complete when its size is certain.
    check("a side step confirms a station", walk(1.02, .3).spotted().confirmed && walk(1.13, .3).spotted().confirmed)
    check("no step, no proof", !walk(1.02, .05).spotted().confirmed)
    check("nor for a thing of half the size", !walk(1.6, .3).spotted().confirmed)
    val far = walk(1.02, .3, vec(.0, .0, -6.0)).spotted()
    check("a station far away can be complete too", far.confirmed && far.enoughAlone)
}

/** A user following FIND keeps turning until asked to hold still. */
internal fun turning() {
    val rig = Rig(DoubleArray(33), 1.0, image = ImageSize.PICO)
    val net =
        object : Net {
            override fun run(left: FloatArray, right: FloatArray): Array<FloatArray> =
                error("blurred picture")
        }
    val sight = Sightings(rig, Judge(rig, emptyList(), DoubleArray(0), net))
    val patch = Patch(0, 0, 1, 1, ByteArray(3))
    repeat(4) { i ->
        val pose = Pose(i * .4, Move.NONE.r, Move.NONE.p, vec(0.0, .6, 0.0), DoubleArray(3))
        val s = Sight(i, pose, listOf(patch, patch), .9)
        val frame = listOf(Spot(.9, pose.p, vec(0.0, 0.0, -1.0), 2.0, s, emptyList()))
        val mark = sight.preview(frame, pose.t).single()
        check("the guide sees the turn before the fit", mark.last == pose.t && mark.body == null)
        if (i == 0) check("a glimpse expires without a vote", sight.preview(frame, 1.0).isEmpty())
        sight.take(frame)
    }
    val p = Progress(Live.Phase.LOOKING, sight.spotted, emptyList(), false)
    val cue = Guide(null).next(1.2, Move.NONE, p)
    check("pause for a clear picture", cue.step == Step.HOLD && !cue.targets.first().known)
}

/** A turn can reveal another station, but cannot supply all its measurement pictures. */
internal fun steadyPictures() {
    val at = vec(.0, .0, -2.0)
    fun picture(i: Int, time: Double, speed: Double, score: Double, far: Double = 2.0): Spot {
        val eye = vec(.0018 * i, .0, .0)
        val pose = Pose(time, Move.NONE.r, eye, vec(.0, speed, .0), DoubleArray(3))
        val view = Sight(i, pose, emptyList(), score)
        return Spot(score, eye, unit(sub(at, eye)), far, view, emptyList())
    }
    val close = Place(picture(0, .0, .0, .86))
    repeat(14) { i -> close.take(picture(i + 1, (i + 1) * .4, .0, .92, 4.0)) }
    check("even a lower score can keep a close view", close.spots.any { it.sight.id == 0 })
    val place = Place(picture(0, .0, .0, .83))
    place.measured(Judge.Seen(.2, facing(at, Move.NONE.p), Shape("box", DoubleArray(0))))
    val guide = Guide(null)
    fun target(t: Double) =
        guide
            .next(
                t,
                Move.NONE,
                Progress(Live.Phase.LOOKING, listOf(place.spotted()), emptyList(), false),
            )
            .targets
            .first()
    repeat(45) { i ->
        val t = (i + 1) * .4
        place.take(picture(i + 1, t, 1.6, .99))
        check("a long turn does not fill the bar", target(t).part < 1)
    }
    repeat(4) { i ->
        val t = 18.4 + i * .4
        place.take(picture(i + 46, t, .05, .81))
        target(t)
    }
    check("the user can finish by holding still", target(19.6).part == 1.0)
    check(
        "a later high score cannot displace a clear view",
        place.spots.count { norm(it.sight.pose.w) < .5 } >= 4,
    )
}
