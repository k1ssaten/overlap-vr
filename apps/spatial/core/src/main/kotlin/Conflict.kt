package io.github.haor.overlap.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

/** Check the independent centres even if the joint fit stopped at an earlier pair. */
fun Sightings.conflictingStation(layout: Layout): Int? {
    if (layout.size != 4) return null
    return disputedStation(layout.stations.map { it.p }, measuredCentres)
}

/**
 * A failed fit has no order. Only diagnose an isolated jump when every plausible triangle agrees.
 */
internal fun disputedStation(list: List<DoubleArray>, measured: List<DoubleArray>): Int? {
    if (list.size != 4 || measured.size != 4) return null
    val ids = list.indices.toList()
    var bad: Int? = null
    fun distance(a: DoubleArray, b: DoubleArray) = norm(sub(a, b))
    fun points(values: List<DoubleArray>) = values.map { Move(Move.NONE.r, it) }
    for (omit in ids) {
        val keep = ids - omit
        val from = keep.map { list[it] }
        val line = sub(from[1], from[0])
        if (norm(cross(line, sub(from[2], from[0]))) < .5 * norm(line)) continue
        for (a in ids) for (b in ids) for (c in ids) {
            if (a == b || a == c || b == c) continue
            val order = listOf(a, b, c)
            val to = order.map { measured[it] }
            fun miss(i: Int, j: Int) = abs(distance(from[i], from[j]) - distance(to[i], to[j]))
            if (miss(0, 1) > .10 || miss(1, 2) > .10 || miss(2, 0) > .10) continue
            // In a nearly rectangular room a second triangle can have similar side lengths.
            // Its plane would require a world tilt outside the normal acceptance range.
            val by = settle(points(from), points(to), arm = .0)
            if (
                by.r[4] < cos(2 * PI / 180) ||
                    from.indices.any { distance(by.at(from[it]), to[it]) > .10 }
            )
                continue
            val extra = measured[(ids - order).single()]
            val moved =
                from.indices.count {
                    abs(distance(list[omit], from[it]) - distance(extra, to[it])) > .25
                }
            if (moved < 2 || bad != null && bad != omit) return null
            bad = omit
        }
    }
    return bad
}
