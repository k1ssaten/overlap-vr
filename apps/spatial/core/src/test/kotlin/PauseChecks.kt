package io.github.haor.overlap.core

/** This app stands still from 10 s for [still]. The poses stop with it, or go on. */
private fun afterPause(
    still: Double,
    posesStop: Boolean,
    map: Triple<Boolean, Double, Double>? = null,
    dark: Boolean = false,
): Pair<Pause.Room, Double> {
    val wake = Wake(REST)
    val pause = Pause()
    var epoch = 0L
    var compareAt = Double.NaN
    val waiting = ArrayList<Double>()
    for (k in 0..2000) {
        val t = k * .01
        if (!posesStop || t !in 10.0..10 + still) waiting += t
        if (posesStop && compareAt.isNaN() && t > 10 + still) compareAt = t + .7
        if (t in 10.0..10 + still) continue
        // The work goes on before the reader has caught up with the poses that waited.
        if (k % 5 == 0) {
            wake.look(t, !dark || t < 9.9 || t > 10 + still + .1, 0.0)
            if (wake.epoch == epoch) pause.watched()
            else {
                if (!wake.paused(epoch)) return Pause.Room.OTHER to t
                val room = pause.room(t)
                if (room != Pause.Room.UNKNOWN) return room to t
                check("undecided, so no cameras", !wake.mayOpen(t)) { "$t" }
            }
            continue
        }
        waiting.forEach {
            val result =
                if (map != null && it >= compareAt) {
                    compareAt = Double.POSITIVE_INFINITY
                    Pause.Comparison(map.first, map.second, map.third)
                } else null
            pause.pose(it, map = result)
        }
        waiting.clear()
    }
    return Pause.Room.UNKNOWN to 20.0
}

internal fun pauses() {
    sleepingRoom()
    fun want(name: String, room: Pause.Room, by: Double, got: Pair<Pause.Room, Double>) =
        check(name, got.first == room && got.second < by) { "$got" }
    want("the poses went on", Pause.Room.WATCHED, 12.2, afterPause(2.0, false))
    val same = Triple(true, .0, .0)
    want("the map did not move", Pause.Room.FOUND, 13.0, afterPause(2.0, true, same))
    val moved = Triple(true, .2287, .083)
    want("the map moved", Pause.Room.OTHER, 13.0, afterPause(2.0, true, moved))
    val other = Triple(false, .0, .0)
    want("another map", Pause.Room.OTHER, 13.0, afterPause(2.0, true, other))
    want("nobody can tell", Pause.Room.OTHER, 14.8, afterPause(2.0, true))
    want("the display was off", Pause.Room.OTHER, 12.2, afterPause(2.0, false, dark = true))
}

/** Delayed reader rows and two interrupted returns can both resemble a still map. */
private fun sleepingRoom() {
    val still = Pause.Comparison(true, .0, .0)
    val other = Pause.Comparison(false, .0, .0)
    fun start() =
        Pause().apply {
            pose(.0)
            watched()
        }
    fun Pause.settle(t: Double, map: Pause.Comparison?, relocated: Boolean = false) {
        pose(t, relocated)
        repeat(6) { pose(t + (it + 1) * .1) }
        pose(t + .7, map = map)
    }
    val back = start()
    back.settle(9.97, still, relocated = true)
    check(back.afterSleep(10.7, .7) == Pause.Room.FOUND)
    check(back.afterSleep(10.7, .01) != Pause.Room.FOUND)
    check(back.afterSleep(11.1, 1.1) != Pause.Room.FOUND)
    check(!back.pose(10.6, map = still))
    back.pose(10.72, relocated = true)
    check(back.afterSleep(10.73, .73) != Pause.Room.FOUND)
    val successive = start()
    successive.settle(5.0, still)
    successive.settle(8.0, still)
    check(successive.afterSleep(8.71, .71) == Pause.Room.FOUND)
    for (bad in
        listOf(null, other, Pause.Comparison(true, .006, .0), Pause.Comparison(true, .0, .1))) {
        val p = start()
        p.settle(1.0, bad)
        p.settle(4.0, still)
        check("an earlier gap has no good comparison", p.afterSleep(4.71, .71) != Pause.Room.FOUND)
        p.watched()
        p.settle(8.0, still)
        check("a new placement can start over", p.afterSleep(8.71, .71) == Pause.Room.FOUND)
    }
    val restarted = start()
    restarted.disconnected()
    restarted.settle(3.0, still)
    check(restarted.afterSleep(3.71, .71) == Pause.Room.OTHER)
    val late = start()
    late.settle(12.0, still)
    check(late.afterSleep(12.71, 2.71) == Pause.Room.OTHER)
    val absent = start()
    absent.settle(10.0, null)
    check(absent.afterSleep(12.5, 2.5) == Pause.Room.OTHER)
}
