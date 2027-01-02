package io.github.haor.overlap

import io.github.haor.overlap.core.CameraRest
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Wake
import io.github.haor.overlap.core.facing
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.sub

// T7. The display is on from launch. A brief fix while the room is still dark
// must not let the very first frame through as soon as the lights come on.
private fun darkStart() {
    val wake = Wake(CameraRest(display = 2.5, poses = 1.0))
    for (tick in 0..60) {
        val now = tick * .25
        wake.look(now, true, .0)
        if (now == 11.5 || now >= 14.0) wake.pose(now)
        if (now == 11.0 || now == 13.75) check(wake.lost(now))
        if (now >= 14.0) check(!wake.lost(now))
        check(wake.mayOpen(now) == (now == 15.0)) { "first camera session at $now" }
    }
}

// A13. A mixed list cannot select one housing for both stations. A late
// correction must invalidate the old order without discarding the pictures.
private fun mixedList() {
    val mixed = points.mapIndexed { i, p -> Station("s$i", i + 1, facing(p, Move.NONE.p)) }
    val sight = pictures(Move.NONE)
    for (list in listOf(mixed, mixed.reversed())) {
        check(kindOf(list) == 0)
        val fit = checkNotNull(solve(sight, list))
        val answer = answerOf(list, fit)
        for (s in answer) {
            val station = mixed.single { it.id == s.id }
            check(s.kind == station.kind && s.seen > 0)
            check(norm(sub(s.at.p, station.at.p)) < .002)
        }
        val found = Found("room", answer, list = list, bodies = bodiesOf(fit), at = bootTime())
        val corrected = list.map { Station(it.id, 1, it.at) }
        check(!found.fits(corrected) && found.canRefit(corrected))
    }
}

fun main() {
    darkStart()
    mixedList()
}
