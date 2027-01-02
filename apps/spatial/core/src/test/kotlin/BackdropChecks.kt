package io.github.haor.overlap.core

import kotlin.math.IEEErem
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** Median over six typical hand positions, in the head frame at the time of the reference. */
private fun handErrorMM(guess: Move, truth: Move, head: Move): Double {
    val error = guess * truth.back()
    val distances =
        DoubleArray(6) { i ->
            val hand = head.at(vec(if (i < 3) -.3 else .3, -.25, -.3 - .2 * (i % 3)))
            norm(sub(error.at(hand), hand))
        }
    return 1000 * median(distances)
}

private enum class Wall {
    BOX,
    SHELVES,
    MOVED,
    LIGHT,
    DISTANT,
    EMPTY,
    POSTER,
    BOOKCASE,
    WHITE_BOOKCASE,
    MIRROR,
    MIRROR_SHIFT,
    MIRROR_TURN,
    MIRROR_COVER,
    PALE,
    PALE_TALL,
    PALE_GLASS,
    PALE_FURNITURE,
    PALE_LEFT,
    PALE_RIGHT,
    PALE_MOVED,
    LEFT,
    RIGHT,
    WIDE,
    REPEATED,
    OTHER,
    TWINS,
    UNEQUAL,
}

private val Wall.pale
    get() =
        this in
            listOf(
                Wall.PALE,
                Wall.PALE_TALL,
                Wall.PALE_GLASS,
                Wall.PALE_FURNITURE,
                Wall.PALE_LEFT,
                Wall.PALE_RIGHT,
                Wall.PALE_MOVED,
            )

/** A box with painted walls. No picture of a real room is needed to test the geometry. */
private class PaintedRoom(
    private val paint: Int,
    private val rig: Rig,
    /** 1: a box of 5 x 2.6 x 4.4 m. */
    private val large: Double = 1.0,
    private val wall: Wall = Wall.BOX,
    private val later: Boolean = false,
    private val both: Boolean = false,
) {
    private fun spot(x: Int, y: Int, wall: Int, paint: Int): Double {
        var h = x * 374761393 + y * 668265263 + wall * 2147483647 + paint * 1274126177
        h = (h xor (h ushr 13)) * 1274126177
        return ((h xor (h ushr 16)) and 255) / 255.0
    }

    private fun shade(a: Double, b: Double, wall: Int): Double {
        // Only the poster or the bookcase travelled to the other room.
        val ink =
            if (
                later &&
                    (this.wall == Wall.OTHER ||
                        this.wall == Wall.POSTER && wall != 30 ||
                        this.wall == Wall.BOOKCASE && wall < 50)
            )
                paint + 10000
            else paint
        fun tile(size: Double) =
            spot(
                floor(a / (size * large)).toInt(),
                floor(b / (size * large)).toInt(),
                wall + (100 * size).toInt(),
                ink,
            )
        return .5 * tile(.31) + .3 * tile(.11) + .2 * tile(.043)
    }

    private val pale = wall.pale
    private val mirror =
        when (wall) {
            Wall.PALE_GLASS,
            Wall.MIRROR_SHIFT,
            Wall.MIRROR_TURN -> true
            Wall.MIRROR_COVER -> later
            else -> false
        }
    private val turn = if (later && wall == Wall.MIRROR_TURN) .14 else .0
    private val normal = vec(sin(turn), .0, cos(turn))
    private val glass =
        when {
            wall == Wall.PALE_GLASS -> if (later) -.87 else -.74
            wall == Wall.MIRROR_COVER -> -.94
            later && wall == Wall.MIRROR_SHIFT -> -.58
            else -> -.85
        }

    /** What an eye sees along this ray. */
    private fun seen(o: DoubleArray, d: DoubleArray, reflected: Boolean = false): Double {
        if (wall == Wall.EMPTY) return .5
        var near = 99.0
        var face = 0
        for (axis in 0..2) {
            if (abs(d[axis]) < 1e-9) continue
            val side = large * if (d[axis] > 0) TOP[axis] else LOW[axis]
            val t = (side - o[axis]) / d[axis]
            if (t in .0..near) {
                near = t
                face = 2 * axis + if (d[axis] > 0) 1 else 0
            }
        }
        if (mirror && !reflected && dot(normal, d) < -.01) {
            val t = (normal[2] * glass - dot(normal, o)) / dot(normal, d)
            if (t in .0..near) {
                val point = add(o, d, t)
                val covered = wall == Wall.MIRROR_COVER
                if (!covered || abs(point[0] - .38) < .26 && point[1] in .85..2.15) {
                    // Trace the reflected ray to the real furniture on the other side.
                    return .88 * seen(point, add(d, normal, -2 * dot(normal, d)), true)
                }
            }
        }
        val axis = face / 2
        val a = (axis + 1) % 3
        val b = (axis + 2) % 3
        val x = o[a] + near * d[a]
        val y = o[b] + near * d[b]
        if (pale) {
            // The ceiling, most of the wall and the centre are plain.
            if (axis != 2 && !reflected) return .87
            val front = reflected || d[2] < 0
            var value = .79
            fun detail(
                distance: Double,
                centre: Double,
                w: Double,
                low: Double,
                high: Double,
                id: Int,
            ) {
                // Place the real objects behind the observer, twice the original mirror distance
                // nearer.
                val z = if (reflected) distance - 2 * .74 else if (front) -distance else distance
                val t = (z - o[2]) / d[2]
                if (t !in .0..near) return
                val u =
                    (if (front) 1 else -1) * (o[0] + t * d[0]) -
                        centre -
                        if (later && wall == Wall.PALE_FURNITURE) .38 else .0
                val v = o[1] + t * d[1]
                if (abs(u) > w || v !in low..high) return
                near = t
                val same = abs(u - .12 * (paint % 5 - 2)) < .10
                val ink = id + if (front || same) 0 else 200
                value = shade(u, v, ink)
                if (later) value = .56 * value + .44 * shade(u + .12, v - .06, ink + 400)
            }
            detail(2.13, -.25, .83, 2.2, 2.52, 29)
            detail(1.82, -.70, .37, .65, 1.28, 30)
            detail(1.61, .11, .26, .65, 1.08, 31)
            if (wall == Wall.PALE_MOVED && later) detail(1.51, .23, .16, .5, 1.65, 32)
            return value
        }
        if (wall == Wall.REPEATED) {
            return shade(x - .48 * floor(x / .48), y - .48 * floor(y / .48), 0)
        }
        if (wall == Wall.POSTER && face == 4 && abs(x) < 1.3 && y in .55..2.55) {
            return shade(x, y, 30)
        }
        if ((wall == Wall.BOOKCASE || wall == Wall.WHITE_BOOKCASE) && d[2] < 0) {
            val shift = if (later) .45 else .0
            val t = (-1.76 - o[2]) / d[2]
            val u = o[0] + t * d[0] - shift
            if (abs(u) < .69 && o[1] + t * d[1] in .45..2.12) {
                val plane = if (u < -.12) 1 else if (u < .21) 2 else 3
                val z = (-1.76 + (plane - 1) * .31 - o[2]) / d[2]
                return shade(o[0] + z * d[0] - shift, o[1] + z * d[1], 50 + plane)
            }
        }
        if (wall == Wall.WHITE_BOOKCASE) return .5
        if (wall == Wall.MIRROR && later) return shade(-x, y, face)
        val moved = later && wall == Wall.MOVED
        var value = shade(x, y, face)
        val back = both && d[2] > 0
        if (reflected || (back || d[2] < 0) && wall in FURNISHED) {
            // Cabinet, door, screen and chair. The cabinet stays, the other three can change.
            fun panel(z: Double, centre: Double, half: Double, low: Double, high: Double, id: Int) {
                val t = ((if (reflected || back) -z else z) * large - o[2]) / d[2]
                if (t !in .0..near) return
                val u = o[0] + t * d[0] - centre
                val v = o[1] + t * d[1]
                if (abs(u) > half || v !in low..high) return
                near = t
                value = shade(u, v, if (back) id + 100 else id)
            }
            panel(-1.46, -.89, .50, .0, 2.35, 7)
            if (!moved) panel(-2.08, 1.12, .40, .0, 2.1, 8)
            panel(-1.97, .14, .49, 1.19, 1.86, if (moved) 11 else 9)
            panel(-1.04, if (moved) -.34 else .36, .23, .0, 1.26, 10)
        }
        if (wall == Wall.LIGHT) {
            val side = ((o[0] + near * d[0]) / 2.5).coerceIn(-1.0, 1.0)
            value = (.74 + (if (later) -.25 else .25) * side) * (if (later) sqrt(value) else value)
        }
        return value
    }

    /** world: from this room to the world of the headset. pose: the head in that world. */
    fun cutter(world: Move, pose: Pose): Cutter {
        val back = world.back()
        return Cutter { eye, x, y, w, h ->
            val rgb = ByteArray(3 * w * h)
            val cam = rig.camera(pose, eye, null, 0)
            val o = back.at(cam.o)
            val rays = mm(back.r, cam.r)
            // One sample for each square of 2 x 2 pixels, as small as the reader looks.
            for (r in 0 until h step 2) for (c in 0 until w step 2) {
                val u = x + c + .5
                val v = (y + r + .5) * STRETCH
                val value = seen(o, mv(rays, rig.ray(u, v, eye)))
                val b = (255 * value).toInt().toByte()
                for (dy in 0..1) for (dx in 0..1) for (k in 0..2) rgb[
                    3 * ((r + dy) * w + c + dx) + k] = b
            }
            Patch(x, y, w, h, rgb)
        }
    }

    private companion object {
        val FURNISHED =
            setOf(
                Wall.MIRROR_COVER,
                Wall.LEFT,
                Wall.RIGHT,
                Wall.WIDE,
                Wall.SHELVES,
                Wall.MOVED,
                Wall.LIGHT,
                Wall.DISTANT,
                Wall.TWINS,
            )
        val LOW = doubleArrayOf(-2.5, .0, -2.2)
        val TOP = doubleArrayOf(2.5, 2.6, 2.2)
    }
}

internal fun surroundings() {
    lightChecks()
    val lens = DoubleArray(33)
    for (i in listOf(0, 9)) {
        lens[i] = 1140.0
        lens[i + 1] = 1140.0
        lens[i + 2] = PW * .5
        lens[i + 3] = PH * STRETCH * .5
    }
    lens[27] = .064
    val rig = Rig(lens, 1.0, image = ImageSize.PICO)
    val finder = Backdrops(rig)
    val shape = Shape("2.box", doubleArrayOf(-.04, -.04, .0, .04, -.04, .0, .04, .04, .0, -.04, .04, .0))
    val middle = vec(.0, 1.5, .0)
    val stations = listOf(vec(-2.2, 2.1, -1.9), vec(2.2, 2.0, 1.9)).map { facing(it, middle) }
    val room = PaintedRoom(1, rig)
    val still = Move.NONE
    fun pose(at: DoubleArray, to: DoubleArray, t: Double) =
        Pose(t, facing(at, to).r, at, DoubleArray(3), DoubleArray(3))

    run {
        // Two directions from one head position supply two calibration scenes but one room view.
        val seen = Sightings(rig)
        val survey = LensSurvey(seen)
        val early = stations.first()
        val late = stations.last()
        for (i in 0..1) {
            val p = pose(middle, add(early.p, vec(.3 * i, .0, .0)), i.toDouble())
            survey.capture(early.p, p, room.cutter(still, p))
            survey.extraction().invoke()
        }
        val p = pose(middle, late.p, 3.0)
        val ray = sub(late.p, middle)
        val image = room.cutter(still, p)
        val rgb = List(2) { image.cut(it, 0, 0, PW, PH).rgb }
        fun spot(score: Double) =
            Spot(score, middle, unit(ray), norm(ray), Sight(1, p, emptyList(), score), emptyList())
        fun fill() = survey.fill(p, listOf(spot(.45)), rgb[0], rgb[1])
        check("a weak detection cannot label the background on its own", fill() == null)
        seen.places += Place(spot(.9)).apply { measured(Judge.Seen(.2, late, shape)) }
        seen.take(emptyList(), lens = false)
        val extra = checkNotNull(fill())
        check("a reference in flight cannot be claimed twice", fill() == null)
        extra()
        check(
            "the later outline gets a view without dropping a calibration scene",
            survey.count == 2 && survey.surroundings.around(stations).all { it.directCount == 1 },
        )
        val closed = survey.snapshot(whole = true)
        closed.read(false) { true }
        val final = Sightings(rig)
        closed.remember(final) { true }
        check(
            "only listed mounts supply direct evidence after the closing fit",
            final.backdrops.around(listOf(early)).single().size == 1 &&
                final.backdrops.around(stations).last().single().pose === p,
        )
    }

    val memory = BackdropMemory()
    for (s in stations) for (x in listOf(-.15, .15)) {
        val eye = vec(x, 1.55, .1)
        check("another place of the head is worth a view", memory.wants(s.p, eye))
        val p = pose(eye, s.p, .0)
        memory.add(s.p, checkNotNull(finder.remember(finder.read(p, room.cutter(still, p)))))
        check("the same place is not", !memory.wants(s.p, eye))
    }
    val known = Known(rig, shape, stations, DoubleArray(2), .0)
    // A false map can put the whole room well outside a narrow crop. The finder sees one body.
    val wrong = Move(rot(.0, .09, .0), vec(.38, .0, .0))
    val live = TrackedFit(Unit, known, .0, middle)
    check(live.resume(known, 30.7, middle))
    val one = wrong * stations.first()
    val eye = wrong.at(vec(.25, 1.4, -.1))
    val photo = pose(eye, one.p, 34.0)
    val checkRoom = Recall(known, backdrops = memory.around(stations))
    val confirm = RecallTrigger(listOf(.6, .5), live::shows)
    check(confirm.due(photo, false, checkRoom) { true })
    confirm.attempted(photo)
    check(confirm.tryStation(photo, checkRoom))
    val result =
        checkNotNull(
            checkRoom.recognize(
                Judge.Seen(.2, one, shape),
                finder.read(photo, room.cutter(wrong, photo)),
            )
        )
    val before = handErrorMM(Move.NONE, wrong, Move(photo.r, eye))
    val after = handErrorMM(result.best.by, wrong, Move(photo.r, eye))
    check(result.exact && result.best.stations == listOf(0))
    check(!live.preferMap(known, result, photo.t, eye))
    check(before > 300 && after < 15) { "hand: $before -> $after" }
    println("Single station after false map: $before -> $after mm at ${photo.t - 30} s")
    val jump = Move(rot(.0, 2.85, .0), vec(1.4, -.5, .9))

    fun look(search: Recall, k: Int, t: Double, r: PaintedRoom = room, pushed: Double = .0): Recall.Result? {
        val body = jump * stations[k]
        val p = pose(jump.at(vec(.25, 1.4, -.1)), body.p, t)
        // One look tells the turn of the body only roughly, and its place to two centimetres.
        val at = Move(mm(body.r, rot(.0, .12, .0)), add(body.p, vec(.015 + pushed, -.01, .01)))
        return search.recognize(Judge.Seen(.2, at, shape), finder.read(p, r.cutter(jump, p)))
    }
    // The memory goes through a file, as after a new start of the app.
    val whole = Shape(shape.name, DoubleArray(6000) { .001 * it })
    val bytes = Stored(Known(rig, whole, stations, DoubleArray(2), .0), 1.5, 1.6, memory.around(stations), "é {}").bytes()
    val back = checkNotNull(Stored.read(bytes, ImageSize.PICO))
    check("a stored room is the same one", back.answer == "é {}" && back.bytes().contentEquals(bytes))
    check("half a file is no room", Stored.read(bytes.copyOf(bytes.size / 2), ImageSize.PICO) == null)
    for (i in listOf(3, 40, bytes.size / 2, bytes.size - 1)) {
        val bad = bytes.copyOf().also { it[i] = (it[i] + 1).toByte() }
        check("a damaged file is no room", Stored.read(bad, ImageSize.PICO) == null)
    }
    check("an empty file is no room", Stored.read(ByteArray(0), ImageSize.PICO) == null)
    fun search() = Recall(back.known, back.floor, back.backdrops)
    run {
        // The sweep saw four mounts. The PC lists three, including a copy of the
        // missing station and its surroundings 2.5 metres away.
        val shift = Move(Move.NONE.r, vec(2.5, .0, .0))
        val copy = shift * stations[0]
        val third = facing(vec(2.2, 2.0, -1.9), middle)
        val listed = listOf(copy, stations[1], third)
        val partial = Known(rig, shape, listed, DoubleArray(3), .0)
        val sweep = BackdropMemory().apply {
            keep(memory)
            for (view in back.backdrops[0]) add(copy.p, view.moved(shift))
            val p = pose(middle, third.p, .0)
            add(third.p, checkNotNull(finder.remember(finder.read(p, room.cutter(still, p)))))
        }
        val views = sweep.around(listed)
        val missing = sweep.unlisted(listed)
        check(missing.size == 1 && sweep.unlisted(listed + stations[0]).isEmpty())
        val unchecked = Recall(partial, backdrops = views)
        val bad = checkNotNull(look(unchecked, 0, 1.0))
        check(norm(sub(bad.best.by.at(middle), jump.at(middle))) > 2.4)
        val extra = Spotted(stations[0].p, 8.0, .6, .0, stations[0], shape, full = true)
        val unlisted = sweep.unlisted(listed, listOf(extra), emptyList())
        check(unlisted.size == 1)
        check(sweep.unlisted(listed, listOf(extra), listOf(Leap.Jump(null, 1.0))).isEmpty())
        val stored = Stored(partial, .0, 1.5, views, "{}", unlisted).bytes()
        val read = checkNotNull(Stored.read(stored, ImageSize.PICO))
        check(read.bytes().contentEquals(stored) && read.rivals.size == 1 && back.rivals.isEmpty())
        for (rivals in listOf(missing, read.rivals)) {
            val checked = Recall(read.known, backdrops = read.backdrops, rivals = rivals).resume()
            check(look(checked, 0, 1.0) == null && !checked.conflict && checked.second >= WALL_POINTS)
            check(checked.result == null)
            check(look(checked, 1, 2.0)?.best?.stations == listOf(1))
        }
    }
    for (k in stations.indices) {
        val held = search()
        val r = checkNotNull(look(held, k, 1.0)) { "station $k was not recognized" }
        check(held.support >= WALL_POINTS && held.bodyDelta != null)
        held.nextLook()
        check(
            "a new look cannot report the previous votes",
            held.support == 0 && held.second == 0 && held.bodyDelta == null,
        )
        check(held.result === r)
        val hand = vec(.6, 1.1, .3)
        val off = norm(sub(r.best.by.at(hand), jump.at(hand)))
        check("one look settles the room", r.exact && r.paired && r.best.stations == listOf(k))
        check("the hand is in its place", off < .012, { "%.1f mm".format(off * 1000) })
        check("the error is honest", r.best.sd in .009.. .05)
    }
    // An old view or a new picture that comes twice is no new evidence. The matches then share the
    // new rays or the old points, and the told error must not get smaller.
    val seenFrom = pose(jump.at(vec(.25, 1.4, -.1)), jump.at(stations[0].p), 1.0)
    val current = listOf(finder.read(seenFrom, room.cutter(jump, seenFrom)))
    val solids = back.backdrops[0].map(finder::solid)
    fun fit(old: List<Solid>, now: List<Scene>) =
        checkNotNull(finder.find(old, now, stations[0].p, jump.at(stations[0].p)))
    val once = fit(solids, current)
    check(once.turnError >= once.turnSD && once.placeError >= once.placeSD)
    check("a second copy of the survey adds no corner", fit(solids + solids, current).support == once.support)
    run {
        // The independent-match error is small. The same corners occur in several views.
        val weak = Backing(once.yaw, once.place, 80, .002, .005, .020, .010)
        check("a weak turn cannot place the room", search().station(0, weak, 1.9) == null)
        check("the same turn can place a nearby hand", search().station(0, weak, .8)?.exact == true)
        // A wrong return puts a mount beside its actual position. The outline crops can disagree
        // on depth but still rule out the predicted centre. The finder can then start from scratch.
        val wrongWay = Move(jump.r, add(jump.p, vec(.16, .0, .0)))
        val wrongReturn = Recall.Result(listOf(Recall.Way(wrongWay, listOf(0), Recall.Spread(.005, .03), .0)), exact = true)
        val liveRoom = TrackedFit(Unit, search().placed(wrongReturn), 1.0, seenFrom.p, wrongReturn)
        val actual = jump * stations[0]
        fun crop(x: Double, blur: Double = .2) =
            Glimpse(0, seenFrom.p, .1, add(actual.p, vec(.0, x, .0)), actual.r, .0, blur)
        fun glance(t: Double, vararg crops: Glimpse) =
            liveRoom.glance(t, crops.toList(), seenFrom.p, survey = back.known)
        val hidden = crop(.0, Double.POSITIVE_INFINITY)
        check(glance(2.0, hidden, hidden, crop(.0)).word == DriftTracker.Word.NOTHING)
        check(!liveRoom.keep.needsRecall)
        val disputed = glance(3.0, crop(-.08), crop(.08))
        check(disputed.word == DriftTracker.Word.DOUBT && disputed.uncertain && liveRoom.keep.needsRecall)
        check(!disputed.renew && !liveRoom.keep.lost)
        val again = checkNotNull(look(search(), 0, 4.0))
        check(again.paired && norm(sub(again.best.by.at(middle), jump.at(middle))) < .012)
    }
    for (twice in listOf(fit(solids + solids, current), fit(solids, current + current))) {
        check("the comparison counts each match", twice.turnSD / once.turnSD in .6.. .8)
        check("the told turn counts each thing", twice.turnError / once.turnError in .95..1.05)
        check("the told place counts each thing", twice.placeError / once.placeError in .8..1.05)
        check("the answer stays", abs((once.yaw - twice.yaw).IEEErem(2 * PI)) < 1e-4)
    }
    // A station fix must be able to replace a room-only estimate, even for a small shift.
    val reported = search()
    val p = pose(jump.at(middle), jump.at(stations[0].p), 2.0)
    val prior = Move(jump.r, add(jump.p, vec(.03, .0, .0)))
    val hint = Places.Look(p, prior, .002, .01, middle).apply { independent = true }
    val initial = checkNotNull(reported.confirm(listOf(hint), Places.Probe()))
    for (sd in listOf(.045, .0495, .055, .062)) {
        val survey = Known(rig, shape, stations, DoubleArray(2), .0, handSpread = sd)
        fun recall() = Recall(survey, back.floor, back.backdrops)
        fun wall(shift: Double) = Places.Look(p, jump, .0, shift, middle).apply { independent = true }
        val probe = Places.Probe()
        val placed = checkNotNull(recall().confirm(listOf(wall(.023)), probe))
        check(probe.reason == "placed" && probe.sd == placed.sd)
        check(abs(placed.spread.placement - hypot(.023, .010)) < 1e-9)
        check(abs(placed.sd - hypot(sd, placed.spread.placement)) < 1e-9)
        check(recall().confirm(listOf(wall(.050)), probe) == null && probe.reason == "uncertain")
        val mount = checkNotNull(look(recall(), 0, 1.0))
        check(mount.spread.placement < LOST_SD && mount.sd > sd)
        check(look(recall(), 0, 1.0, PaintedRoom(2, rig)) == null)
    }
    val hand = vec(.6, 1.1, .3)
    fun error(r: Recall.Result) = norm(sub(r.best.by.at(hand), jump.at(hand)))
    check(
        "room-only alignment is available before a station",
        initial.byRoom && abs(error(initial) - .03) < 1e-6,
    )
    val pending = TrackedFit(initial, reported.placed(initial), 2.0, p.p, initial)
    check("the room cannot teach itself", pending.keep.canLearn(2.0).isEmpty())
    val proofGate = RecallTrigger(listOf(.5))
    val away = pose(p.p, jump.at(vec(.0, 1.5, -1.0)), 2.0)
    check("a wall never starts the station check", !proofGate.due(away, false, reported) { true })
    check("a station in view can check the estimate", proofGate.due(p, false, reported) { true })
    fun side(t: Double, yaw: Double) = Pose(t, mm(p.r, rot(.0, yaw * PI / 180, .0)), p.p, p.w, p.v)
    val outside = side(2.1, 31.0)
    proofGate.attempted(outside)
    check(
        "the same gaze cannot start the finder",
        !proofGate.due(outside, false, reported) { true },
    )
    check(
        "a small turn can bring a station into view",
        proofGate.due(side(2.4, 25.0), false, reported) { true },
    )
    val verify = reported.resume()
    check("the check needs new station evidence", verify.result == null && !verify.canPlace)
    val corrected = checkNotNull(look(verify, 0, 2.0))
    check(
        "one station removes a thirty millimetre placement error",
        corrected.exact && !corrected.byRoom && error(corrected) < .012,
    )
    check("a cancelled station check leaves the room answer alone", reported.result === initial)

    // New directions during play need a station fix in the very same tracking frame.
    val cabinet = PaintedRoom(11, rig, wall = Wall.SHELVES)
    fun across(x: Double, t: Double, yaw: Double = -.16): Scene {
        val p =
            Pose(
                t,
                mm(jump.r, rot(-.07, yaw, .0)),
                jump.at(vec(x, 1.55, .0)),
                DoubleArray(3),
                DoubleArray(3),
            )
        return finder.read(p, cabinet.cutter(jump, p))
    }
    val future = across(.0, 30.0)
    check("this wall was not surveyed", search().room(future, Double.NaN) == null)
    // Eight misses in 10.5 s, then the first station at 24.2 s. The wall worker hands
    // the station worker a snapshot of the same uninterrupted pose stream.
    val walls = search()
    fun bearing(i: Int, t: Double, dx: Double = .0) =
        across(.35 * (i % 4) + dx, t, if (i < 4) -.14 else -.49)
    val times = List(8) { 1.0 + 1.5 * it }
    for ((i, t) in times.withIndex()) check(walls.room(bearing(i, t), .0) == null)
    val held = search().apply { beside(walls.resume()) }
    checkNotNull(look(held, 0, 24.2))
    fun added(s: Recall, since: Double) =
        s.extended(since)?.flatten().orEmpty().filter { it !in back.backdrops.flatten() }
            .map { it.pose.t }.sorted()
    check("all useful views survive a long search", added(held, .0) == times)
    check("only views after the break count", added(held, 9.0) == times.takeLast(2))
    val reports = mutableListOf<String>()
    held.extended(9.0) { reports += it }
    check(reports.single().contains("offered=8 kept=2") && "moved=6" in reports.single())
    check(held.extended(25.0) == null)
    val learned = Stored(back.known, .0, 1.5, checkNotNull(held.extended(.0)), "{}")
    val saved = checkNotNull(Stored.read(learned.bytes(), ImageSize.PICO))
    for (i in times.indices) {
        val restart = Recall(saved.known, backdrops = saved.backdrops)
        val scene = bearing(i, 40.0, .02)
        val probe = Places.Probe()
        val found = restart.room(scene, .0, probe)
            ?: restart.confirmMap(jump, MapFrame(.0, Move.NONE), 40.2, probe)
        check("the same direction now answers in one look", found?.byRoom == true) {
            "view $i: ${probe.line(.0)}"
        }
        check(error(checkNotNull(found)) < .05)
        val checked = restart.resume()
        checkNotNull(look(checked, 0, 43.0))
        check("a familiar direction adds no duplicate", checked.extended(.0) == null)
    }

    // A wall answer ends the search, but a station can still confirm its frame later.
    val early = walls.resume()
    val hintAt = Places.Look(future.pose, jump, .001, .003, middle)
    check(early.confirm(listOf(hintAt), Places.Probe()) == null)
    checkNotNull(early.confirmMap(jump, MapFrame(.0, Move.NONE), 30.1))
    check(early.extended(.0) == null)
    val follow = early.resume()
    check(!follow.canPlace && !follow.waiting && follow.result == null)
    checkNotNull(look(follow, 0, 32.0))
    check("station verification keeps the missed directions", added(follow, .0) == added(held, .0))
    check("the original room answer still cannot teach", early.extended(.0) == null)
    run {
        val trial = search()
        val first = bearing(0, 2.0)
        trial.room(first, .0)
        trial.room(first, .0)
        val blank = Scene.Points(emptyArray(), emptyArray(), emptyList(), ByteArray(0))
        trial.room(Scene(first.pose, listOf(blank, blank)), .0)
        val accept = trial.resume()
        checkNotNull(look(accept, 0, 2.1))
        accept.extended(.0) { reports += it }
        val line = reports.last()
        check("offered=3 kept=0" in line && "near=1" in line && "late=1" in line && "few=1" in line)
    }
    // The map placed this small detail. Do not promote it when a later station confirms
    // the earlier missed view on a different wall.
    val limited = search()
    limited.room(across(-.4, 1.0), .0)
    limited.room(future, .0)
    val detail = Places.Look(future.pose, jump, .001, .003, middle).apply { needsMap = true }
    limited.confirm(listOf(detail), Places.Probe())
    val bias = Move(jump.r, add(jump.p, vec(.027, .0, .0)))
    val placedByMap =
        checkNotNull(
            limited.confirmMap(bias, MapFrame(.0, Move.NONE, MapError(.0281, .013)), 30.1)
        )
    check(placedByMap.mapPlacement && error(placedByMap) > .026)
    val spent = RecallTrigger(emptyList())
    val sight = side(32.0, .0)
    repeat(RecallTrigger.PER_MINUTE) { spent.attempted(away) }
    check(!spent.due(away, false, limited) { true })
    check("a station can still correct the map", spent.due(sight, false, limited) { true })
    check(!spent.attempted(sight))
    check(!spent.due(sight, false, limited) { true })
    val recheck = limited.resume()
    val precise = checkNotNull(look(recheck, 0, 32.0))
    check(limited.correction(recheck, null) === recheck)
    check(error(precise) < .012 && precise.sd < placedByMap.sd)
    check(added(recheck, .0) == listOf(1.0))
    // The direct views from across the room put the cabinet on the camera side.
    for (x in listOf(-.15, .85)) {
        val q = pose(vec(x, 1.55, -1.82), stations[1].p, -1.0)
        memory.add(
            stations[1].p,
            checkNotNull(finder.remember(finder.read(q, room.cutter(still, q)))),
        )
    }
    var extended = memory.around(stations)
    for (x in listOf(-.2, .2)) {
        val free = Recall(back.known, back.floor, extended)
        check(free.room(across(x, .2), Double.NaN) == null)
        check("an unverified view cannot teach the room", free.extended(.0) == null)
        val stale = free.resume()
        checkNotNull(look(stale, 0, 9.0))
        check("a break in tracking invalidates the direction", stale.extended(.3) == null)
        check("a slow search can keep an uninterrupted view", stale.extended(.0) != null)
        val confirmed = free.resume()
        checkNotNull(look(confirmed, 0, 1.0))
        val more = checkNotNull(confirmed.extended(.0))
        val extra = more.flatten().single { it !in extended.flatten() }
        check(
            "new observations use survey coordinates",
            norm(sub(extra.pose.p, vec(x, 1.55, .0))) < .02,
        )
        check("a cancelled session has no effect", free.extended(.0) == null)
        extended = more
    }
    val encoded = Stored(back.known, back.floor, 1.5, extended, "{}").bytes()
    val restored = checkNotNull(Stored.read(encoded, ImageSize.PICO))
    check(
        "saved walls remain separate from station evidence",
        restored.backdrops.sumOf { it.size - it.directCount } == 2,
    )
    val again = Recall(back.known, back.floor, restored.backdrops)
    val evidence = Places.Probe()
    val answer = checkNotNull(again.room(future, Double.NaN, evidence))
    val reset = Recall(back.known, back.floor, restored.backdrops)
    val same = checkNotNull(reset.room(future, back.floor + jump.p[1] + .4))
    check(same.byRoom && norm(sub(same.best.by.at(middle), answer.best.by.at(middle))) < 1e-9)
    val weak = Known(rig, shape, stations, DoubleArray(2), .0, handSpread = .0495)
    val weakRoom = Recall(weak, back.floor, restored.backdrops)
    val fromWall = checkNotNull(weakRoom.room(future, Double.NaN))
    check(fromWall.sd > LOST_SD && fromWall.spread.placement == answer.sd)
    check(norm(sub(fromWall.best.by.at(middle), answer.best.by.at(middle))) < 1e-9)
    check(
        "the probe counts only the support for this look",
        evidence.reason == "placed" &&
            evidence.support in 1..evidence.points &&
            evidence.rival == 0 &&
            evidence.sd == answer.sd,
    )
    val empty = Places.Probe()
    val blank =
        Scene(
            future.pose,
            List(2) { Scene.Points(emptyArray(), emptyArray(), emptyList(), ByteArray(0)) },
        )
    check(
        "no stereo points is different from a rival",
        search().room(blank, Double.NaN, empty) == null &&
            empty.reason == "stereo" &&
            empty.points == 0 &&
            empty.support == 0 &&
            empty.rival == 0,
    )
    check("recognition does not teach itself", answer.byRoom && again.extended(.0) == null)
    val trigger = RecallTrigger(listOf(.5))
    trigger.attempted(future.pose)
    check("a room answer never loads the finder", !trigger.tryStation(future.pose, again))
    check(
        "later looks can bring the devices back",
        norm(sub(answer.best.by.at(middle), jump.at(middle))) < .02,
    )

    val other = search()
    val strange = PaintedRoom(2, rig)
    repeat(3) { check("another room", look(other, 0, it * .3, strange) == null) }
    check("another room is no moved station", !other.conflict)
    val moved = search()
    repeat(2) { check(look(moved, 1, it * .3, pushed = .25) == null && !moved.conflict) }
    check("a station beside its old place", look(moved, 1, .6, pushed = .25) == null && moved.conflict)
    check(moved.pushedStation == 1)
    check("no memory, no answer", look(Recall(known), 0, 1.0) == null)

    // Stations on equal stands in the middle of a hall. The nearest wall is 10 m away.
    val hall = PaintedRoom(3, rig, 5.0)
    val far = BackdropMemory()
    for (s in stations) for (x in listOf(-.15, .15)) {
        val p = pose(vec(x, 1.55, .1), s.p, .0)
        far.add(s.p, checkNotNull(finder.remember(finder.read(p, hall.cutter(still, p)))))
    }
    for (k in stations.indices) {
        val r =
            checkNotNull(look(Recall(known, backdrops = far.around(stations)), k, 1.0, hall)) {
                "station $k in a hall"
            }
        val hand = vec(.6, 1.1, .3)
        val off = norm(sub(r.best.by.at(hand), jump.at(hand)))
        check("a far wall tells the turn", off < .02, { "%.1f mm".format(off * 1000) })
    }
    PlaceChecks.checks()
}

internal fun askedLook() {
    val a = AskedLook()
    check("nobody has asked", !a.on && !a.due(5.0) && !a.expired(500.0))
    a.begin(10.0)
    check(a.on && a.due(10.0) && a.end == AskedLook.End.NOT_YET)
    a.tried(12.0)
    check("a pause between two tries", !a.due(12.5) && a.due(13.0))
    a.saw(1)
    a.saw(0)
    check("a station stays counted", a.seen == 1 && a.on)
    check("one station in the time is a result", a.expired(41.0) && a.end == AskedLook.End.DONE)
    a.begin(50.0)
    check("a new search counts anew", a.seen == 0 && a.end == AskedLook.End.NOT_YET)
    check(!a.expired(79.0) && a.expired(80.0) && a.end == AskedLook.End.NONE)
    a.begin(90.0)
    a.ends(AskedLook.End.OFF)
    a.ends(AskedLook.End.DONE)
    a.saw(2)
    check("the first end counts", !a.on && a.end == AskedLook.End.OFF && a.seen == 0)
}

/** No station detections at query time. */
internal object PlaceChecks {
    private val rig =
        Rig(
            DoubleArray(33).apply {
                for (i in listOf(0, 9)) {
                    this[i] = 1140.0
                    this[i + 1] = 1140.0
                    this[i + 2] = PW * .5
                    this[i + 3] = PH * STRETCH * .5
                }
                this[27] = .064
            },
            1.0,
            image = ImageSize.PICO,
        )
    private val stations =
        listOf(vec(-2.1, 2.2, 1.9), vec(2.1, 2.1, 1.8)).map { facing(it, vec(.0, 1.5, .0)) }
    private val known =
        Known(rig, Shape("2.box", DoubleArray(24)), stations, DoubleArray(2), .0, handSpread = .006)

    private class Score(
        val seconds: Double,
        val pictures: Int,
        val error: Double,
        val sd: Double,
        val ms: Double,
        val worst: Double,
    )

    private fun run(
        seed: Int,
        wall: Wall,
        walk: Boolean = false,
        turn: Boolean = false,
        spike: Boolean = false,
        slow: Boolean = false,
        probe: ((Pose, String) -> Unit)? = null,
    ): Score? {
        val random = Random(seed)
        val pale = wall.pale
        val large = if (wall == Wall.DISTANT) 1.85 else 1.0
        val room = PaintedRoom(seed, rig, large, wall, both = turn)
        val now = PaintedRoom(seed, rig, large, wall, true, both = turn)
        val jump = Move(rot(.0, random.nextDouble(-PI, PI), .0), vec(1.4, -.5, .9))
        fun pose(by: Move, t: Double, x: Double, yaw: Double, z: Double): Pose {
            val at =
                vec(
                    x,
                    (if (wall == Wall.PALE_TALL) 1.87 else 1.54) + random.nextDouble(-.06, .06),
                    z,
                )
            val r =
                mm(
                    rot(.0, yaw, .0),
                    rot(
                        if (pale && wall != Wall.PALE_TALL) .085 else -.07,
                        .0,
                        random.nextDouble(-.06, .06),
                    ),
                )
            return Pose(t, mm(by.r, r), by.at(at), DoubleArray(3), DoubleArray(3))
        }
        val survey =
            if (pale)
                listOf(pose(Move.NONE, .0, -.04, .05, .04), pose(Move.NONE, 1.0, .04, PI, .04))
            else
                listOf(-.28, .03, .36).mapIndexed { i, x ->
                    pose(Move.NONE, i.toDouble(), x, .32 - i * .32, .12)
                }
        val shift =
            random.nextDouble(-.12, .12) +
                when (wall) {
                    Wall.BOOKCASE,
                    Wall.WHITE_BOOKCASE -> .45
                    Wall.PALE_TALL,
                    Wall.PALE_LEFT -> -.50
                    Wall.PALE_RIGHT -> .50
                    Wall.LEFT -> -.8
                    Wall.RIGHT -> .8
                    Wall.WIDE -> if (seed % 2 == 0) 1.5 else -1.5
                    else -> .0
                }
        val other =
            if (wall == Wall.UNEQUAL) Move(rot(.0, PI, .0), DoubleArray(3))
            else Move(Move.NONE.r, vec(2.0, .0, .0))
        val side = if (wall == Wall.UNEQUAL) jump * other else jump
        val visit =
            listOf(-.12, .03, .2, .36).mapIndexed { i, x ->
                val pan =
                    if (pale) atan2(shift - .20, 2.2)
                    else if (wall in listOf(Wall.LEFT, Wall.RIGHT, Wall.WIDE)) atan2(shift, 2.2)
                    else .0
                pose(
                    side,
                    4.0 + i * .85,
                    x + shift,
                    pan + .21 - .19 * i,
                    random.nextDouble(-.22, .08),
                )
            }
        val frames =
            survey
                .mapIndexed { k, p ->
                    Places.Frame(p, .0, if (pale) k else null) { room.cutter(Move.NONE, p) }
                }
                .toMutableList()
        fun around(p: Pose, delay: Double, by: Double = PI) =
            Pose(p.t + delay, mm(rot(.0, by, .0), p.r), p.p, p.w, p.v)
        if (turn) {
            for (view in survey) {
                val p = around(view, 3.0)
                frames += Places.Frame(p, .0) { room.cutter(Move.NONE, p) }
            }
        }
        if (walk) {
            for ((k, x) in listOf(-.15, .85).withIndex()) {
                val p = pose(Move.NONE, 3.0 + k, x, PI, -1.82)
                frames += Places.Frame(p, .0, k) { room.cutter(Move.NONE, p) }
            }
        }
        if (wall == Wall.TWINS || wall == Wall.UNEQUAL) {
            // Equal furniture at both ends of the room. Either place can explain the view.
            val copies = if (wall == Wall.UNEQUAL) survey.takeLast(1) else survey
            for (p in copies) {
                val q = Pose(p.t + 3, mm(other.r, p.r), other.at(p.p), p.w, p.v)
                frames += Places.Frame(q, .0) { room.cutter(other, q) }
            }
        }
        var began = 0L
        var drawing = 0L
        // Turn at the same head position. The user need not walk.
        val path =
            if (slow)
                listOf(visit[0], around(visit[0], 5.0, -.42), around(visit[0], 13.0))
            else if (turn) listOf(visit[0], around(visit[0], 1.7))
            else visit
        val fresh =
            path.map { p ->
                Places.Frame(p, jump.p[1]) {
                    val source = now.cutter(side, p)
                    began = System.nanoTime()
                    drawing = 0
                    Cutter { eye, x, y, w, h ->
                        val start = System.nanoTime()
                        source.cut(eye, x, y, w, h).also { drawing += System.nanoTime() - start }
                    }
                }
            }
        val variant =
            if (pale)
                Known(
                    rig,
                    known.shape,
                    listOf(
                            when (wall) {
                                Wall.PALE_GLASS -> vec(.22, 1.84, -.70)
                                Wall.PALE_FURNITURE -> vec(.89, 2.25, -2.10)
                                else -> vec(.0, 2.35, -2.12)
                            },
                            vec(.0, 2.35, 2.12),
                        )
                        .map { facing(it, vec(.0, 1.5, .0)) },
                    DoubleArray(2),
                    .0,
                    handSpread = .006,
                )
            else known
        // Four inconclusive looks precede one misplaced camera sample.
        val input =
            if (spike) {
                val unknown = PaintedRoom(seed + 1234, rig, large, Wall.SHELVES)
                val empty =
                    visit.map { p -> Places.Frame(p, jump.p[1]) { unknown.cutter(side, p) } }
                val sequence =
                    listOf(visit[0], visit[1], visit[0], visit[1]).mapIndexed { i, p ->
                        val position = if (i == 0) add(p.p, vec(.09, .0, .0)) else p.p
                        val at = Pose(7.4 + i * .85, p.r, position, p.w, p.v)
                        Places.Frame(at, jump.p[1]) { fresh[i % 2].cutter() }
                    }
                empty + sequence
            } else fresh
        val answer = Places.replay(variant, frames, listOf(input), probe).single() ?: return null
        val ms = (System.nanoTime() - began - drawing) / 1e6
        val result = answer.result
        check(result.byRoom && result.best.stations.isEmpty())
        val hand = jump.back().at(answer.pose.p)
        val errors =
            listOf(vec(-.5, -.4, .0), vec(.5, -.4, .0), vec(.0, -.4, -.5), vec(.0, -1.5, .0)).map {
                val at = add(hand, it)
                1000 * norm(sub(result.best.by.at(at), jump.at(at)))
            }
        val mm = sqrt(errors.map { it * it }.average())
        return Score(answer.seconds, answer.pictures, mm, 1000 * result.sd, ms, errors.max())
    }

    /** Several noisy stereo depths can agree on a precise point in the survey. */
    private fun acrossViews() {
        val station = vec(.0, 2.35, -2.0)
        val head = vec(.0, 1.55, .3)
        val pose = Pose(1.0, Move.NONE.r, head, DoubleArray(3), DoubleArray(3))
        val points =
            List(36) { i ->
                val x = i % 6 - 2.5
                val y = i / 6 % 3 - 1
                val at =
                    if (i < 18) vec(x * .055, 2.35 + .045 * y, -2.0 + .025 * (i % 3))
                    else vec(.24 * x, .78 + .08 * y, -1.7 + .22 * ((i * 3 + i / 6) % 5 - 2))
                Places.Point(at, sub(at, head), .003)
            }
        val eyes = List(6) { vec(.18 * (it - 2.5), 1.55, .0) }
        val views =
            eyes.asSequence().mapIndexed { i, eye ->
                val pairs =
                    points.mapIndexed { j, b ->
                        val ray = mul(sub(b.at, eye), if (i % 2 == 0) 1.06 else .94)
                        Places.Pairing(Places.Point(add(eye, ray), ray, .003), b, .2 + j * .01)
                    }
                Places.Reference(pairs, station)
            }
        val probe = Places.Probe()
        val looks = Places(rig).locate(pose, views, probe, eyes)
        val by = checkNotNull(Recall(known).confirm(looks, probe)).best.by
        val miss = norm(sub(by.at(head), head)) + ARM * abs(turnAbout(Move.NONE.r, by.r))
        check("old sight lines correct the individual stereo ranges", miss < .001)

        // The housing stays put while two sets of matches imply different turns around it.
        fun single(turn: Double): Recall.Result? {
            val pairs =
                points.mapIndexed { i, point ->
                    val r = rot(.0, if (i % 2 == 0) turn else -turn, .0)
                    val at = add(station, mv(r, sub(point.at, station)))
                    val old = Places.Point(point.at, sub(point.at, eyes.first()), point.noise)
                    val seen = Places.Point(at, sub(at, head), point.noise)
                    Places.Pairing(old, seen, .2 + i * .01)
                }
            val probe = Places.Probe()
            val view = Places.Reference(pairs, station)
            val looks = Places(rig).locate(pose, sequenceOf(view), probe, eyes)
            check(looks.isNotEmpty()) { probe.line(.0) }
            return Recall(known).confirm(looks, probe)
        }
        check("a consistent mount can answer immediately", single(.0)?.byRoom == true)
        check("a split turn needs another look", single(.012) == null)

        // A small cluster can disagree about the turn while leaving the mount in place.
        val detail =
            listOf(
                vec(-.12, 2.28, -2.0),
                vec(.0, 2.4, -2.0),
                vec(.12, 2.3, -2.0),
                vec(-.48, 1.3, -1.3),
                vec(-.26, 1.1, -2.3),
                vec(.0, 1.3, -1.4),
                vec(.28, 1.2, -1.9),
                vec(.55, 1.28, -1.3),
            )
        fun competing(count: Int): Places.Probe {
            val r = rot(.0, .035, .0)
            val turn = Move(r, sub(station, mv(r, station)))
            val pairs =
                detail.flatMap { at ->
                    List(count) { j ->
                        val b = add(at, vec(.004 * j, .0, .0))
                        val a = turn.back().at(b)
                        Places.Pairing(
                            Places.Point(a, sub(a, eyes.last()), .003),
                            Places.Point(b, sub(b, head), .003),
                            .2,
                        )
                    }
                }
            val check = Places.Probe()
            val candidate = Places.Reference(pairs, station)
            val fits = Places(rig).locate(pose, views + candidate, check, eyes)
            Recall(known).confirm(fits, check)
            return check
        }
        val weak = competing(1)
        check(
            "eight chance matches are not another room",
            weak.rival == 8 && weak.reason == "placed",
        )
        val repeated = competing(3)
        check(
            "a measured mount can contradict even a tightly clustered fit",
            repeated.rival == 24 && repeated.reason == "rival",
        )
    }

    /** A small cluster or a single plane can corroborate a map only. */
    private fun limitedViews() {
        val head = vec(.0, 1.5, .0)
        val pose = Pose(1.0, Move.NONE.r, head, DoubleArray(3), DoubleArray(3))
        val views = stations.map { listOf(Backdrop(pose, emptyList(), ByteArray(0), ImageSize.PICO)) }
        val survey =
            Known(
                rig,
                known.shape,
                stations,
                known.fat,
                .0,
                handSpread = .012,
                accuracy = Accuracy(.014, .017),
            )
        fun search() = Recall(survey, backdrops = views)
        val error = MapError(.0281, Math.toRadians(.74))
        val frame = MapFrame(.0, Move.NONE, error)
        fun panel(
            search: Recall,
            width: Double = .9,
            count: Int = 100,
            height: Double = .0,
            copy: Boolean = false,
            unlisted: Boolean = false,
            inliers: Int = count,
            moved: Move = Move.NONE,
        ): Places.Probe {
            val old = add(head, vec(-.1, height, .0))
            fun reference(x: Double) =
                Places.Reference(
                    List(count) { i ->
                        val mark = vec((i % 10 - 4.5) * width / 9, 1.2 + (i / 10) * .07, -1.5)
                        val a = add(mark, vec(x, .0, .0))
                        val b = if (i < inliers) moved.at(mark) else add(mark, vec(.0, 1.0, .0))
                        Places.Pairing(
                            Places.Point(a, sub(a, old), .002),
                            Places.Point(b, sub(b, head), .002),
                            .2,
                        )
                    },
                    null,
                )
            val refs =
                if (copy) sequenceOf(reference(.0), reference(2.5)) else sequenceOf(reference(.0))
            val probe = Places.Probe()
            val extra = if (unlisted) sequenceOf(reference(2.5)) else emptySequence()
            val looks = Places(rig).locate(pose, refs, probe, listOf(old), extra)
            check(search.confirm(looks, probe) == null)
            return probe
        }
        // Four first looks after restarts. Use the logged hand distances as
        // simulated head shifts. The headset did not record these transforms.
        val counts = listOf(99 to 87, 112 to 94, 72 to 60, 49 to 44)
        val maps = listOf(3.5 to .05, 7.9 to .41, 26.9 to .74, 3.5 to .02)
        for ((i, sample) in counts.withIndex()) {
            val (mm, yaw) = maps[i]
            val by = Move(rot(.0, Math.toRadians(yaw), .0), vec(mm / 1000, .0, .0))
            val current = search()
            val p = panel(current, count = sample.first, inliers = sample.second)
            check(p.reason == "coverage" && p.support == sample.second && p.rival == 0)
            check(!current.waiting && current.waitingForMap)
            val candidate = checkNotNull(current.takeDetail())
            check(!current.waitingForMap)
            val accepted = checkNotNull(candidate.confirmMap(by, frame, 1.1))
            check(accepted.mapPlacement && accepted.best.by.p.contentEquals(by.p))
            check(abs(accepted.spread.placement - error.at(ARM)) < 1e-9)
            check(!candidate.resume().canPlace)
            // A wall exposure already being compared beside the finder can still win.
            val next = Pose(1.24, pose.r, pose.p, pose.w, pose.v)
            val stronger =
                Places.Look(next, Move.NONE, .001, .003, head).apply { independent = true }
            val corrected = checkNotNull(current.confirm(listOf(stronger), Places.Probe()))
            check(candidate.correction(search(), current) === current)
            check(candidate.correction(search(), candidate) == null)
            check(current.correction(search(), candidate) == null)
            check(!corrected.mapPlacement && corrected.sd < accepted.sd)
        }
        for (distance in listOf(1.0, 2.0, 3.0)) {
            val bad = Move(rot(.0, Math.toRadians(175.0), .0), vec(distance, .0, .0))
            val blocked = search()
            panel(blocked)
            check(blocked.confirmMap(bad, frame, 1.2) == null && !blocked.waiting)
        }
        // A shifted object or virtual image in a moving mirror cannot move the room.
        for (distance in listOf(.02, .05, .10, .30)) {
            val objectMove = Move(Move.NONE.r, vec(distance, .0, .0))
            val moved = search()
            panel(moved, moved = objectMove)
            val answer = moved.confirmMap(Move.NONE, frame, 1.2)
            if (distance == .02) check(checkNotNull(answer).best.by.p.contentEquals(Move.NONE.p))
            else check(answer == null)
        }
        val mirror = search()
        panel(mirror, moved = Move(rot(.0, Math.toRadians(8.0), .0), DoubleArray(3)))
        check(mirror.confirmMap(Move.NONE, frame, 1.2) == null)
        val missing = search()
        check(panel(missing, unlisted = true).reason == "rival")
        check(missing.confirmMap(Move.NONE, frame, 1.2) == null)
        val narrow = search()
        val probe = panel(narrow)
        check(probe.reason == "coverage" && probe.support == 100 && !narrow.waiting)
        check(narrow.confirmMap(null, frame, 1.1) == null)
        check(narrow.confirmMap(Move.NONE, null, 1.1) == null)
        check(narrow.confirmMap(Move.NONE, MapFrame(.0, Move.NONE), 1.1) == null)
        check(narrow.confirmMap(Move.NONE, MapFrame(1.1, Move.NONE, error), 1.2) == null)
        check(narrow.confirmMap(Move.NONE, frame, 14.0) == null)
        val wrong = MapFrame(.0, Move(rot(.0, Math.toRadians(175.0), .0), vec(1.4, .0, .0)), error)
        check(narrow.confirmMap(Move.NONE, wrong, 1.2, probe) == null)
        check(!narrow.waiting && probe.reason == "coverage" && narrow.result == null)
        val late = search().apply { beside(narrow.resume()) }
        val answer = checkNotNull(late.confirmMap(Move.NONE, frame, 1.5))
        check(answer.byRoom && answer.mapPlacement && answer.confirmedBy === frame)
        check(answer.spread.placement >= .028 && checkNotNull(answer.accuracy).handError > .028)
        check(late.extended(.0) == null && !late.resume().canPlace)
        val log = ReturnLog("start", .0, .0)
        log.back(1.5, answer)
        check("back=map+detail" in log.line(2.0, null))
        val flat = search()
        check(panel(flat, width = 2.4).reason == "plane")
        check(flat.confirmMap(Move.NONE, frame, 1.2)?.mapPlacement == true)
        val prior = search()
        val wall = Places.Look(pose, Move.NONE, .001, .003, head)
        // Both routes carry an unseen mount at its old position. A conflicting
        // centre raises doubt. A second mount and two looks can identify a push.
        val ordinary = search()
        check(ordinary.confirm(listOf(wall), Places.Probe()) == null)
        val full = checkNotNull(ordinary.confirmMap(Move.NONE, frame, 1.2))
        check(!full.mapPlacement && full.byRoom)
        for (found in listOf(full, answer)) {
            val live = TrackedFit(Unit, search().placed(found), 1.2, head, found)
            val mount = stations.first()
            check(norm(sub(live.keep.body(0).p, mount.p)) < 1e-6)
            val offset = unit(cross(sub(mount.p, head), vec(.0, 1.0, .0)))
            val shifted = add(mount.p, offset, .15)
            val seen = List(3) { Glimpse(0, head, .1, shifted, mount.r, .0, .2) }
            val fixed = 0 to Backing(.0, mount.p, 90, .002, .006)
            check(live.glance(2.0, seen, head, fixed, survey).word == DriftTracker.Word.DOUBT)
            val other = stations[1]
            val still = List(3) { Glimpse(1, head, .1, other.p, other.r, .0, .2) }
            val background = 1 to Backing(.0, other.p, 90, .002, .006)
            live.glance(5.0, still, head, background, survey)
            check(live.glance(8.0, seen, head, fixed, survey).word == DriftTracker.Word.DOUBT)
            check(live.glance(11.0, seen, head, fixed, survey).rollback)
        }
        check(prior.confirm(listOf(wall), Places.Probe()) == null && prior.waiting)
        panel(prior, copy = true)
        check("a rejected detail cannot erase a wall", prior.waiting && !prior.waitingForMap)
        val next = Pose(2.0, pose.r, add(head, vec(.2, .0, .0)), pose.w, pose.v)
        val later = Places.Look(next, Move.NONE, .001, .003, next.p)
        checkNotNull(prior.confirm(listOf(later), Places.Probe()))
        for (why in listOf("rival", "height", "matches", "support")) {
            val blocked = search()
            panel(blocked)
            val reason =
                when (why) {
                    "rival" -> panel(blocked, copy = true)
                    "height" -> panel(blocked, height = 1.0)
                    "support" -> panel(blocked, count = 21, inliers = 12)
                    else -> panel(blocked, count = 15)
                }
            check(reason.reason == why && blocked.confirmMap(Move.NONE, frame, 1.3) == null)
        }
    }

    /** Each look could show a mirror. Which of them may settle the room together? */
    private fun severalLooks() {
        val head = vec(.0, 1.5, .0)
        val jump = Move(rot(.0, 1.1, .0), vec(1.4, -.5, .9))
        val old = Pose(.0, Move.NONE.r, head, DoubleArray(3), DoubleArray(3))
        val views = stations.map { listOf(Backdrop(old, emptyList(), ByteArray(0), ImageSize.PICO)) }
        // The glass that could explain a look stands in front of the user, 50 degrees to each side.
        fun look(t: Double, degrees: Double, off: Double = .0, x: Double = .0): Places.Look {
            val at = add(jump.at(head), vec(x, .0, .0))
            val pose =
                Pose(t, mm(jump.r, rot(.0, -degrees * PI / 180, .0)), at, DoubleArray(3), DoubleArray(3))
            val by = Move(jump.r, add(jump.p, vec(off, .0, .0)))
            return Places.Look(pose, by, .001, .003, head).apply {
                mirrors =
                    BooleanArray(180) { abs((2.0 * it - degrees).IEEErem(360.0)) < 50 }
            }
        }
        fun ask(search: Recall, look: Places.Look): String {
            val probe = Places.Probe()
            val result = search.confirm(listOf(look), probe)
            check((result != null) == (probe.reason == "placed"))
            return probe.reason
        }
        fun recall() = Recall(known, .0, views)
        val reference = Move(rot(.02, -.7, .01), vec(-1.5, .4, .8))
        fun frame(by: Move) = MapFrame(.0, reference * by.back())
        val map = frame(jump)
        val alone = recall()
        check(alone.confirmMap(reference, map, .0) == null)
        val first = look(.0, .0, off = .028)
        check(ask(alone, first) == "turn")
        check(alone.confirmMap(null, map, .1) == null)
        check(alone.confirmMap(reference, null, .1) == null)
        check(alone.confirmMap(reference, map, 12.1) == null)
        check(alone.confirmMap(reference, MapFrame(.05, map.stationary), .1) == null)
        val late = recall().apply { beside(alone.resume()) }
        val answer = checkNotNull(late.confirmMap(reference, map, 1.5))
        check(answer.confirmedBy === map && answer.best.by === first.by && answer.byRoom)
        val independent = Places.Look(first.pose, first.by, first.turn, first.shift, head)
            .apply { independent = true }
        val direct = checkNotNull(recall().confirm(listOf(independent), Places.Probe()))
        check("the map must not improve the reported error", answer.sd == direct.sd)
        val log = ReturnLog("start", .0, .0)
        log.back(1.5, answer)
        check("back=map+walls after=1.5" in log.line(2.0, null))
        val missed = recall()
        val probe = Places.Probe()
        check(missed.confirm(listOf(independent), probe, afterMiss = true) == null)
        check(probe.reason == "second-view")
        check(missed.confirmMap(reference, map, .2)?.best?.by === independent.by)

        // A different map must leave the ordinary two-wall path intact.
        val wrong = frame(jump * Move(rot(.0, Math.toRadians(175.0), .0), vec(1.4, .0, .0)))
        check(alone.confirmMap(reference, wrong, .2) == null && alone.needsTurn)
        check(ask(alone, look(1.0, 180.0)) == "placed" && alone.result?.confirmedBy == null)
        for (offset in listOf(.041, .54, 2.5)) {
            val copy = recall()
            check(ask(copy, look(.0, .0, off = offset)) == "turn")
            check(copy.resume().confirmMap(reference, map, .2) == null)
            check(copy.confirmMap(reference, wrong, .2) == null)
        }
        check(map.tells(reference * jump.back()) && !map.tells(wrong.stationary))
        // After a long sleep the headset settles in a new map first and finds the old one later.
        val twice = recall()
        check(ask(twice, look(.0, .0)) == "turn")
        check(twice.confirmMap(reference, wrong, .2) == null)
        check("the old map counts for the look that waits", twice.confirmMap(reference, map, .5) != null)
        val again = recall()
        check(ask(again, look(.0, .0, off = .54)) == "turn")
        check(again.confirmMap(reference, map, .2) == null)
        check(ask(again, look(1.0, 20.0)) == "disagree" && ask(again, look(2.0, 20.0)) == "turn")
        check("each look asks for itself", again.confirmMap(reference, map, 2.2) != null)
        val tilt = recall()
        check(ask(tilt, look(.0, .0)) == "turn")
        val r = rot(.02, .0, .0)
        val aboutHead = Move(r, sub(head, mv(r, head)))
        check(tilt.confirmMap(reference, frame(jump * aboutHead), .2) == null)
        val rival = recall()
        ask(rival, look(.0, .0))
        rival.confirm(emptyList(), Places.Probe().apply { reason = "rival" })
        check(rival.confirmMap(reference, map, .2) == null)
        val uncertain = recall()
        val weak = Places.Look(first.pose, jump, .0, .050, head)
        check(ask(uncertain, weak) == "second-view")
        check(uncertain.confirmMap(reference, map, .2, probe) == null && probe.reason == "uncertain")

        // The looks of a real restart: 0, 4.8 and 13 s, with 160 matches and more each.
        val turned = recall()
        check(ask(turned, look(.0, -1.0)) == "turn" && turned.needsTurn)
        check(ask(turned, look(4.8, -57.0)) == "turn" && turned.needsTurn)
        check("the second look is still there", ask(turned.resume(), look(13.0, 97.0)) == "placed")
        check("but not for ever", ask(turned.resume(), look(17.0, 97.0)) == "turn")

        // A mirror that has moved agrees with itself however often it is seen.
        val mirror = recall()
        for ((i, a) in listOf(.0, 40.0, -30.0, 20.0, 60.0).withIndex()) {
            val why = ask(mirror, look(2.0 * i, a, x = .15 * i))
            check("a common pane stays possible", why == "turn") { "look $i: $why" }
        }

        // The look behind the user is the real room. No earlier look may outvote it or join it.
        val moved = recall()
        ask(moved, look(.0, .0, off = .3))
        ask(moved, look(2.0, 60.0, off = .3))
        check(ask(moved, look(4.0, 180.0)) == "disagree")
        check(moved.confirmMap(reference, map, 4.1) == null)
        check(ask(moved, look(6.0, 170.0, x = .2)) == "turn")
        check(ask(moved, look(8.0, 40.0)) == "placed")
        // Agreement with one of the kept looks is not enough, the newest or the oldest.
        for (off in listOf(.06, -.02)) {
            val split = recall()
            ask(split, look(.0, .0))
            ask(split, look(2.0, 60.0, off = .035))
            check(ask(split, look(4.0, 180.0, off = off)) == "disagree")
            check(ask(split, look(6.0, 170.0, off = off)) == "turn")
        }
    }

    fun checks() {
        acrossViews()
        limitedViews()
        // With only a forward wall, a moving mirror is still possible.
        check("a second look cannot disprove a common mirror", run(11, Wall.SHELVES) == null)
        val recovered = checkNotNull(run(182, Wall.PALE_TALL, spike = true))
        check(
            "a lone displaced exposure cannot win after earlier misses",
            recovered.pictures > 5 && recovered.worst < 12,
        )
        val directions = ArrayList<String>()
        val turn = checkNotNull(run(191, Wall.DISTANT, turn = true) { _, why -> directions += why })
        check(
            "a second wall can rule out the same mirror without a step",
            turn.pictures == 2 && turn.error < 15 && "room=turn" in directions.first(),
        )
        directions.clear()
        val slow =
            run(191, Wall.DISTANT, turn = true, slow = true) { _, why -> directions += why }
        check("the last two of three slow looks settle the room", slow?.pictures == 3) {
            "$directions"
        }
        check(checkNotNull(slow).error < 15 && directions.take(2).all { "room=turn" in it })
        severalLooks()
        val cabinet = checkNotNull(run(11, Wall.SHELVES, walk = true))
        check("a surveyed path supports the wall", cabinet.error < 15)
        check("few matches by the mount still need another view", run(151, Wall.PALE_LEFT) == null)
        val a = checkNotNull(run(181, Wall.PALE_LEFT))
        check(
            "no station or network needed",
            a.pictures == 1 && a.error < 15 && a.sd in a.error..50.0,
        )
        check(
            "a tall user can look across the same wall",
            checkNotNull(run(181, Wall.PALE_TALL)).error < 30,
        )
        check(
            "a measured station can be in front of a moved mirror",
            run(181, Wall.PALE_GLASS) == null,
        )
        check(
            "both levels of the same shelf can move together",
            run(181, Wall.PALE_FURNITURE) == null,
        )
        check("a shared poster is not a room", run(11, Wall.POSTER) == null)
        check("a moved bookcase has depth too", run(43, Wall.BOOKCASE) == null)
        check("only a bookcase has texture", run(61, Wall.WHITE_BOOKCASE) == null)
        check(
            "a translated mirror moves its image twice as far",
            run(131, Wall.MIRROR_SHIFT) == null,
        )
        check("a turning mirror also rotates a virtual room", run(131, Wall.MIRROR_TURN) == null)
        check("two rooms fit", run(11, Wall.TWINS) == null)
        val probes = ArrayList<String>()
        val rival = run(52, Wall.UNEQUAL) { _, line -> probes += line }
        check("a single rival at the other end of the room", rival == null)
        check(
            "one record per probe, including the competing fit",
            probes.size == 4 &&
                probes.all { '\n' !in it } &&
                probes.any { "room=rival" in it && "rival=0 " !in it },
        )
        fun view(t: Double) =
            Backdrop(
                Pose(t, rot(-1.0, t, .0), vec(.0, 1.4, .0), DoubleArray(3), DoubleArray(3)),
                List(700) { DoubleArray(6) },
                ByteArray(700 * MARK),
                ImageSize.PICO,
            )
        val memory = BackdropMemory()
        memory.add(view(.0))
        val pose = view(.0).pose
        val roll = Pose(.5, mm(pose.r, rot(.0, .0, 1.0)), pose.p, pose.w, pose.v)
        check("roll adds no coverage", !memory.wants(roll))
        val jump = Move(rot(.0, .01, .0), vec(.01, .0, .0))
        val after = memory.around(stations, listOf(Leap.Jump(jump, .1))).flatten().single()
        check(
            "pre-fit wall moves into survey frame",
            norm(sub(after.pose.p, jump.at(view(.0).pose.p))) < 1e-6,
        )
        for (i in 1..45) memory.add(view(.5 * i))
        val backs = memory.around(stations)
        check(backs.sumOf { it.size } <= 16)
        val wallOnly = checkNotNull(Glance(known).against(known, backs))
        check(
            "Keep cannot use room-only views as station evidence",
            stations.indices.none(wallOnly::has),
        )
        val group = backs.first { it.isNotEmpty() }
        fun along(x: Double) =
            Backdrop(
                Pose(.0, Move.NONE.r, vec(x, 1.5, .0), DoubleArray(3), DoubleArray(3)),
                List(WallViews.WALL_POINTS) { DoubleArray(6) },
                ByteArray(WallViews.WALL_POINTS * MARK),
                ImageSize.PICO,
            )
        val mount = along(.0)
        val crowded = along(.1)
        val full = ViewSet(1, listOf(mount, crowded) + (1..15).map { along(.4 * it) })
        val bodies = listOf(Move(Move.NONE.r, vec(.0, 2.0, 2.0)))
        val fresh = along(-1.0)
        val changed = checkNotNull(WallViews.extend(listOf(full), bodies, fresh)).single()
        check(changed.size == full.size && changed.directCount == 1 && changed.first() === mount)
        check("the redundant wall yields to a new direction", fresh in changed && crowded !in changed)
        check(WallViews.extend(listOf(changed), bodies, along(-1.1)) == null)
        val station = view(40.0)
        val mixed = group.withStation(station)
        check(
            "adding a measured station keeps room-only views separate",
            mixed.directCount == 1 && mixed.first() === station && mixed.drop(1) == group.toList(),
        )
        val many = Stored(known, .0, 1.5, List(2) { List(16) { view(it.toDouble()) } }, "{}")
        val filled = many.bytes()
        check("bound even a rich old room", filled.size < 3_000_000)
        val saved = checkNotNull(Stored.read(filled, ImageSize.PICO))
        check(
            "read back the same budget that Keep can fill",
            saved.backdrops.flatten().sumOf { it.size } in
                (Stored.MAX_POINTS - 32)..Stored.MAX_POINTS,
        )
        val search = Recall(known, .0, backs)
        // The walls below and above the stations: only the room can answer there.
        val gate = RecallTrigger(listOf(.5))
        fun turned(t: Double, pitch: Double) =
            view(t).pose.let { Pose(t, mm(it.r, rot(pitch, .0, .0)), it.p, it.w, it.v) }
        var count = 0
        for (i in 0..29) {
            val pose = turned(i.toDouble(), -1.0)
            check(!gate.due(pose, false, search) { false })
            if (gate.due(pose, false, search) { true }) {
                check(gate.attempted(pose) && !gate.tryStation(pose, search))
                count++
            }
        }
        check("new directions have a camera budget", count == RecallTrigger.PER_MINUTE)

        // The user has used up the budget with walls and looks at a station now.
        val found = (300..359).filter { i ->
            val pose = turned(i / 10.0, .2)
            gate.due(pose, false, search) { true } &&
                !gate.attempted(pose) &&
                gate.tryStation(pose, search)
        }
        check("the first look at a station is tried at once", found.first() == 300) { "$found" }
        check("and again while the user looks at it", found.size in 1..2) { "$found" }

        val broken = RecallTrigger(listOf(.5))
        val blanks = (0 until 600).filter { i ->
            val pose = turned(i / 10.0, .2)
            broken.due(pose, false, search) { true } && broken.attempted(pose).also { broken.blank(pose) }
        }
        check("a camera without pictures is opened less and less often", blanks.size in 5..7) {
            "$blanks"
        }

        // The first, fifth, ... probe always sees the floor.
        val alternating = RecallTrigger(listOf(.5))
        val bursts =
            (0..7).filter { i ->
                val r = rot(if (i % 2 == 0) -1.0 else .25, .0, .0)
                val p = Pose(i.toDouble(), r, pose.p, pose.w, pose.v)
                check(alternating.due(p, false, search) { true })
                alternating.attempted(p)
                alternating.tryStation(p, search)
            }
        check("a downwards look must not use the finder budget", bursts == listOf(1, 7))
    }

    @JvmStatic
    fun main(args: Array<String>) {
        for (seed in args[0].toInt() until args[0].toInt() + args[1].toInt()) {
            for (wall in Wall.entries) {
                if (args.size > 2 && wall.name !in args.drop(2)) continue
                val a =
                    run(
                        seed,
                        wall,
                        walk = "--walk" in args,
                        turn = "--turn" in args,
                        spike = "--spike" in args,
                        slow = "--slow" in args,
                    ) { _, line ->
                        if ("--probes" in args) System.err.println("$seed $wall $line")
                    }
                val label =
                    when {
                        a == null -> "miss"
                        wall in
                            listOf(
                                Wall.PALE_GLASS,
                                Wall.PALE_FURNITURE,
                                Wall.OTHER,
                                Wall.POSTER,
                                Wall.BOOKCASE,
                                Wall.WHITE_BOOKCASE,
                                Wall.MIRROR,
                                Wall.MIRROR_SHIFT,
                                Wall.MIRROR_TURN,
                                Wall.TWINS,
                                Wall.UNEQUAL,
                                Wall.EMPTY,
                                Wall.REPEATED,
                            ) || !(a.worst < 50) -> "WRONG"
                        else -> "ok"
                    }
                val score =
                    a?.let {
                            "${it.seconds} ${it.pictures} ${it.error} ${it.sd} ${it.ms} ${it.worst}"
                        }
                        .orEmpty()
                println("$seed $wall $label $score")
            }
        }
    }
}
