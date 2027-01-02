package io.github.haor.overlap.core

internal fun conflictingList() {
    val centres =
        listOf(vec(-1.6, .1, -1.8), vec(1.2, -.2, -1.5), vec(.9, .15, 1.3), vec(-1.7, .25, .9))
    val measured = listOf(1, 3, 0, 2).map { mv(rot(.0, .7, .0), centres[it]) }
    check("same room in a different order", disputedStation(centres, measured) == null)
    for (k in centres.indices) {
        val moved = centres.mapIndexed { i, at -> if (i == k) add(at, vec(.6, .0, .4)) else at }
        check("the jump has to be in the listed order", disputedStation(moved, measured) == k) {
            "station $k"
        }
        check(
            "a missed station tells us nothing",
            disputedStation(moved, measured.dropLast(1)) == null,
        )
    }
    check(
        "a pair cannot identify a bad position",
        disputedStation(centres.take(2), measured.take(2)) == null,
    )
    val line = List(4) { vec(it.toDouble(), .0, .0) }
    check("collinear centres", disputedStation(line, line.take(3) + vec(3.8, .0, .0)) == null)
}
