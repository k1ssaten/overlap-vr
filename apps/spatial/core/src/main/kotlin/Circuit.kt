package io.github.haor.overlap.core

import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * The way past all places as it looks from above. It goes once around their middle, so no two of
 * its sides cross. If they stand nearly in one row, it goes from one end to the other and is not
 * [closed]. The PC app has the same rule in circuit.go, and circuits.txt there is the test of both.
 */
class Circuit(private val places: List<DoubleArray>) {
    val order: List<Int>
    val closed: Boolean
    /** The places that are neighbours on the way. */
    val sides: List<Pair<Int, Int>>

    init {
        val n = places.size
        fun flat(a: DoubleArray, b: DoubleArray) = hypot(a[0] - b[0], a[2] - b[2])
        var from = places.firstOrNull() ?: vec(.0, .0, .0)
        var to = from
        var long = .0
        var middle = vec(.0, .0, .0)
        for ((i, a) in places.withIndex()) {
            middle = add(middle, a, 1.0 / n)
            for (b in places.subList(0, i)) {
                val d = flat(a, b)
                if (d <= long) continue
                from = b
                to = a
                long = d
            }
        }
        val x = to[0] - from[0]
        val z = to[2] - from[2]
        var low = .0
        var high = .0
        for (p in places) {
            val beside = (p[0] - from[0]) * z - (p[2] - from[2]) * x
            low = min(low, beside)
            high = max(high, beside)
        }
        closed = n > 2 && high - low > IN_ROW * long * long
        order =
            if (n < 3) places.indices.toList()
            else if (closed) {
                val round =
                    places.indices.sortedWith(
                        compareBy(
                            { atan2(places[it][2] - middle[2], places[it][0] - middle[0]) },
                            { flat(places[it], middle) },
                        )
                    )
                // The same way always gets the same order.
                val first = round.indexOf(0)
                val rest = round.drop(first + 1) + round.take(first)
                listOf(0) + if (rest.first() > rest.last()) rest.reversed() else rest
            } else {
                val row =
                    places.indices.sortedBy {
                        (places[it][0] - from[0]) * x + (places[it][2] - from[2]) * z
                    }
                if (row.first() > row.last()) row.reversed() else row
            }
        sides = order.zipWithNext() + if (closed) listOf(order.last() to order[0]) else emptyList()
    }

    /**
     * How far light goes on [sides] until it is at each place. It leaves the places that [starts]
     * names to both sides. Where it never comes, it is there from the beginning.
     */
    fun spread(sides: List<Pair<Int, Int>> = this.sides, starts: (Int) -> Boolean): DoubleArray {
        val far = DoubleArray(places.size) { if (starts(it)) .0 else NEVER }
        repeat(sides.size) {
            for ((a, b) in sides) {
                val long = norm(sub(places[b], places[a]))
                far[a] = min(far[a], far[b] + long)
                far[b] = min(far[b], far[a] + long)
            }
        }
        for (i in far.indices) if (far[i] >= NEVER) far[i] = .0
        return far
    }

    /** The farthest point of [sides] after [spread]. There the light from both ends meets. */
    fun end(far: DoubleArray, sides: List<Pair<Int, Int>> = this.sides) =
        sides.maxOfOrNull { (a, b) -> (far[a] + far[b] + norm(sub(places[b], places[a]))) / 2 }
            ?: .0

    private companion object {
        /**
         * How wide a group of places can be for its length and still count as one row. The way back
         * would lie on the way there.
         */
        const val IN_ROW = .15
        const val NEVER = 1e9
    }
}
