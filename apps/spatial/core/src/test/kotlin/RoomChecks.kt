package io.github.haor.overlap.core

import kotlin.math.PI
import kotlin.random.Random

// Invented optics and a plain box. The first pass isolates geometry from recognition.
private val lens =
    Rig(
        DoubleArray(33).apply {
            for (e in listOf(0, 9)) {
                this[e] = 1000.0
                this[e + 1] = 1000.0
                this[e + 2] = PW * .5
                this[e + 3] = PH * STRETCH * .5
            }
            this[21] = -.03
            this[27] = .06
        },
        1.0,
        image = ImageSize.PICO,
    )

private val box =
    Shape("box", DoubleArray(24) { i -> if (i / 3 and (1 shl (i % 3)) == 0) -.04 else .04 })

private val exact =
    object : Net {
        private val maps = Array(2) { FloatArray(48 * 48 * 2) { if (it % 2 == 0) 0f else -2.4f } }

        override fun run(left: FloatArray, right: FloatArray) = maps
    }

private class Room(val seed: Int) {
    val rng = Random(seed + 8100)
    val head = vec(.0, listOf(.8, 1.2, 1.65)[seed % 3], .0)
    val sweep = listOf(.0, .2, .5, 1.0)[seed % 4]
    val narrow = seed % 5 == 0
    val visible = if (narrow) 2 else 2 + seed / 5 % 3
    val count = if (visible < 4 && seed % 2 == 0) visible + 1 else visible
    val yaw = rng.nextDouble(-PI, PI)
    val bodies =
        List(count) { k ->
            val sign = if (k % 2 == 0) -1.0 else 1.0
            val y = if (narrow) 1.5 + sign * .1 else rng.nextDouble(.65, 2.9)
            val r = rng.nextDouble(1.2, 3.2)
            val p =
                when {
                    k >= 2 -> vec(sign * r * .7, y, if (k == 2) 1.3 else -1.4)
                    narrow -> vec(sign * .38, y, -2.4)
                    seed % 5 == 1 -> vec(sign * .17, y, -1.3 - k * 1.5)
                    seed % 5 == 2 -> vec(sign * r * .65, y, -r * .8)
                    else -> vec(sign * r * .55, y, -sign * r * .75)
                }
            val roll = if (k == 0 && seed % 7 == 0) PI else rng.nextDouble(-.25, .25)
            Move(mm(facing(p, head).r, rot(.0, .0, roll)), p)
        }
    val truth = Move(rot(.0, yaw, .0), bodies[0].p)
    val layout =
        Layout(
            bodies.mapIndexed { k, b ->
                val p = truth.back() * b
                Listed("s$k", p.r, p.p)
            }
        )

    // The list arrives after the user has looked at all visible stations.
    fun measure(
        choices: List<Shape> = listOf(box),
        net: Net = exact,
        sight: Sightings = Sightings(lens),
        reference: ((DoubleArray) -> Standing?)? = null,
    ): Live {
        val patch = Patch(652, 456, 320, 320, ByteArray(320 * 320 * 3))
        for (k in 0 until visible) {
            val p = bodies[k].p
            val across = unit(cross(sub(p, head), vec(.0, 1.0, .0)))
            repeat(10) { i ->
                val eye = add(head, across, sweep * (i / 9.0 - .5))
                val id = 10 * k + i
                val pose = Pose(id * .35, facing(eye, p).r, eye, DoubleArray(3), DoubleArray(3))
                val snap = Sight(id, pose, listOf(patch, patch), .9)
                val ray = sub(p, eye)
                sight.take(listOf(Spot(.9, eye, unit(ray), norm(ray), snap, emptyList())))
            }
        }
        return Live(lens, layout, choices, net, sight = sight, reference = reference)
    }

    // Reuse the selected points, but project them independently of the fitted transform.
    // The offset between the eyes is fixed for the visit. A station can also look wider
    // in all its pictures. Neither error disappears by adding more points to one outline.
    fun noisyHand(result: Live.Result): Double {
        val tilt = rot(rng.nextDouble(-.005, .005), .0, rng.nextDouble(-.005, .005))
        val actual = Move(mm(tilt, truth.r), truth.p)
        val poses = result.used.map { it.second.pose }
        val bias = rng.nextDouble(-.8, .8)
        val spread = DoubleArray(count) { rng.nextDouble(-.12, .12) }
        val measured =
            layout.stations.map {
                val skew = rot(DoubleArray(3) { rng.nextDouble(-.009, .009) })
                actual * Move(mm(it.r, skew), it.p)
            }
        val observations =
            result.obs.mapIndexed { index, o ->
                val f = index / 2
                val camera = lens.camera(poses[f], o.eye, null, 0)
                val body = measured[o.k]
                val t = DoubleArray(o.t.size)
                for (i in o.s.indices) {
                    val local = o.y.copyOfRange(3 * i, 3 * i + 3)
                    val p = tv(camera.r, sub(body.at(local), camera.o))
                    lens.project(p[0], p[1], p[2], o.eye, t, 2 * i)
                    val d = spread[o.k] + rng.nextDouble(-.24, .24)
                    t[2 * i] += o.n[2 * i] * d + o.eye * bias
                    t[2 * i + 1] += o.n[2 * i + 1] * d
                }
                Obs(f, o.eye, o.k, o.y, t, o.n, o.s, o.late)
            }
        val start = result.q.copyOf()
        start[0] += .008
        start[3] += .015
        start[5] -= .02
        val fit = Solver(lens, layout).solve(start, poses, observations, 8)
        return hand(fit.withGravity(layout), actual)
    }

    // A settling strap rotates the two eyes in opposite directions. Reproject the
    // same physical corners under an independent, non-polynomial time history.
    fun bending(result: Live.Result) {
        val poses = result.used.map { it.second.pose }
        val mid = (poses.minOf { it.t } + poses.maxOf { it.t }) / 2
        val readings =
            result.obs.mapIndexed { i, o ->
                val f = i / 2
                val camera = lens.camera(poses[f], o.eye, null, 0)
                val yaw = (o.eye - .5) * .002 * kotlin.math.tanh((poses[f].t - mid) / 1.6)
                val r = mm(camera.r, rot(.0, yaw, .0))
                val xy = DoubleArray(o.t.size)
                for (j in o.s.indices) {
                    val point = bodies[o.k].at(o.y.copyOfRange(3 * j, 3 * j + 3))
                    val v = tv(r, sub(point, camera.o))
                    lens.project(v[0], v[1], v[2], o.eye, xy, 2 * j)
                }
                Obs(f, o.eye, o.k, o.y, xy, o.n, o.s, o.late)
            }
        val fit = Solver(lens, layout).solve(result.q, poses, readings, 8)
        check("changing disparity must not move the room", hand(fit.withGravity(layout)) < .02)
        check("recover the sign of the change in disparity", fit.q[fit.q.lastIndex - 1] < -.4)
        check("the changing angle is resolved", fit.driftSignal >= 25)
        check("fixed eyes have no time signal", result.solution.driftSignal < 25)
    }

    fun hand(q: DoubleArray, reference: Move = truth): Double {
        val fit = Move(worldTurn(q), stationPlace(q, layout, 0)).back()
        val errors =
            List(6) { i ->
                val point = add(head, vec(if (i < 3) -.3 else .3, -.25, -.3 - .2 * (i % 3)))
                norm(sub(fit.at(point), reference.back().at(point)))
            }
        return median(errors.toDoubleArray())
    }
}

private fun repeatedSurvey() {
    val room = Room(3)
    fun camera(decision: SelfCal.Decision) =
        SelfCal.Estimate(
            lens,
            .0,
            Array(34) { DoubleArray(34) },
            .003,
            .002,
            .001,
            8.0,
            8.0,
            120,
            30,
            decision,
            contradicted = decision == SelfCal.Decision.WAIT,
        )
    val saved = camera(SelfCal.Decision.KEEP)
    val sight = Sightings(lens, calibration = saved)
    var prior: Standing? = null
    val live = room.measure(sight = sight, reference = { prior })
    check(live.settle())
    val placed = live.result!!
    val shot = placed.used.last().second
    val reads = live.reads
    fun refit(px: Double): SelfCal.Estimate {
        val revised =
            Rig(
                lens.n.copyOf().also {
                    it[2] += px
                    it[11] += px
                },
                lens.sizeBias,
                image = lens.image,
            )
        return SelfCal.Estimate(
            revised,
            .0,
            saved.covariance,
            .002,
            .001,
            .001,
            1.5,
            1.4,
            120,
            30,
            SelfCal.Decision.REFIT,
        )
    }
    check(!sight.updateLens(saved, live) { error("the same lens cannot restart the solve") })
    val small = refit(.05)
    offlineOutlines(small, saved)
    check(!sight.updateLens(small, live) { error("a slight adjustment can wait") })
    check(sight.alternative === small && live.result === placed && live.reads == reads)
    check(!live.canDefer(refit(12.0))) { "a material correction needs new readings" }
    sight.updateLens(camera(SelfCal.Decision.WAIT)) { error("do not apply a disputed lens") }
    for (i in 1..5) {
        val p = shot.pose
        val pose = Pose(p.t + i * .3, p.r, p.p, p.w, p.v)
        val place = live.place(1)!!
        val ray = sub(place, p.p)
        val next = Sight(200 + i, pose, shot.eyes, .9)
        live.feed(listOf(Spot(.9, p.p, unit(ray), norm(ray), next, emptyList())))
    }
    check(live.steady && sight.unverified && sight.calibration === saved)
    val weak = surveyProgress(live)
    check(!weak.trackable) { "the design alone is not enough: ${weak.handSD}" }
    val reopened = Sightings(lens, calibration = saved).also { it.restored(true) }
    val late = room.measure(sight = reopened)
    check(late.settle() && late.confirmHousing())
    check("a restart cannot verify a disputed lens",
        surveyProgress(late, true, late = true).known?.exact == false)
    fun previous(shift: Double, seasoned: Boolean = true) =
        Standing(
            weak.stations.map { Move(it.at.r, add(it.at.p, vec(shift, .0, .0))) },
            box.name,
            listOf(0, 1),
            .018,
            seasoned,
        )
    prior = previous(.020)
    val checked = surveyProgress(live)
    check(checked.unverified && checked.handSD in .038..<LOST_SD)
    check(Guide(room.layout).next(1.0, Move.NONE, checked).step == Step.DONE)
    val earlier = previous(.020)
    val moved =
        earlier.places.mapIndexed { i, at ->
            Move(at.r, add(at.p, vec(if (i == 0) .02 else -.02, .0, .0)))
        }
    prior = Standing(moved, box.name, earlier.seen, earlier.sd, true)
    check("an inconsistent pair must count against the estimate", !surveyProgress(live).trackable)
    prior = previous(.040)
    check(!surveyProgress(live).trackable)
    prior = previous(.0, false)
    check(!surveyProgress(live).trackable)
}

private fun centredBox(key: DoubleArray): Find {
    val pixels = DoubleArray(22)
    for (i in 0..10) {
        lens.project(key[3 * i], key[3 * i + 1], 2.0 + key[3 * i + 2], 0, pixels, 2 * i)
        pixels[2 * i + 1] /= STRETCH
    }
    return Find(.95f, FloatArray(22) { pixels[it].toFloat() })
}

/** A side step around a station two metres away, which stays in the middle of the picture. */
private fun sideways(yaw: Double, i: Int): Move {
    val ahead = vec(.0, .0, -2.0)
    val r = rot(.0, yaw + (i / 11.0 - .5) * .15, .0)
    return Move(r, sub(mv(rot(.0, yaw, .0), ahead), mv(r, ahead)))
}

/** The second station is in view when a lens fit arrives. The first has no new pictures. */
private fun offlineOutlines(fit: SelfCal.Estimate, keep: SelfCal.Estimate) {
    val key = DoubleArray(9) + box.points
    fun judge(rig: Rig) = Judge(rig, listOf(box), key, exact)
    val sight = Sightings(lens, judge(lens))
    val find = centredBox(key)
    repeat(24) { i ->
        val h = sideways(if (i < 12) .0 else PI, i % 12)
        val pose = Pose(i * .4, h.r, h.p, DoubleArray(3), DoubleArray(3))
        val spots =
            sight.spots(i, pose, listOf(find)) { _, x, y, w, h ->
                Patch(x, y, w, h, ByteArray(w * h * 3))
            }
        sight.take(spots)
    }
    val guide = Guide(null)
    fun cue() =
        guide.next(
            9.3,
            Move.NONE,
            Progress(Live.Phase.LOOKING, sight.preview(emptyList(), 9.3), emptyList(), false),
        )
    check(cue().step == Step.MORE)
    val old = sight.spotted
    check(sight.updateLens(fit, judgeFor = ::judge))
    check("both outlines are measured again before another frame", cue().step == Step.MORE)
    check(sight.spotted.none { s -> old.any { it.body === s.body } })
    val vague =
        object : Net {
            override fun run(left: FloatArray, right: FloatArray): Array<FloatArray> {
                check("no empty preview during the check", sight.preview(emptyList(), 9.3).size == 2)
                return Array(2) { FloatArray(48 * 48 * 2) }
            }
        }
    check(sight.updateLens(keep) { Judge(it, listOf(box), key, vague) })
    check("a rejected outline cannot finish the pair", cue().step == Step.FIND)
}

/** Only the last station is still in view when the stereo matches change. */
private fun shiftedOutlines(count: Int, rejectOne: Boolean) {
    val key = DoubleArray(9) + box.points
    val notes = mutableListOf<String>()
    val sight = Sightings(lens, say = { notes += it })
    var shifted = false
    val net =
        object : Net {
            override fun run(left: FloatArray, right: FloatArray): Array<FloatArray> {
                if (shifted) {
                    check(sight.preview(emptyList(), .0).size == count)
                    check(sight.retained.shift !== sight.eyeShift)
                    if (rejectOne && left[0] > 1f) return Array(2) { FloatArray(48 * 48 * 2) }
                }
                return exact.run(left, right)
            }
        }
    sight.judge = Judge(lens, listOf(box, Shape("other", box.points)), key, net)
    fun see(i: Int, station: Int) {
        val h = sideways(station * 2 * PI / count, i % 12)
        val pose = Pose(i * .4, h.r, h.p, DoubleArray(3), DoubleArray(3))
        val spots =
            sight.spots(i, pose, listOf(centredBox(key))) { eye, x, y, w, h ->
                if (shifted || i == 0) {
                    // At two metres the two views differ by 30 px. Move the right one by 6 px.
                    val u = PW / 2 - 96 - eye * (if (shifted) 24 else 30)
                    Patch(u, PH / 2 - 96, 192, 192, Random(42).nextBytes(192 * 192 * 3))
                } else {
                    // Mark the second station red so the network can reject just that outline.
                    val rgb = ByteArray(w * h * 3) { if (station == 1 && it % 3 == 0) 100 else 0 }
                    Patch(x, y, w, h, rgb)
                }
            }
        sight.take(spots)
    }
    val guide = Guide(null)
    fun finished(): Int {
        val now = count * 4.8
        val p = Progress(Live.Phase.LOOKING, sight.preview(emptyList(), now), emptyList(), false)
        val cue = guide.next(now, Move.NONE, p)
        check(cue.step == Step.MORE)
        return cue.targets.count { it.known && it.part >= 1 }
    }
    repeat(count * 12) { see(it, it / 12) }
    check(finished() == count)
    val previous = checkNotNull(sight.eyeShift)
    val before = sight.spotted
    notes.clear()
    shifted = true
    repeat(2) { see(count * 12 + it, count - 1) }
    check(sight.eyeShift!!.disagrees(previous))
    val expected = if (rejectOne) count - 1 else count
    check(
        "only freshly confirmed outlines remain",
        sight.spotted.count { it.enoughAlone } == expected,
    )
    check(sight.spotted.none { s -> s.body != null && before.any { it.body?.r === s.body.r } })
    check(finished() == expected)
    check(notes.single().endsWith("clear=$count->$expected"))
    check(sight.retained.shift === sight.eyeShift)
    check(PendingSweep(sight, expected, .0, 1.6).complete)
}

internal fun roomChecks() {
    repeatedSurvey()
    shiftedOutlines(3, false)
    shiftedOutlines(4, false)
    shiftedOutlines(4, true)
    // An indistinguishable second housing gets one look at every crop. It cannot
    // restart the solver on a tie or borrow a housing from another generation.
    val roomForTies = Room(2)
    val tied = roomForTies.measure(listOf(box, Shape("box.second", box.points)))
    check(tied.settle())
    val original = tied.result
    val reads = tied.reads
    check(tied.confirmHousing() && tied.result === original)
    val checked = tied.reads
    check(checked >= reads + checkNotNull(original).n)
    check(tied.confirmHousing() && tied.reads == checked)
    val reliable = checkNotNull(tied.known())
    check("clear views can start tracking", checkNotNull(reliable.handSpread) < LOST_SD)
    tied.sight.updateLens(null) { error("no new lens") }
    val unsure = checkNotNull(tied.known())
    check("a warning alone cannot change the placement or housing", tied.result === original)
    val risk = checkNotNull(unsure.accuracy).handError / P80
    val tracking = TrackedFit(Unit, unsure, .0, roomForTies.head).keep.error(.0, roomForTies.head)
    check(
        "a conditional fit cannot hide an uncertain camera from the PC",
        tracking >= risk && tracking > checkNotNull(reliable.handSpread),
    )
    fun choose(bodies: Double, all: Double, old: Housing? = null) =
        Housing.choose("box", "box.second", Housing.evidence(bodies, all), old)
    check("a near tie keeps the usual housing", choose(.25, .25).name == "box")
    // Real pictures of a one-piece station while the head moved, and the closest rendered step.
    check("many blurred pictures are one vote", choose(-3.6, 16.8).name == "box")
    check("the size of the stations decides", choose(2.0, 7.8).name == "box.second")
    val history = choose(-100.0, -100.0).bounded()
    check("weak evidence cannot flip the saved housing", choose(2.0, 7.8, history).name == "box")
    val strong = Housing.VOTE + Housing.SURE + .1
    check(
        "one strong sweep can overrule even saturated history",
        choose(strong, strong, history).name == "box.second",
    )
    check("unverified shells cannot earn a vote", unsure.housing == null)

    // Only the full review sees the true outlines. No lens update is involved.
    var reviewing = false
    fun outlines(at: (Int) -> Float) =
        object : Net {
            val maps =
                Array(2) { FloatArray(48 * 48 * 2) { if (it % 2 == 1) -2.4f else at(it / 2) } }

            override fun run(left: FloatArray, right: FloatArray) =
                if (reviewing) exact.run(left, right) else maps
        }
    val shells = listOf(box, Shape("box.other", box.points))
    fun reviewed(net: Net): Pair<Live.Result, Live.Result> {
        reviewing = false
        val live = roomForTies.measure(shells, net)
        check(live.settle())
        val first = checkNotNull(live.result)
        reviewing = true
        check(live.confirmHousing())
        return first to checkNotNull(live.result)
    }
    val (sure, same) = reviewed(outlines { if (it % 2 == 0) .02f else -.02f })
    check("sharper outlines alone cannot change the housing", same === sure && same.shape == 0)
    val (wide, right) = reviewed(outlines { .07f })
    val gain = 8 * (wide.cost / wide.n - right.cost / right.n)
    check(
        "stations that look too large get the other housing, independently of station order",
        wide.shape != right.shape && gain > .0 && gain < Live.PLAIN,
    )
    val unrelated = roomForTies.measure(listOf(box, Shape("different", box.points)))
    check(unrelated.settle())
    val before = unrelated.reads
    check(unrelated.confirmHousing() && unrelated.reads == before)
    fun progress(
        sd: Double,
        verified: Boolean = true,
        lateCost: Double? = null,
        margin: Double = 99.0,
        tilt: Double = .0,
    ) =
        Progress(
            Live.Phase.ALIGNED,
            emptyList(),
            reliable.bodies.map { Measured(it, 10, .4) },
            true,
            known =
                Known(lens, box, reliable.bodies, reliable.fat, reliable.squint, handSpread = sd),
            unverified = !verified,
            surveyed = true,
            margin = margin,
            lateFit = lateCost?.let { LateFit(it, tilt) },
        )
    val here = roomForTies.head
    val aim = reliable.bodies.first().p
    val front = facing(here, aim)
    val side = unit(cross(sub(aim, here), vec(.0, 1.0, .0)))
    val over = add(here, side, Guide.SIDE + .01)
    fun guide() = Guide(roomForTies.layout)
    for (sd in listOf(.03, .045, .0495)) check(
        "a qualified result does not wait for another sweep",
        guide().next(1.0, front, progress(sd)).step == Step.DONE,
    )
    for (sd in listOf(.050, .055, .062)) {
        val p = progress(sd)
        val guide = guide()
        val first = guide.next(1.0, front, p)
        check(first.step == Step.HOLD && first.targets.first().reach?.full == false)
        check("extra movement keeps the two completed bars", first.targets.all { it.part == 1.0 })
        check("name the missing movement", guide.advice?.action == Advice.Action.LEAN)
        check(guide.next(2.0, facing(over, aim), p).step == Step.DONE)
        check(guide.next(3.0, front, p).step == Step.DONE)
        val still = Guide(roomForTies.layout)
        check(still.next(1.0, front, p).step == Step.HOLD)
        check(still.next(1.0 + Guide.PATIENCE, front, p).step == Step.DONE)
    }
    val refit = guide()
    check(refit.next(1.0, front, progress(.062)).step == Step.HOLD)
    check(refit.next(2.0, front, progress(.020)).step == Step.DONE)
    fun ends(p: Progress, held: Boolean = false): Cue {
        val guide = guide().also { it.held = held }
        check(guide.next(1.0, front, p).step == Step.HOLD)
        return guide.next(1.0 + Guide.PATIENCE, front, p)
    }
    check(ends(progress(ROUGH_SD)).let { it.step == Step.RETRY && it.hint == Hint.UNSURE })
    // The estimate of an unverified lens comes from the design. All three weak results that it
    // let pass in 528 simulated visits were wrong by 50 to 83 mm.
    check(guide().next(1.0, front, progress(.0495, verified = false)).step == Step.DONE)
    for (sd in listOf(.050, .062, ROUGH_SD)) {
        val end = ends(progress(sd, verified = false))
        check(end.step == Step.RETRY && end.hint == Hint.PARALLAX)
    }
    for (sd in listOf(.050, .055, .0599)) {
        val late = progress(sd, false, lateCost = 6.0)
        check(late.trackable && !late.known!!.exact && late.handSD == sd)
        check(!late.corrects(progress(.03).known!!))
        check(!progress(sd, false, lateCost = 12.0).trackable)
        check(!progress(sd, false, lateCost = 6.0, tilt = Live.LEVEL).trackable)
        check(!progress(sd, false, lateCost = 6.0, margin = Live.PLAIN - 1).trackable)
    }
    check(!progress(.060, false, lateCost = 6.0).trackable)
    check(!progress(.048, false, lateCost = 24.0, tilt = Live.LEVEL).trackable)
    check(progress(.048, false, lateCost = 24.0).trackable)
    check(progress(.048, false, lateCost = 6.0, tilt = Live.LEVEL).trackable)
    check(progress(.048, true, lateCost = 24.0, tilt = Live.LEVEL).trackable)
    // A limited survey fills a gap only. It must not end in place of an exact one.
    check(guide().also { it.held = true }.next(1.0, front, progress(.0495)).step == Step.DONE)
    check(ends(progress(.062), held = true).step == Step.RETRY)
    val errors = ArrayList<Double>()
    for (seed in 0 until 60) {
        val room = Room(seed)
        val live = room.measure()
        val sound = live.settle()
        val stations =
            live.result
                ?.let { r ->
                    live.seen.mapIndexed { k, n ->
                        Measured(
                            Move(stationTurn(r.q, room.layout, k), live.place(k)!!),
                            n,
                            live.side(k),
                        )
                    }
                }
                .orEmpty()
        val progress = Progress(live.phase, live.spotted, stations, sound)
        val guide = Guide(room.layout)
        val head = Move(Move.NONE.r, room.head)
        val cue = guide.next(16.0, head, progress)
        val ok =
            if (cue.step == Step.MORE) {
                check(cue.targets.count { it.part >= 1 } in 2 until room.count)
                guide.next(28.0, head, progress).step == Step.DONE
            } else cue.step == Step.DONE
        // A close pair needs a second viewpoint, even when both outlines look sharp.
        val enough = !room.narrow || room.sweep >= .5
        check(ok == enough) { "Room $seed, ${cue.step}, ${live.report().first()}" }
        if (ok) {
            val answer = live.result!!
            check(room.hand(answer.q) < .06) { "Wrong alignment in room $seed" }
            if (seed == 2) room.bending(answer)
            val error = room.noisyHand(answer)
            check(error < .06) { "Room $seed, noisy hand error ${error * 1000} mm" }
            errors += error
        } else {
            // A step may be impossible. The same narrow view must never become an answer.
            check(cue.targets.count { it.part >= 1 } >= 2)
            for (i in 1..600) {
                val next = guide.next(16.0 + i * .1, head, progress)
                check(next.step != Step.DONE && next.step != Step.MORE)
                if (next.step == Step.RETRY) break
                check(i < 600) { "Room $seed still waiting with two full bars" }
            }
        }
    }
    errors.sort()
    val middle = median(errors.toDoubleArray())
    val p90 = errors[errors.size * 9 / 10]
    println(
        "rooms, ${errors.size} of 60 finished, noisy hand median %.1f mm, p90 %.1f mm"
            .format(middle * 1000, p90 * 1000)
    )
    check(middle < .010 && p90 < .025) { "Poor alignment across rooms" }
}

internal fun verticalGlance() {
    val pose = Pose(.0, rot(1.35, .0, .0), Move.NONE.p, DoubleArray(3), DoubleArray(3))
    for (x in listOf(.001, .0)) {
        val station = Move(rot(-PI / 3, .0, .0), vec(x, 1.2, .0))
        val known = Known(lens, box, listOf(station), DoubleArray(1), .0)
        val glance = Glance(known)
        val keep = DriftTracker(known, .0, pose.p)
        check(glance.shows(pose, station))
        val seen =
            glance.look(exact, pose, 0, station, keep.reach) { _, u, v, w, h ->
                Patch(u, v, w, h, ByteArray(3 * w * h) { 100 })
            }!!
        check(seen.runs > 0 && seen.clear) { "No outline at x=$x" }
        repeat(3) { check(keep.take(keep.next, List(3) { seen }, pose.p) == DriftTracker.Word.SAME) }
    }
}
