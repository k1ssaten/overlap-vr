package io.github.haor.overlap.core

import kotlin.math.PI
import kotlin.random.Random

internal fun aimRing() {
    acceptedGap()
    quietFinish()
    seek()
    finishAndReject()
    afterFit()
    directChoice()
    interruptedCheck()
    checkedTime()
    nearbyLooks()
    voting()
    changeSource()
    newView()
    val a = vec(.0, .2, -2.0)
    val b = vec(.35, .2, -2.0)
    val outside = vec(.82, .2, -2.0)
    fun box(at: DoubleArray, i: Int, score: Double = .9, clear: Boolean = false) =
        Spotted(
            at,
            if (clear) 2.0 else score - .3,
            .0,
            i * .1,
            if (clear) Move(Move.NONE.r, at) else null,
            picture = i,
            score = score,
        )
    val notes = arrayListOf<String>()
    val ring = Glimpses { notes += it }
    fun see(i: Int, vararg spots: Spotted) = ring.next(.1 * i, Move.NONE, spots.toList())
    for (i in 0..10) check(see(i, box(vec(2.0, .0, -2.0), i)).state == Aim.State.FREE)
    for (i in 11..19) check(see(i, box(a, 11)).state == Aim.State.FREE)
    for (i in 20..28) {
        val score = if (i % 2 == 0) .81 else .79
        val aim = see(i, box(a, i, .8), box(b, i, score))
        if (i >= 24) check("close scores do not take the ring", aim.at === a)
        if (aim.state == Aim.State.HOLDING) check(aim.part in .0..1.0)
        if (i >= 27) check(aim.state == Aim.State.CHECKING)
    }
    for (i in 29..37) check(see(i, box(a, i, clear = true)).state == Aim.State.ACCEPTED)
    check(notes == listOf("aim held", "aim accepted"))
    check(ring.next(3.8, head(Move.NONE.p, 1.0), listOf(box(a, 38))).state == Aim.State.FREE)
    for (i in 40..97) see(i, box(b, i))
    check(notes.takeLast(2) == listOf("aim held", "aim let go"))
    for (i in 98..135) check(see(i, box(b, i)).state == Aim.State.FREE)
    ring.next(13.6, head(Move.NONE.p, 1.0), emptyList())
    for (i in 137..166) check(see(i, box(b, i)).state == Aim.State.FREE)
    check(see(167, box(b, 167)).state == Aim.State.CHECKING && ring.retried === b)

    val visit = Guide(null)
    val removed = visit.without(a)
    val empty = Progress(Live.Phase.LOOKING, emptyList(), emptyList(), false)
    for (i in 0..10) {
        val hidden = removed.next(i * .1, Move.NONE, empty, listOf(box(a, i)))
        if (i < 10)
            check(
                removed.aim.state == Aim.State.FREE &&
                    removed.aim.pulls.isEmpty() &&
                    hidden.targets.isEmpty()
            )
        else check(removed.aim.state == Aim.State.CHECKING && removed.glimpses.retried === a)
    }
    // With the eyes the user has to look at the place itself. To pass it, or to look at something
    // beside it, does not bring back what has just been taken out.
    val beside = vec(.25, .2, -2.0)
    for ((at, back) in listOf(a to true, beside to false)) {
        val taken = Guide(null).without(a)
        val first =
            (0..14).firstOrNull { i ->
                taken.next(i * .1, Move.NONE, empty, listOf(box(a, i)), Gaze(unit(at)))
                taken.glimpses.retried === a
            }
        check("a look at the place itself", if (back) first in 10..11 else first == null)
    }
    val passBy = Guide(null)
    repeat(2) { i ->
        val outsideView =
            Progress(Live.Phase.LOOKING, listOf(box(outside, i, clear = true)), emptyList(), false)
        val bars = passBy.next(.1 * i, Move.NONE, outsideView)
        val shown = passBy.display(bars, Move.NONE)
        check(
            "a passing view counts without an invitation",
            bars.targets.isNotEmpty() && shown.targets.isEmpty() && shown.step == Step.FIND,
        )
    }

    // Dwell is a display decision. A passing outline still supplies all its views and width.
    val guide = Guide(null)
    val pass = Spotted(outside, Guide.ALONE, .5, .0, Move(Move.NONE.r, outside), full = true)
    val cue =
        guide.next(.0, Move.NONE, Progress(Live.Phase.LOOKING, listOf(pass), emptyList(), false))
    check(cue.targets.single().part == 1.0 && guide.aim.state == Aim.State.FREE)
    val rolled = Move(rot(.0, .0, PI / 2), Move.NONE.p)
    check(angle(Aim.axis(rolled), Aim.axis(Move.NONE)) < .001)
    for (pitch in listOf(-1.1, .0, 1.56, PI / 2)) {
        val h = head(vec(.0, .6, .0), .7, pitch)
        val low = add(h.p, mv(h.r, vec(.0, .0, -4.0)))
        val g = Glimpses()
        for (i in 0..16) {
            val aim = g.next(.1 * i, h, listOf(box(low, i, .4)))
            if (i == 16) check("a weak station is reachable", aim.state == Aim.State.CHECKING)
        }
    }
}

private fun interruptedCheck() {
    val a = vec(.0, .25, -2.0)
    val b = vec(.8, .25, -2.0)
    val notes = mutableListOf<String>()
    val ring = Glimpses { notes += it }
    fun tick(i: Int, at: DoubleArray, clear: Boolean = false): Aim {
        val pose = if (clear) Move(Move.NONE.r, at) else null
        val spot = Spotted(at, .6, .0, i * .1, pose)
        return ring.next(i * .1, facing(Move.NONE.p, at), listOf(spot))
    }
    for (i in 0..9) tick(i, a)
    check(tick(10, a).state == Aim.State.CHECKING)
    val away = tick(11, b)
    check(
        "turning away cannot reject an unfinished look",
        away.state != Aim.State.LET_GO && away.care == .0,
    )
    for (i in 12..75) tick(i, b, clear = true)
    for (i in 76..81) check("a passing return cannot mark it again", tick(i, a).at !== a)
    check(
        "a clear outline can finish immediately",
        tick(82, a, clear = true).state == Aim.State.ACCEPTED,
    )
    check("no refusal or long retry", "aim let go" !in notes && ring.retried == null)
}

private fun checkedTime() {
    val ring = Glimpses()
    val at = vec(.0, .25, -2.0)
    val panel = Gaze.Panel(Move(Move.NONE.r, mul(at, .5)), .2, .13)
    val reading = Gaze(unit(at), panel)
    fun tick(i: Int, gaze: Gaze? = null): Aim {
        val box = Spotted(at, .6, .0, i * .1)
        return ring.next(i * .1, Move.NONE, listOf(box), gaze = gaze)
    }
    val start = (0..10).first { tick(it).state == Aim.State.CHECKING }
    for (i in 1..20) check(tick(start + i).state == Aim.State.CHECKING)
    for (i in 21..90) {
        val state = tick(start + i, reading).state
        check(state == Aim.State.WAIT || state == Aim.State.READ)
    }
    val resumed = (91..110).first { tick(start + it).state == Aim.State.CHECKING }
    check("one steady second resumes a check", resumed == 101)
    val finished = (1..55).first { tick(start + resumed + it).state == Aim.State.LET_GO }
    check("only the two visits under the ring count", finished in 30..31)
}

private fun newView() {
    val at = vec(.0, .0, -2.0)
    fun side(degrees: Double) = sub(at, mv(rot(.0, degrees * PI / 180, .0), at))
    for ((near, beyond) in
        listOf(vec(.0, .0, -.39) to vec(.0, .0, -.41), side(14.0) to side(16.0))) {
        val ring = Glimpses()
        fun see(i: Int, eye: DoubleArray, found: Boolean = true): Aim {
            val picture = if (found) listOf(Spotted(at, .6, .0, .1 * i)) else emptyList()
            return ring.next(.1 * i, facing(eye, at), picture)
        }
        val attempt = (0..60).map { see(it, Move.NONE.p).state }
        val checking = attempt.indexOf(Aim.State.CHECKING)
        val released = attempt.indexOf(Aim.State.LET_GO)
        check(checking >= 0 && released - checking in 50..51)
        for (i in 61..125) {
            val still = see(i, near, i !in 70..95)
            check(
                "a dropped detection cannot start another try",
                still.at == null && still.pulls.isEmpty(),
            )
        }
        check(see(126, beyond, false).at == null)
        for (i in 127..135) {
            val retry = see(i, beyond)
            if (i == 128) check(retry.pulls.single().belief > .0)
            if (i == 135) check("a new view skips the long hold", retry.state == Aim.State.CHECKING)
        }
        for (i in 136..235) {
            val again = see(i, beyond)
            if (i >= 190) check(again.at == null && again.pulls.isEmpty())
        }
    }
}

private fun nearbyLooks() {
    val a = vec(.0, .25, -2.5)
    val b = vec(.15, .31, -3.1)
    val head = Move.NONE
    fun box(at: DoubleArray, i: Int, score: Double = .9, clear: Boolean = false) =
        Spotted(
            at,
            2.0,
            .0,
            .1 * i,
            if (clear) Move(head.r, at) else null,
            picture = i,
            score = score,
        )
    for (other in listOf(b, mul(a, 1.25))) {
        val ring = Glimpses()
        for (i in 0..10) {
            val pair = listOf(box(a, i), box(other, i, .45))
            val aim = ring.next(.1 * i, head, if (i % 2 == 0) pair else pair.reversed())
            if (i >= 2) check("two detections have independent votes", aim.pulls.size == 2)
            if (i == 10) check(aim.at === a)
        }
        for (i in 11..60) ring.next(.1 * i, head, listOf(box(a, i), box(other, i, .45)))
        for (i in 61..74) {
            val aim = ring.next(.1 * i, head, listOf(box(other, i, clear = true)))
            if (i == 74)
                check(
                    "a refusal must not hide a neighbour",
                    aim.at === other && aim.state == Aim.State.ACCEPTED,
                )
        }
    }
    val guide = Guide(null)
    fun observe(i: Int, places: List<Spotted>) =
        guide.next(i * .1, head, Progress(Live.Phase.LOOKING, places, emptyList(), false))
    for (i in 0..10) observe(i, listOf(box(a, i, clear = true)))
    val cue = observe(11, listOf(box(b, 11, clear = true), box(a, 11, clear = true)))
    check(
        "the new station cannot borrow the other's progress",
        cue.targets.single { it.at.p === b }.part == .0 &&
            cue.targets.single { it.at.p === a }.part > .0,
    )
    val edited = guide.without(b)
    val left =
        edited.next(
            1.2,
            head,
            Progress(Live.Phase.LOOKING, listOf(box(a, 12, clear = true)), emptyList(), false),
        )
    check("the original progress survives removal", left.targets.single().part > .0)
}

private fun nearbyGrouping() {
    val a = vec(.0, .0, -2.5)
    val b = vec(.0, .0, -3.1)
    val sightings = Sightings(Rig.design(ImageSize.PICO))
    fun frame(i: Int): List<Spot> {
        val pose = Pose(i * .25, Move.NONE.r, Move.NONE.p, DoubleArray(3), DoubleArray(3))
        return listOf(a, b).map {
            Spot(.9, pose.p, unit(it), norm(it), Sight(i, pose, emptyList(), .9), emptyList())
        }
    }
    sightings.take(frame(0).take(1))
    for (i in 1..9) {
        val both = frame(i)
        sightings.take(if (i % 2 == 0) both else both.reversed())
    }
    check(
        "a change of finder order must not mix the two depths",
        sightings.groups == 2 &&
            listOf(a, b).all { p -> sightings.spotted.any { norm(sub(it.at, p)) < .001 } },
    )
    val place = sightings.places.first()
    place.measured(Judge.Seen(.1, facing(a, Move.NONE.p), Shape("box", DoubleArray(0))))
    sightings.take(emptyList())
    val preview = sightings.preview(frame(10).reversed(), 2.5)
    check(
        "one known outline cannot consume both detections",
        preview.size == 2 && preview.single { it.body == null }.at.contentEquals(b),
    )
    place.forgetLens()
    place.vague = 3
    sightings.take(emptyList())
    val accepted = sightings.preview(frame(11), 2.75)
    check("one rejection cannot hide its neighbour", accepted.single().at.contentEquals(b))
    val alone = frame(12).last()
    sightings.take(listOf(alone))
    check("a proven neighbour keeps its own range", alone in sightings.places.last().spots)

    // After a turn the finder can leave two fragments of one object. Until a picture shows
    // both at once, a noisy range must not beat the nearer direction.
    val fragments = Sightings(Rig.design(ImageSize.PICO))
    val near = frame(0).first()
    val far = Spot(.9, near.o, unit(vec(.018, .0, -1.0)), 5.0, frame(1).first().sight, emptyList())
    val next = Spot(.9, near.o, near.r, 5.0, frame(2).first().sight, emptyList())
    fragments.places += Place(near)
    fragments.places += Place(far)
    fragments.take(listOf(next))
    check("an unconfirmed fragment stole a sight", next in fragments.places.first().spots)
}

private fun nearbyRemoval() {
    // The two outlines occur in the same frames, less than three degrees apart.
    val pair = listOf(vec(.0, .25, -2.5), vec(.15, .31, -3.1))
    val third = vec(-1.3, .1, 1.6)
    val live = sweep(listOf(third), 1.6, pair + listOf(third))
    val sight = live.sight
    val patch = Patch(700, 500, 224, 232, ByteArray(224 * 232 * 3))
    repeat(12) { i ->
        val eye = vec(.03 * (i % 3 - 1), .0, .0)
        val pose = Pose(4 + .4 * i, Move.NONE.r, eye, DoubleArray(3), DoubleArray(3))
        sight.take(
            pair.map {
                val v = sub(it, eye)
                Spot(
                    .9,
                    eye,
                    unit(v),
                    norm(v),
                    Sight(12 + i, pose, listOf(patch, patch), .9),
                    emptyList(),
                )
            }
        )
    }
    check(sight.groups == 3 && live.settle() && live.seen.all { it >= Guide.PICTURES }) {
        "expected three solved stations, got ${live.seen}"
    }
    for (k in pair.indices) {
        val removed = checkNotNull(live.place(k))
        val edited = sight.without(removed, Move.NONE.p)
        edited.remeasure()
        check("only the selected station should be removed", edited.groups == 2) {
            "${edited.groups} left"
        }
        check(edited.spotted.any { norm(sub(it.at, pair[1 - k])) < .001 })
        val frame = sight.places.drop(1).map { it.spots.last() }
        check(
            "the other station can still receive pictures",
            edited.allowed(frame) == listOf(frame[1 - k]),
        )
        check(edited.excluded(frame).single().at === removed)
        check(edited.allowed(listOf(frame[k])).isEmpty())
        check(edited.allowed(listOf(frame[1 - k])).size == 1)
        // Finder depth alone can be off by the whole gap. The direction still distinguishes them.
        val original = frame[k]
        val noisy = Spot(.9, original.o, original.r, frame[1 - k].z, original.sight, emptyList())
        check(
            "a noisy range cannot reintroduce the removed station",
            edited.allowed(listOf(noisy)).isEmpty(),
        )
        val remaining = idealRoom(pair + listOf(third), 0, saved = edited)
        check(
            "two stations still fit",
            remaining.settle() && remaining.seen[k] == 0 && remaining.seen[1 - k] >= Guide.PICTURES,
        )
        val ring = Glimpses().without(removed, listOf(pair[1 - k]))
        for (i in 0..10) {
            val kept = Spotted(pair[1 - k], .6, .0, .1 * i)
            val aim = ring.next(.1 * i, Move.NONE, listOf(kept))
            if (i == 10) check("no retry delay on the neighbour", aim.at === kept.at)
        }
        edited.readmit(removed)
        check(edited.allowed(frame) == frame && edited.excluded(frame).isEmpty())
    }
}

/** On a hot headset the new readings took 11 s, and the real station had no outline meanwhile. */
private fun keptOutlines() {
    val points = listOf(vec(-1.3, .15, -1.7), vec(1.4, .2, -1.2), vec(-.9, .1, 1.6))
    val source = sweep(points, 1.6).sight
    val shape = Shape("test", DoubleArray(0))
    for (p in source.places) repeat(2) {
        p.clear++
        p.measured(Judge.Seen(.2, facing(p.at, Move.NONE.p), shape))
    }
    source.take(emptyList(), most = 0)
    check(source.spotted.count { it.body != null } == 3)
    val after = source.without(points[1], Move.NONE.p)
    check(
        "the other stations keep their outlines",
        after.spotted.size == 2 &&
            after.spotted.all { it.body != null && norm(sub(it.at, points[1])) > 1 },
    )
    check("and nothing is read again without a reason", !after.needsReview)
    check("the removal can still be undone", source.spotted.count { it.body != null } == 3)
}

internal fun removePlaces() {
    keptOutlines()
    nearbyGrouping()
    nearbyRemoval()
    val points =
        listOf(
            vec(-1.3, .15, -1.7),
            vec(1.4, .2, -1.2),
            vec(-.9, .1, 1.6),
            vec(.5, .4, 2.5),
            vec(-2.3, .3, -.1),
            vec(2.2, .15, .7),
        )
    val random = Random(381)
    for (n in listOf(1, 2, 3, 4, 6)) {
        val room = points.take(n)
        val original = sweep(room, 1.6)
        val source = original.sight
        val full = source.spotted
        check(full.size == n)
        if (n >= 2) check(original.settle()) { "original $n" }
        val result = original.result
        val before = source.places.flatMap { it.spots }
        for (index in room.indices.shuffled(random).take(3)) {
            val at = room[index]
            val after = source.without(at, Move.NONE.p)
            after.remeasure()
            val remaining = room.filterIndexed { i, _ -> i != index }
            val clean = idealRoom(room, 0)
            for (s in before) {
                if (s.sight.id / 12 == index) {
                    check(after.allowed(listOf(s)).isEmpty() && after.excluded(listOf(s)).size == 1)
                } else {
                    val t = s.sight
                    clean.sight.take(
                        listOf(
                            Spot(
                                s.score,
                                s.o,
                                s.r,
                                s.z,
                                Sight(t.id, t.pose, t.eyes, t.score),
                                s.rays,
                            )
                        )
                    )
                }
            }
            check(
                "same places without a list",
                after.groups == remaining.size &&
                    after.spotted.size == clean.spotted.size &&
                    after.spotted.zip(clean.spotted).all { (a, b) ->
                        a.at.contentEquals(b.at) && a.worth == b.worth
                    },
            )
            if (n >= 2) {
                val edited = idealRoom(room, 0, saved = after)
                check(edited.settle() == clean.settle())
                check(edited.seen == clean.seen && edited.seen[index] == 0)
                if (n > 2) {
                    val q =
                        checkNotNull(edited.result) {
                                "no result for $n minus $index, clean = ${clean.result != null}"
                            }
                            .q
                    check(
                        "same placement from retained pictures",
                        norm(sub(q, clean.result!!.q)) < 1e-8,
                    )
                } else check(edited.result == null)
            }
            check(
                "undo retains the very same observations and solution",
                original.result === result &&
                    source.spotted === full &&
                    source.places.flatMap { it.spots } == before,
            )
            after.readmit(at)
            check(after.allowed(before).size == before.size)
        }
    }
    val partial = idealRoom(points, 1).sight
    val t =
        Sight(
            12,
            Pose(5.0, Move.NONE.r, Move.NONE.p, DoubleArray(3), DoubleArray(3)),
            emptyList(),
            .9,
        )
    partial.take(listOf(Spot(.9, Move.NONE.p, unit(points[1]), norm(points[1]), t, emptyList())))
    check(partial.without(points[0], Move.NONE.p).places.single().spots.size == 1)
    check(partial.without(points[1], Move.NONE.p).places.single().spots.size == 10)
}

internal fun eyeIntent() {
    val h = Move.NONE
    val a = vec(-.4, .0, -2.0)
    val b = vec(.4, .0, -2.0)
    val empty = Gaze(vec(.0, 1.0, .0))
    val ring = Glimpses()
    fun choose(i: Int, gaze: Gaze?): Aim {
        val now = i * .1
        val options = listOf(Spotted(a, .1, .0, now), Spotted(b, .68, .0, now))
        return ring.next(now, h, options, gaze = gaze)
    }
    val find = (0..10).map { choose(it, empty) }
    check(find.first { it.at != null }.reason == Aim.Reason.FINDER)
    check(find.last().at === b && find.last().state == Aim.State.CHECKING)
    for (i in 11..12) check("a glance cannot steer", choose(i, Gaze(unit(a))).at === b)
    val corrected = (13..16).map { choose(it, Gaze(unit(a))) }
    val turned = corrected.first { it.at === a }
    check(turned.reason == Aim.Reason.EYES && corrected.last().state == Aim.State.CHECKING)
    val turn = Move(rot(.0, 1.0, .0), vec(2.0, .0, .0))
    check(
        turned.inStage(turn).reason == Aim.Reason.EYES &&
            angle(turned.inStage(turn).direction!!, mv(turn.r, unit(a))) < .01
    )
    val panel = Gaze.Panel(Move(h.r, mul(a, .5)), .2, .13)
    check("the card owns this ray", choose(17, Gaze(unit(a), panel)).state == Aim.State.READ)
    val free = Glimpses()
    for (i in 0..20) {
        val aim = free.next(i * .1, h, emptyList(), gaze = Gaze(unit(a)))
        check(
            "no finder box, no destination",
            aim.state == Aim.State.FREE && aim.at == null && aim.direction == null,
        )
    }
    val listed = Layout(listOf(Listed("", h.r, a), Listed("", h.r, vec(.0, .0, 10.0))))
    val other = Spotted(a, 3.0, .0, .0, Move(h.r, a))
    val box = Spotted(b, .1, .0, .0)
    val reduced = box.support(listOf(other), listed, emptyList())
    check("a stale listing cannot veto a look", reduced > 0 && reduced < box.score)
}

/** The card tells the user to step sideways. To read that must not take the station away. */
internal fun readingTheCard() {
    val h = Move.NONE
    val at = vec(.0, .3, -2.0)
    val hidden = vec(.0, -.5, -2.0)
    val panel = Gaze.Panel(Move(h.r, vec(.0, -.3, -1.2)), .3, .15)
    val station = Gaze(unit(at), panel)
    val card = Gaze(unit(vec(.0, -.3, -1.2)), panel)
    val guide = Guide(null)
    fun step(i: Int, gaze: Gaze, body: Boolean = true): Cue {
        val now = i * .1
        val seen =
            listOf(
                Spotted(at, 1.0, .0, now, if (body) Move(h.r, at) else null),
                // Another box behind the card must not attract the ring while somebody reads.
                Spotted(hidden, 1.2, .0, now),
            )
        val p = Progress(Live.Phase.LOOKING, seen, emptyList(), false)
        return guide.display(guide.next(now, h, p, emptyList(), gaze), h)
    }
    for (i in 0..12) step(i, station)
    check("the ring accepts the station", guide.aim.state == Aim.State.ACCEPTED)
    val before = step(13, station)
    check(before.step == Step.HOLD && before.targets.first().known)
    for (i in 14..40) {
        val cue = step(i, card)
        check(
            "the outline and the words stay while the user reads",
            guide.aim.state == Aim.State.ACCEPTED &&
                cue.step == before.step &&
                cue.targets.first().known &&
                norm(sub(cue.targets.first().at.p, at)) < 1e-9,
        ) {
            "$i: ${cue.step} ${guide.aim.state}"
        }
    }
    check(step(41, station).step == before.step && guide.aim.state == Aim.State.ACCEPTED)
    val open = Guide(null)
    val box = Progress(Live.Phase.LOOKING, listOf(Spotted(at, 1.0, .0, .0)), emptyList(), false)
    open.next(.0, h, box, emptyList(), card)
    check("a box that is not checked yet waits", open.aim.state == Aim.State.READ)
}

private fun voting() {
    val h = Move.NONE
    val at = List(4) { vec(-.3 + .2 * it, .25, -2.0) }
    fun boxes(i: Int) = at.mapIndexed { k, p -> Spotted(p, .6 - .05 * k, .0, i * .1) }
    val one = Glimpses()
    val several = Glimpses()
    for (i in 0..1) {
        one.next(.1 * i, h, boxes(i).take(1))
        several.next(.1 * i, h, boxes(i))
    }
    val empty = Gaze(vec(.0, 1.0, .0))
    val solo = one.next(.2, h, boxes(2).take(1), gaze = empty)
    val split = several.next(.2, h, boxes(2), gaze = empty)
    check(split.at == null && split.pulls.size == 3)
    check(
        split.pulls.all { it.belief in .0..1.0 } &&
            split.pulls.zipWithNext().all { (a, b) -> a.belief >= b.belief }
    )
    check(
        "a rival leaves finder evidence intact",
        solo.pulls.first().belief == split.pulls.first().belief,
    )
    val stage = Move(rot(.0, .7, .0), vec(.8, .1, .0))
    val moved = split.inStage(stage)
    check(
        moved.pulls.zip(split.pulls).all { (a, b) ->
            a.at.contentEquals(stage.at(b.at)) && a.belief == b.belief
        }
    )
    val repeat = one.next(.25, h, boxes(2).take(1), gaze = empty)
    check("one vote per picture", repeat.pulls.single().belief == solo.pulls.single().belief)
    val lost = one.next(.3, h, emptyList())
    check("a missing box no longer pulls", lost.pulls.isEmpty())
    val no =
        (4..65)
            .asSequence()
            .map { i -> one.next(.1 * i, h, boxes(i).take(1)) }
            .first { it.state == Aim.State.LET_GO }
    check(no.care > 0 && no.pulls.isEmpty())
    val careful = one.next(6.6, h, boxes(66).drop(1).take(1))
    val later = one.next(6.7, h, boxes(67).drop(1).take(1))
    check(later.care in .0..careful.care && careful.care < no.care)
    check(one.next(15.0, h, emptyList()).care == .0)
    val edge = mv(rot(.0, .26, .0), Aim.axis(h))
    val dim = Glimpses()
    for (i in 0..19) {
        val weak = Spotted(edge, .1, .0, i * .1)
        val aim = dim.next(i * .1, h, listOf(weak))
        if (i == 19)
            check("a dim station at the edge is not locked out", aim.state == Aim.State.CHECKING)
    }
}

/** Losing the eyes must preserve even an off-axis look, including its accumulated votes. */
private fun changeSource() {
    val head = Move.NONE
    val away = vec(.8, .2, -2.0)
    val front = vec(.0, .2, -2.0)
    for (at in listOf(front, away, vec(1.4, .2, -2.0))) {
        val g = Glimpses()
        val eye = Gaze(unit(at))
        fun tick(i: Int, gaze: Gaze?) =
            g.next(i * .1, head, listOf(Spotted(at, .45, .0, i * .1)), gaze = gaze)
        for (i in 0..4) tick(i, eye)
        val holding = tick(5, eye)
        check(holding.at === at)
        val lost = tick(6, null)
        check(lost.at === at)
        for (i in 7..15) check(tick(i, null).at === at)
        for (i in 16..21) check(tick(i, eye).at === at)
    }
    val g = Glimpses()
    for (i in 0..4) g.next(i * .1, head, listOf(Spotted(front, .5, .0, i * .1)))
    for (i in 5..10) {
        val a =
            g.next(i * .1, head, listOf(Spotted(front, .5, .0, i * .1)), gaze = Gaze(unit(front)))
        check("eyes can take over an unfinished head vote", a.at === front)
    }
}

private fun seek() {
    val ring = Glimpses()
    val at = vec(-.9, .0, -2.0)
    val away = Gaze(unit(vec(.9, .0, -2.0)))
    fun tick(i: Int) =
        ring.next(i * .1, Move.NONE, listOf(Spotted(at, .6, .0, i * .1)), gaze = away)
    check("in view but well outside the gaze", inView(Move.NONE, at))
    check(
        "the finder can bind a station on its own",
        (0..15).any {
            val aim = tick(it)
            aim.at === at && aim.state == Aim.State.CHECKING
        },
    )
}

private fun finishAndReject() {
    val a = vec(-.5, .2, -2.0)
    val b = vec(.5, .2, -2.0)
    val guide = Guide(null)
    val empty = Gaze(vec(.0, 1.0, .0))
    fun tick(i: Int, completed: Boolean = false): Aim {
        val t = i * .1
        val first =
            Spotted(
                a,
                if (completed) Guide.ALONE else .65,
                .5,
                t,
                if (completed) Move(Move.NONE.r, a) else null,
                full = completed,
            )
        val second = Spotted(b, .45, .0, t)
        val p = Progress(Live.Phase.LOOKING, listOf(first, second), emptyList(), false)
        guide.next(t, Move.NONE, p, emptyList(), empty)
        return guide.aim
    }
    for (i in 0..9) tick(i)
    check(tick(10).at === a)
    val other = tick(11, completed = true)
    check(
        "the next station has already earned its own votes",
        other.at === b && other.pulls.none { it.at === a },
    )
    val ring = Glimpses()
    for (i in 0..9) ring.next(i * .1, Move.NONE, listOf(Spotted(a, .6, .0, i * .1)))
    val no = ring.next(1.0, Move.NONE, emptyList(), rejected = listOf(a))
    check(no.state == Aim.State.LET_GO && no.reason == Aim.Reason.REFUSED)
    for (i in 11..70) {
        val aim =
            ring.next(
                i * .1,
                Move.NONE,
                listOf(Spotted(a, .6, .0, i * .1), Spotted(b, .5, .0, i * .1)),
                gaze = empty,
            )
        check(
            "a rejected object cannot return on score alone",
            aim.at !== a && aim.pulls.none { it.at === a },
        )
        if (i == 22) check(aim.at === b)
    }
}

private fun afterFit() {
    val guide = Guide(null)
    val sight = Sightings(Rig.design(ImageSize.PICO))
    val listed = vec(-.45, .2, -2.0)
    val extra = vec(.55, .2, -2.0)
    val known = Measured(Move(Move.NONE.r, listed), Guide.PICTURES, .5, last = .0)
    val fit = Progress(Live.Phase.ALIGNED, emptyList(), listOf(known), true)
    for (i in 0..15) {
        val t = i * .1
        val pose = Pose(t, Move.NONE.r, Move.NONE.p, DoubleArray(3), DoubleArray(3))
        val frame =
            listOf(listed, extra).map {
                Spot(.9, pose.p, unit(it), norm(it), Sight(i, pose, emptyList(), .9), emptyList())
            }
        val p = fit.refreshed(frame, t, sight)
        check(
            "the finder cannot add a station to the fit",
            p.stations.size == 1 && p.spotted.isEmpty(),
        )
        check(p.extraFinds.size == 1 && norm(sub(p.extraFinds.single().at, extra)) < .001)
        guide.next(t, Move.NONE, p)
        check(guide.aim.pulls.none { samePlace(pose.p, listed, it.at) })
    }
    check(
        "the fit cannot hide an unmatched detection",
        guide.aim.state == Aim.State.CHECKING && norm(sub(guide.aim.at!!, extra)) < .001,
    )
}

private fun directChoice() {
    val weak = vec(-.42, .1, -2.0)
    val lamp = vec(.42, .1, -2.0)
    val empty = Gaze(vec(.0, 1.0, .0))
    val glance = Gaze(unit(weak))
    fun box(p: DoubleArray, t: Double) = Spotted(p, if (p === lamp) .68 else .10, .0, t)
    val ring = Glimpses()
    fun tick(i: Int, gaze: Gaze): Aim {
        val t = i * .1
        return ring.next(t, Move.NONE, listOf(box(lamp, t), box(weak, t)), gaze = gaze)
    }
    for (i in 0..1) tick(i, empty)
    check(tick(2, glance).state == Aim.State.FREE)
    val travel = tick(3, glance)
    check(
        "the finder chose its own destination",
        travel.at === lamp && travel.state == Aim.State.HOLDING,
    )
    val turn = tick(4, glance)
    check(
        "a resting eye can redirect a moving ring",
        turn.at === weak && turn.reason == Aim.Reason.EYES,
    )
    val lone = Glimpses()
    val stare = Gaze(unit(lamp))
    val views =
        (0..90).map { i -> lone.next(i * .1, Move.NONE, listOf(box(lamp, i * .1)), gaze = stare) }
    check(
        "attention cannot supply an outline",
        views.none { it.state == Aim.State.ACCEPTED } &&
            views.count { it.state == Aim.State.LET_GO } == 1 &&
            views.last().at == null,
    )
}

/** A finder check may continue behind the Finish bar until the wearer joins it. */
private fun quietFinish() {
    val at = vec(.85, .25, -2.0)
    val away = Gaze(vec(.0, 1.0, .0))
    val pair =
        listOf(-1.5, 1.5).map { x ->
            val p = vec(x, .0, 1.0)
            Spotted(p, 7.0, .4, .0, Move(Move.NONE.r, p))
        }
    fun visit(count: Int, eyes: Boolean, clear: Boolean = false) {
        val guide = Guide(null)
        val saved = pair.take(count)
        fun tick(i: Int, head: Move, gaze: Gaze?, outlined: Boolean = false): Cue {
            val t = i * .1
            val box =
                if (outlined) Spotted(at, 2.0, .0, t, Move(Move.NONE.r, at))
                else Spotted(at, .65, .0, t, picture = i)
            val p = Progress(Live.Phase.LOOKING, saved + box, emptyList(), false)
            val cue = guide.next(t, head, p, emptyList(), gaze)
            if (count == 2 && i in 10..29) {
                check("a finder preview keeps the Finish step", cue.step == Step.MORE)
            }
            return guide.display(cue, head)
        }
        val idle = if (eyes) away else null
        // An old, incomplete sweep also used to turn the raw preview into HOLD.
        if (!eyes) tick(0, Move.NONE, null, outlined = true)
        var checks = 0
        for (i in 10..29) {
            val shown = tick(i, Move.NONE, idle)
            if (guide.aim.state != Aim.State.CHECKING) continue
            checks++
            if (count == 2) {
                check(
                    "a finder check leaves the Finish bar alone",
                    shown.canFinish && shown.step == Step.MORE && shown.targets.size == 2,
                )
            } else check("the second station still needs a prompt", shown.step == Step.HOLD)
        }
        check("the ring still checks the box", checks >= 8)
        val head = if (eyes || clear) Move.NONE else facing(Move.NONE.p, at)
        val gaze = if (eyes && !clear) Gaze(unit(at)) else idle
        val prompt = (30..34).map { tick(it, head, gaze, clear) }.last()
        check(prompt.step == Step.HOLD && prompt.canFinish == (count == 2))
        check(guide.aim.state == if (clear) Aim.State.ACCEPTED else Aim.State.CHECKING)
    }
    visit(2, eyes = true)
    visit(2, eyes = false)
    visit(2, eyes = true, clear = true)
    visit(1, eyes = true)
}

private fun acceptedGap() {
    val a = vec(-.48, .2, -2.0)
    val b = vec(.48, .2, -2.0)
    val away = Gaze(vec(.0, 1.0, .0))
    fun station(t: Double) = Spotted(a, 2.0, .0, t, Move(Move.NONE.r, a), score = .85)
    fun box(t: Double) = Spotted(b, .45, .0, t)
    fun accepted(): Glimpses {
        val ring = Glimpses()
        for (i in 0..10) {
            val t = i * .1
            val mark = ring.next(t, Move.NONE, listOf(station(t), box(t)), gaze = away)
            if (i == 10) check(mark.state == Aim.State.ACCEPTED && mark.at === a)
        }
        return ring
    }
    // Preview can repeat the last outline or omit it entirely while a new box stays visible.
    for (cached in listOf(false, true)) {
        val ring = accepted()
        for (i in 11..18) {
            val t = i * .1
            val other = if (cached) listOf(station(1.0), box(t)) else listOf(box(t))
            val mark = ring.next(t, Move.NONE, other, gaze = away)
            check(
                "a finder gap cannot steal a partial outline",
                mark.state == Aim.State.ACCEPTED && mark.at === a,
            )
        }
        check(
            "a stale outline has a deadline",
            ring.next(1.9, Move.NONE, listOf(box(1.9)), gaze = away).at === b,
        )
    }
    val resume = accepted()
    for (i in 11..15) check(resume.next(i * .1, Move.NONE, emptyList(), gaze = away).at === a)
    val back = resume.next(1.6, Move.NONE, listOf(station(1.6), box(1.6)), gaze = away)
    check(back.state == Aim.State.ACCEPTED && back.reason == Aim.Reason.NONE)
    for (eyes in listOf(true, false)) {
        val ring = accepted()
        val gaze = if (eyes) Gaze(unit(b)) else null
        val head = if (eyes) Move.NONE else facing(Move.NONE.p, b)
        val marks = (11..15).map { ring.next(it * .1, head, listOf(box(it * .1)), gaze = gaze) }
        check("a deliberate correction wins during the gap", marks.last().at === b)
    }
    val last = station(1.0)
    check(
        accepted().next(1.1, Move.NONE, listOf(last), completed = listOf(last)).reason ==
            Aim.Reason.DONE
    )
    check(
        accepted().next(1.1, Move.NONE, emptyList(), rejected = listOf(a)).state == Aim.State.LET_GO
    )
    check(accepted().next(1.1, head(Move.NONE.p, 1.5), emptyList()).at == null)
    check(
        accepted().without(a).next(1.1, Move.NONE, emptyList(), excluded = listOf(last)).at == null
    )
}
