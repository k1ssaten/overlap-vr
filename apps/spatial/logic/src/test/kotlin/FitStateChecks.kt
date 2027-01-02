package io.github.haor.overlap

import io.github.haor.overlap.core.ImageSize
import io.github.haor.overlap.core.TrackedFit
import io.github.haor.overlap.core.Known
import io.github.haor.overlap.core.Leap
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Pause
import io.github.haor.overlap.core.Rig
import io.github.haor.overlap.core.Shape

internal val mounts = List(2) {
    Station("s$it", 2, Move(Move.NONE.r, doubleArrayOf(it * 3.0, 1.5, -2.0)), 10)
}

internal fun measuredRoom(): Survey {
    val fit = Found("home", mounts, list = mounts, at = 2.0)
    val known =
        Known(
            Rig.design(ImageSize.PICO),
            Shape("2.box", DoubleArray(0)),
            mounts.map { it.at },
            DoubleArray(2),
            .0,
        )
    return Survey(fit, known, .0, 1.5, List(2) { emptyList() })
}

internal fun fitStateChecks() {
    val room = measuredRoom()
    val k = TrackedFit(room.fit, room.known, 2.0, DoubleArray(3))
    val state = AnswerState()
    val places = state.fit
    places.keepPlaces(mounts, 1.0)
    places.install(room.fit, k, 2, measured = true, samePictures = true)
    val measured = state.view()
    check(measured.measurement.at == 1.0 && measured.usableFit === room.fit)
    places.worldChanged(null, true, false, null)
    places.worldChanged(null, true, false, null)
    check(state.view().usableFit == null && places.compared(Pause.Room.UNKNOWN) == null)
    check(places.checkingSleep && places.compared(Pause.Room.OTHER) == null)
    check(places.compared(Pause.Room.FOUND) == null && places.tracker == null)
    places.install(room.fit, k, 2, measured = true, samePictures = false)
    places.worldChanged(5.0, false, true, null)
    check(places.takeBefore(null) == null)
    check(places.takeBefore(Leap.Jump(Move.NONE, 4.9)) === k)
    check(places.takeBefore(Leap.Jump(Move.NONE, 4.9)) == null)
    repeat(17) { places.recordJump(Leap.Jump(Move.NONE, it.toDouble())) }
    check(places.changes.size == 16 && places.changes.first().by == null)
    check(places.changes.first().from == 1.0)
}
