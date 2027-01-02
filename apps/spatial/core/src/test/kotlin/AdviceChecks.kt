package io.github.haor.overlap.core

import kotlin.math.min
import kotlin.math.sin

internal fun stalledVisit() {
    val a = Move(Move.NONE.r, vec(.0, .0, -2.0))
    val b = Move(Move.NONE.r, vec(.0, .0, 2.0))
    val layout = Layout(listOf(Listed("a", a.r, a.p), Listed("b", b.r, b.p)))
    // The precise outline can arrive after the user turned away. The finder still kept the
    // pictures, even when the guide has no visible ring. Update the guide at its normal 10 Hz.
    val offline = Guide(null)
    fun look(tick: Int): Cue {
        val time = tick / 10.0
        val n = min(tick / 40, 5)
        val views = if (n == 0) emptyList() else listOf(Spotted(b.p, n * .65, .4, n * 4.0 - 1, b))
        val p = Progress(Live.Phase.LOOKING, views, emptyList(), false, unverified = time >= 10)
        return offline.next(time, Move.NONE, p)
    }
    for (tick in 0..399) check(look(tick).step != Step.RETRY) { "ignored a new view at $tick" }
    val stopped = look(401)
    check(stopped.step == Step.RETRY && stopped.hint == Hint.FAR)
    val guide = Guide(layout)
    val known =
        Known(
            Rig(DoubleArray(33), 1.0, image = ImageSize.PICO),
            Shape("box", DoubleArray(0)),
            listOf(a, b),
            DoubleArray(2),
            .0,
            handSpread = .023,
        )
    fun visit(now: Double, n: Int, steady: Boolean = false, margin: Double = 99.0): Cue {
        val stations = listOf(Measured(a, n, .0, last = .0), Measured(b, 12, .0, last = .0))
        val seen = listOf(a, b).map { Spotted(it.p, 4.0, .0, .0, it) }
        return guide.next(
            now,
            Move.NONE,
            Progress(Live.Phase.ALIGNED, seen, stations, steady, margin = margin, known = known),
        )
    }
    visit(.0, 4)
    visit(17.0, 8)
    visit(36.9, 8)
    check("new views restart the wait", guide.advice == null)
    visit(37.0, 8)
    check(
        "identify the station that needs pictures",
        guide.advice?.station == 1 && guide.advice?.action == Advice.Action.CENTER,
    )
    visit(57.0, 8)
    check("waiting cannot excuse an unstable answer", guide.advice?.handSpread == null)
    visit(58.0, 8, true, .0)
    check("do not offer a doubtful order", guide.advice?.handSpread == null)
    val cue = visit(59.0, 8, true)
    check(
        "the fit can be offered but never accepted by time",
        cue.step != Step.DONE && guide.advice?.handSpread == .023,
    )
    guide.layout = layout
    check("forget advice for an old list", guide.advice == null)
}

/** What keeps the answer open decides what the user is asked to do. */
internal fun betterPlace() {
    val shape = Shape("box", DoubleArray(0))
    val narrow = listOf(vec(-.4, .5, -3.0), vec(.4, .5, -3.0)).map { Move(Move.NONE.r, it) }
    val far = listOf(vec(-1.6, .5, -4.0), vec(1.6, .5, -4.0)).map { Move(Move.NONE.r, it) }
    class Visit(val at: List<Move>) {
        val guide = Guide(Layout(at.mapIndexed { i, m -> Listed("$i", m.r, m.p) }))

        fun show(
            now: Double,
            x: Double = .0,
            z: Double = .0,
            up: Double = .0,
            sd: Double = .005,
            steady: Boolean = true,
            fit: Boolean = true,
            count: Int = 14,
            last: Double = .0,
            second: Double = last,
        ): Cue {
            val known =
                Known(
                    Rig(DoubleArray(33), 1.0, image = ImageSize.PICO),
                    shape,
                    at,
                    DoubleArray(2),
                    .0,
                    initialVariance = sd * sd,
                )
            val p =
                Progress(
                    if (fit) Live.Phase.ALIGNED else Live.Phase.LOOKING,
                    at.map { Spotted(it.p, 4.0, .0, now, it, shape) },
                    if (fit)
                        at.mapIndexed { i, m ->
                            Measured(m, count, .0, last = if (i == 0) last else second)
                        }
                    else emptyList(),
                    steady && fit,
                    known = known.takeIf { fit },
                )
            return guide.next(now, Move(rot(up, .0, .0), vec(x, .0, z)), p)
        }

        val action
            get() = guide.advice?.action
    }

    var v = Visit(narrow)
    v.show(.0, steady = false)
    check("go to the middle", v.action == Advice.Action.MIDDLE)
    check("an answer from a narrow angle waits", v.show(.1).step != Step.DONE)
    check("somebody who stays gets the answer", v.show(6.5).step == Step.DONE)
    v = Visit(narrow)
    v.show(.0, steady = false)
    v.show(5.0, z = -1.0)
    check("wait for somebody who walks", v.show(9.0, z = -1.4).step != Step.DONE)
    check("a little closer is not enough", v.action == Advice.Action.MIDDLE)
    v.show(10.0, z = -2.2)
    check("done at the better place", v.show(10.1, z = -2.2).step == Step.DONE)
    v = Visit(listOf(vec(-.1, .5, -2.0), vec(.1, .5, -4.0)).map { Move(Move.NONE.r, it) })
    v.show(.0, steady = false)
    check("two stations in one line are no narrow pair", v.action == null)

    v = Visit(far)
    v.show(.0, sd = .025, steady = false, count = Live.MIN_VIEWS - 1)
    check("too early to ask for a change of place", v.guide.checkingDistance && v.action == null)
    v.show(.1, sd = .025, steady = false, count = Live.MIN_VIEWS)
    check(
        "enough views for one instruction",
        !v.guide.checkingDistance && v.action == Advice.Action.NEAR,
    )
    v = Visit(far)
    v.show(.0, sd = .025, steady = false, count = Live.MIN_VIEWS - 1)
    v.show(.1, fit = false)
    check("no old distance check after losing the fit", !v.guide.checkingDistance)

    v = Visit(far)
    v.show(.0, sd = .025, steady = false)
    check("go closer when the answer is wide open", v.action == Advice.Action.NEAR)
    check(
        "one request at a time",
        (1..60).all { v.show(.1 * it, sd = .025, steady = false).step != Step.WALK },
    )
    for (i in 61..400) v.show(.1 * i, sd = .025, steady = false)
    check("a request that is not followed ends", v.action != Advice.Action.NEAR)
    v = Visit(far)
    v.show(.0, sd = .025, steady = false)
    check("pictures from the way are not enough", v.show(5.0, sd = .015).step != Step.DONE)
    check("a good answer ends the visit", v.show(5.1, sd = .010).step == Step.DONE)
    v = Visit(far)
    v.show(.0, sd = .025, steady = false)
    v.show(3.0, z = -1.0, sd = .025, steady = false)
    check("no answer from the way", v.show(4.0, z = -1.0, sd = .010).step != Step.DONE)
    check("the wait has an end", v.show(11.1, z = -1.0, sd = .010).step == Step.DONE)

    v = Visit(far)
    fun approach(t: Double, z: Double, last: Double = .0) =
        v.show(t, z = z, sd = .025, steady = false, last = last)
    fun atWall() = v.action == Advice.Action.NEAR && v.guide.advice?.atWall == true
    approach(.0, .0)
    approach(1.2, .0)
    check(
        "standing still at the old place is not arrival",
        v.action == Advice.Action.NEAR && !atWall(),
    )
    for (i in 1..18) approach(1.2 + .1 * i, -.05 * i)
    approach(3.7, -.9)
    check("let the user finish walking", v.action == Advice.Action.NEAR && !atWall())
    val collecting = approach(4.3, -.9)
    check("sweep after stopping at the wall", atWall())
    check("no early finish or step while collecting", collecting.step == Step.HOLD)
    v.show(4.6, x = .16, z = -.9, sd = .025, steady = false)
    check("a sideways movement is not another approach", atWall())
    v.show(11.4, z = -.9, sd = .025, steady = false, last = 11.4, second = .0)
    check("one updated station cannot send the user closer again", atWall())
    v.show(32.0, z = -.9, sd = .025, steady = false, last = 32.0, second = .0)
    check("a late picture is not a refusal", atWall())
    approach(32.1, -.9, 32.1)
    approach(32.2, -.9, 32.1)
    check("a new rough fit can ask again", v.action == Advice.Action.NEAR && !atWall())

    v = Visit(far)
    for (i in 0..60) v.show(
        .1 * i,
        x = .2 * sin(.2 * i),
        sd = .025,
        steady = false,
        count = min(14, 1 + i / 3),
        last = .1 * i,
    )
    val full = v.show(6.1, sd = .025, steady = false, count = 2)
    check("a sweep outlives its pictures", full.targets.all { it.part == 1.0 })
    v.show(6.2, z = -1.5, fit = false)
    check(
        "the sweeps begin anew with the solver",
        v.show(6.3, z = -1.5, steady = false, count = 2).targets.all { it.part < 1 },
    )

    v = Visit(far)
    for (i in 0..50) v.show(.1 * i, up = .8, fit = false)
    check("sit up", v.action == Advice.Action.SIT)
    v.show(5.1, sd = .025, steady = false)
    check("do not send somebody out of bed", v.action == null)
    val under = listOf(vec(-.8, 2.0, -.8), vec(.8, 2.0, -.8)).map { Move(Move.NONE.r, it) }
    v = Visit(under)
    for (i in 0..50) v.show(.1 * i, up = .8, fit = false)
    check("somebody who stands below a station need not sit up", v.action != Advice.Action.SIT)
}
