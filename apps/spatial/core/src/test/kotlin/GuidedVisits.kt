package io.github.haor.overlap.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/** Somebody who does what the guide says, in a room with two stations. Returns how long it took. */
private fun visit(seed: Int): Double {
    val rng = Random(seed)
    fun u(a: Double, b: Double) = a + (b - a) * rng.nextDouble()
    val places =
        listOf(
            vec(-u(1.2, 2.5), u(1.8, 2.6), -u(1.2, 2.5)),
            vec(u(1.2, 2.5), u(1.8, 2.6), u(1.2, 2.5)),
        )
    // The stations look into the room, but not exactly at its middle.
    val poses =
        places.map { Move(mm(facing(it, vec(0.0, 1.2, 0.0)).r, rot(0.0, u(-.4, .4), 0.0)), it) }
    val pc = Move(rot(0.0, u(-3.0, 3.0), 0.0), vec(5.0, -1.0, 2.0))
    val layout = Layout(poses.mapIndexed { k, m -> (pc * m).let { Listed("s$k", it.r, it.p) } })
    val guide = Guide(layout)
    var at = vec(u(-.5, .5), 1.6, u(-.5, .5))
    // Some cannot move to the side. They need more time, but they must get to the end as well.
    val moves = seed % 4 != 0 && seed % 5 != 0
    var sway = .0
    var yaw = u(-PI, PI)
    var pitch = 0.0
    val spots = Array(2) { ArrayList<DoubleArray>() }
    val last = DoubleArray(2)
    val width = DoubleArray(2)
    var steady = 0.0
    val steps = ArrayList<Step>()
    val parts = HashMap<Int, Double>()
    var t = 0.0
    while (t < 120) {
        t += .1
        val h = head(at, yaw, pitch)
        for (k in 0..1) if (inView(h, places[k]) && rng.nextDouble() < .6) {
            spots[k] += at.copyOf()
            last[k] = t
            width[k] = side(places[k], spots[k])
        }
        val known = spots.all { it.size >= 4 }
        // Now and then the answer needs a step to the side.
        val rests = seed % 4 != 0 || (0..1).any { width[it] > .25 }
        steady = if (known && rests && spots.all { it.size >= 6 }) steady + .1 else 0.0
        val seen = (0..1).filter { spots[it].isNotEmpty() }
        val cue =
            guide.next(
                t,
                h,
                Progress(
                    if (known) Live.Phase.ALIGNED else Live.Phase.LOOKING,
                    seen
                        .map {
                            Spotted(places[it], min(14, spots[it].size) * .5, width[it], last[it])
                        }
                        .sortedByDescending { it.worth },
                    if (known)
                        (0..1).map {
                            Measured(poses[it], min(14, spots[it].size), width[it], last = last[it])
                        }
                    else emptyList(),
                    steady > 1.5,
                ),
            )
        if (steps.lastOrNull() != cue.step) steps += cue.step
        for (x in cue.targets) {
            val k = if (norm(sub(x.at.p, places[0])) < .1) 0 else 1
            check("the line runs forward", x.part >= (parts[k] ?: 0.0) - 1e-9 || x.known) {
                "seed $seed: ${parts[k]} -> ${x.part}"
            }
            parts[k] = x.part
        }
        val goal = cue.targets.firstOrNull()?.at?.p
        fun face(p: DoubleArray) {
            val v = sub(p, at)
            val d = wrapDegrees((atan2(-v[0], -v[2]) - yaw) * 180 / PI) * PI / 180
            yaw += d.coerceIn(-.12, .12)
            pitch += (atan2(v[1], kotlin.math.hypot(v[0], v[2])) - pitch).coerceIn(-.1, .1)
        }
        when (cue.step) {
            Step.DONE -> {
                check(
                    "order",
                    steps.first() == Step.FIND &&
                        Step.HOLD in steps &&
                        (Step.WALK in steps) == (seed % 4 == 0) &&
                        steps.size <= 9,
                ) {
                    "seed $seed: $steps"
                }
                return t
            }
            Step.MORE -> error("there is a list")
            Step.RETRY -> error("a good visit ended without an answer: $seed $steps")
            Step.WALK -> {
                val g = cue.walk!!
                check("the walk stays in the room", max(abs(g[0]), abs(g[2])) < 2.0) {
                    "seed $seed ${g.toList()}"
                }
                at = add(at, sub(g, at), .08)
                goal?.let(::face)
            }
            Step.HOLD ->
                if (cue.way == Way.AHEAD) {
                    goal?.let(::face)
                    if (moves && goal != null) {
                        val v = unit(vec(at[2] - goal[2], .0, goal[0] - at[0]))
                        at = add(at, v, .15 * (sin(sway + .2) - sin(sway)))
                        sway += .2
                    }
                } else yaw += turnFor(cue.way)
            Step.FIND -> {
                yaw += .06
                pitch += (.25 - pitch) * .2
            }
            Step.OTHER -> {
                yaw += turnFor(cue.way)
                pitch += (.25 - pitch) * .2
            }
        }
    }
    check("the end is reached", false) { "seed $seed: $steps" }
    return t
}

private fun turnFor(w: Way) = if (w == Way.LEFT) .07 else -.07

/** A full bar can outlive a picture, or even the fit that filled it. */
private fun fullBars() {
    val a = Move(Move.NONE.r, vec(.0, .0, -2.0))
    val b = Move(Move.NONE.r, vec(.0, .0, 2.0))
    val layout = Layout(listOf(Listed("a", a.r, a.p), Listed("b", b.r, b.p)))
    val pair = listOf(a, b).map { Spotted(it.p, 6.0, .4, .0, it) }
    val noFit = Progress(Live.Phase.LOOKING, pair, emptyList(), false)
    val both = listOf(Measured(a, 12, .4), Measured(b, 12, .4))
    val moving = Progress(Live.Phase.ALIGNED, pair, both, false)
    val steady = Progress(Live.Phase.ALIGNED, pair, both, true)
    fun visit(start: Layout?, progress: (Int) -> Progress): Step {
        val guide = Guide(start)
        for (i in 0..600) {
            val cue = guide.next(.1 * i, Move.NONE, progress(i))
            check("both bars stay full", cue.targets.count { it.part >= 1 } == 2)
            if (cue.step in listOf(Step.DONE, Step.MORE, Step.RETRY)) return cue.step
        }
        error("the guide is still waiting with two full bars")
    }
    check("a list without a fit", visit(layout) { noFit } == Step.RETRY)
    check("an unstable fit", visit(layout) { moving } == Step.RETRY)
    // The preview can move ahead while the solver is working on the first complete pair.
    fun queued(now: Double, through: Double = -1.0) =
        Progress(
            Live.Phase.LOOKING,
            pair.take(1) + Spotted(b.p, 6.0, .4, now, b),
            emptyList(),
            false,
            surveyed = through < .0,
            unverified = through < .0,
            solvedThrough = through,
        )
    fun waiting() =
        Guide(layout).also {
            check(it.next(.0, Move.NONE, queued(.0)).targets.count { t -> t.part >= 1 } == 2)
        }
    val busy = waiting()
    check(busy.next(42.0, Move.NONE, queued(42.0)).step != Step.RETRY)
    check("the delayed fit can finish", busy.next(45.0, Move.NONE, steady).step == Step.DONE)
    val stalled = waiting().next(60.0, Move.NONE, queued(60.0))
    check("offer Resume if the solver stops", stalled.step == Step.RETRY && stalled.hint == Hint.FAR)
    val unsure = waiting()
    for (time in listOf(20.0, 40.0, 59.9))
        check(unsure.next(time, Move.NONE, queued(time, .0)).step != Step.RETRY)
    val bad = unsure.next(60.0, Move.NONE, queued(60.0, .0))
    check("a completed search can still fail", bad.step == Step.RETRY && bad.hint == Hint.UNSURE)
    fun confirming(n: Int, surveyed: Boolean = true) =
        Progress(Live.Phase.ALIGNED, pair, both, false, surveyed = surveyed, confirmations = n)
    val slow = Guide(layout)
    slow.next(.0, Move.NONE, moving)
    slow.next(38.0, Move.NONE, confirming(4, surveyed = false))
    check(slow.next(40.1, Move.NONE, confirming(4, surveyed = false)).step != Step.RETRY)
    check(slow.next(47.0, Move.NONE, steady).step == Step.DONE)
    val wavering = Guide(layout)
    for (i in 0 until 200)
        check(wavering.next(i * .1, Move.NONE, confirming(1 + i % 3)).step != Step.RETRY)
    val refused = wavering.next(20.0, Move.NONE, confirming(3))
    check(
        "repeated short runs cannot buy time",
        refused.step == Step.RETRY && refused.hint == Hint.UNSURE,
    )
    val frozen = Guide(layout)
    frozen.next(.0, Move.NONE, confirming(1))
    frozen.next(18.0, Move.NONE, confirming(4))
    check(
        "one fit cannot keep the camera open",
        frozen.next(41.0, Move.NONE, confirming(4)).step == Step.RETRY,
    )
    // A third station appears during the check, well before that batch finishes.
    val c = Move(Move.NONE.r, vec(2.0, .0, .0))
    val joined = Guide(Layout(layout.stations + Listed("c", c.r, c.p)))
    fun three(seen: Int, through: Double) =
        Progress(
            Live.Phase.ALIGNED,
            emptyList(),
            both + Measured(c, seen, .4, last = if (seen == 0) null else 1.0),
            false,
            surveyed = true,
            solvedThrough = through,
        )
    joined.next(.0, Move.NONE, three(0, .0))
    joined.next(1.0, Move.NONE, three(12, .5))
    val checked = three(12, 1.0)
    joined.next(20.5, Move.NONE, checked)
    check(
        "one more solve after a station joins",
        joined.next(21.1, Move.NONE, checked).step != Step.RETRY,
    )
    check(
        "a new failed solve ends that wait",
        joined.next(21.2, Move.NONE, three(12, 2.0)).step == Step.RETRY,
    )
    // A queued refit can last longer than the first solve. It cannot restart the wait.
    val hot = Guide(layout)
    for (i in 0..228) {
        val sample = if (i in 14..112) moving.duringRefit() else moving
        val cue = hot.next(i * .1, Move.NONE, sample)
        check(cue.step == Step.HOLD && cue.targets.all { it.part == 1.0 })
        check("one request through a slow solve", cue.hint == if (i < 25) Hint.NONE else Hint.STILL)
    }
    check(hot.next(23.0, Move.NONE, steady).step == Step.DONE)
    check(
        "changing the step cannot postpone the end",
        visit(layout) { if (it % 2 == 0) moving else noFit } == Step.RETRY,
    )
    check("the fit can recover", visit(layout) { if (it < 350) moving else steady } == Step.DONE)
    check(
        "a passing third place cannot hide two saved ones",
        visit(null) {
            val glimpse = Spotted(vec(.8, .0, -2.0), .8, .0, it * .1)
            Progress(Live.Phase.LOOKING, pair + glimpse, emptyList(), false)
        } == Step.MORE,
    )
    // A rejected picture can leave the first bar full with only nine current views.
    val guide = Guide(layout)
    fun show(i: Int, n: Int): Cue {
        val t = i * .1
        val eye = vec(min(i, 30) * .02 - .3, .0, .0)
        val stations = listOf(Measured(a, n, .4, last = t), both.last())
        return guide.next(
            t,
            Move(Move.NONE.r, eye),
            Progress(Live.Phase.ALIGNED, emptyList(), stations, i > 30),
        )
    }
    for (i in 0..30) show(i, min(i + 1, 10))
    val retry = (31..600).asSequence().map { show(it, 9) }.first { it.step != Step.HOLD }
    check(
        "let the user resume after losing a picture",
        retry.targets.all { it.part >= 1 } && retry.step == Step.RETRY && retry.hint == Hint.FAR,
    )
}

internal fun visits() {
    fullBars()
    for ((name, seeds) in
        (1..300).groupBy {
            if (it % 4 == 0) "with a step" else if (it % 5 == 0) "without moving" else "without"
        }) {
        val times = seeds.map(::visit).sorted()
        println(
            "guide, %s: %d visits, median %.0f s, longest %.0f s"
                .format(name, times.size, times[times.size / 2], times.last())
        )
    }
}
