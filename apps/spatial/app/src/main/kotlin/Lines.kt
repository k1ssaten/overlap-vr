package io.github.haor.overlap

import io.github.haor.overlap.core.Circuit
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.add
import io.github.haor.overlap.core.dot
import io.github.haor.overlap.core.mv
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.vec
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The light that joins the stations: a line for two of them, and a way around the room for more. It
 * leaves the station that the user looks at to both sides and closes on the other side of the room.
 * When a station comes or goes, only the light beside it changes.
 */
internal class Lines(private val lights: Lights.Layer, private val recalling: Boolean) {
    private class Node(var at: DoubleArray) {
        /** Where it was when its neighbours were chosen. */
        var chosen = at
        var new = true
        /** How far the light has to go until it is here, m. */
        var far = .0
    }

    /** The light between two neighbours. */
    private class Side(val a: Node, val b: Node) {
        var points = IntArray(0)
        private var places = emptyArray<DoubleArray>()
        /** The light has passed these: they keep what they have. */
        var done = BooleanArray(0)
        /** When the light comes to each point: 0 where it starts, 1 where it ends. */
        var late = DoubleArray(0)
        /** A long way has a sharper front of light, so that no more points change at a time. */
        var front = 1.0
        var since = .0
        /** All points have what they need. */
        var rests = false

        fun long() = norm(sub(b.at, a.at))

        fun joins(x: Node, y: Node) = a === x && b === y || a === y && b === x

        fun part(i: Int) = i / (points.size - 1.0)

        /** The station at one end has moved. */
        fun moved() {
            places = emptyArray()
            done.fill(false)
            rests = false
        }

        /** thrown: from this eye, the light has a slight bow. So it looks thrown and not measured. */
        fun place(i: Int, thrown: DoubleArray? = null): DoubleArray {
            if (places.isEmpty()) {
                val way = sub(b.at, a.at)
                val long = norm(way)
                places =
                    Array(points.size) {
                        val at = add(a.at, way, (EDGE + (long - 2 * EDGE) * part(it)) / long)
                        if (thrown != null) at[1] += .02 * norm(sub(at, thrown)) * sin(PI * part(it))
                        at
                    }
            }
            return places[i]
        }
    }

    private val nodes = ArrayList<Node>()
    private val sides = ArrayList<Side>()
    /** The light goes another way now. */
    private val going = ArrayList<Side>()
    private val free = ArrayDeque((0 until POINTS).toList())
    private val found = ArrayList<DoubleArray>()
    /** Since when there is light. A short loss of the picture does not let it run again. */
    private var begun = Double.NaN
    /** Changes with the neighbours. */
    var woven = 0
        private set

    fun draw(p: Picture, seconds: Double, animate: Boolean) {
        if (!look(p)) begun = Double.NaN
        if (follow()) weave(p, seconds)
        // They are on before the light comes: to switch one costs more than all else for it.
        lights.ready =
            when {
                recalling -> POINTS
                p.targets.size > 2 -> USUAL
                p.targets.any { it.known } -> LINE
                else -> 0
            }
        val back = p.back
        for (side in sides) {
            if (back != null) run(side, p.head.p, if (animate) back else Back.TOLD)
            else if (!side.rests) shine(side, if (animate) seconds - side.since else ALL)
        }
        for (i in going.indices.reversed()) {
            val t = if (animate && nodes.isNotEmpty()) (seconds - going[i].since) / OPENS else 1.0
            if (t >= 1) free(going.removeAt(i)) else open(going[i], t)
        }
    }

    /** The other ends of the light at this station. */
    fun neighbours(at: DoubleArray): List<DoubleArray> {
        val here = nodes.firstOrNull { distance2(it.at, at) < SAME * SAME } ?: return emptyList()
        return sides.mapNotNull {
            if (it.a === here) it.b.at else if (it.b === here) it.a.at else null
        }
    }

    /** Collects the stations that the light joins now. False when it has no reason to be there. */
    private fun look(p: Picture): Boolean {
        found.clear()
        val back = p.back
        if (back != null) {
            if (back > Back.RUN) for (t in p.targets) found += t.at.p
        } else if (p.joined) {
            for (t in p.targets) if (t.known) found += t.at.p
        } else {
            // While the user measures one more station, the others stay joined.
            if (nodes.isEmpty() || p.targets.size <= nodes.size) return false
            for (n in nodes) {
                val t = p.targets.firstOrNull { it.known && distance2(it.at.p, n.at) < SAME * SAME }
                if (t != null) found += t.at.p
            }
            if (found.size < 2) return false
        }
        return true
    }

    /** Moves the nodes to the stations. True when the light may have to go another way. */
    private fun follow(): Boolean {
        if (found.size < 2) found.clear()
        var other = false
        for (i in nodes.indices.reversed()) {
            val n = nodes[i]
            val at = found.minByOrNull { distance2(it, n.at) }
            if (at == null || distance2(at, n.at) > SAME * SAME) {
                nodes.removeAt(i)
                other = true
                continue
            }
            found.remove(at)
            // Each new answer of the calculation is a little different.
            if (distance2(at, n.at) < STILL * STILL) continue
            n.at = at
            for (s in sides) if (s.a === n || s.b === n) s.moved()
            other = other || distance2(at, n.chosen) > MOVED * MOVED
        }
        for (at in found) nodes += Node(at)
        return other || found.isNotEmpty()
    }

    /** Finds the way past all nodes. The sides that it had before keep their light. */
    private fun weave(p: Picture, seconds: Double) {
        woven++
        val circuit = Circuit(nodes.map { it.at })
        fun Side.joins(way: Pair<Int, Int>) = joins(nodes[way.first], nodes[way.second])
        for (i in sides.indices.reversed()) if (circuit.sides.none { sides[i].joins(it) })
            going += sides.removeAt(i).also { it.since = seconds }
        if (nodes.isEmpty()) return
        val gaps = circuit.sides.filter { way -> sides.none { it.joins(way) } }
        val new = gaps.map { (a, b) -> Side(nodes[a], nodes[b]) }
        if (begun.isNaN()) begun = seconds
        val whole = nodes.all { it.new }
        val far =
            if (whole) {
                val first =
                    if (p.back != null) 0 else nodes.indices.maxBy { ahead(nodes[it], p.head) }
                circuit.spread { it == first }
            } else {
                // A new station sends light to its neighbours. Where one has gone, the light closes
                // the gap from both ends.
                val closes = nodes.none { it.new }
                circuit.spread(gaps) { closes || nodes[it].new }
            }
        for (i in nodes.indices) nodes[i].far = far[i]
        for (s in new) s.since = if (whole) begun else seconds
        share(new, if (p.back != null) THROWN else LINE, circuit.end(far, gaps))
        sides += new
        for (n in nodes) {
            n.new = false
            n.chosen = n.at
        }
    }

    /**
     * Divides the free points among new sides. line: how many are between two stations. end: the
     * longest way of the light, m.
     */
    private fun share(new: List<Side>, line: Int, end: Double) {
        val room = POINTS - sides.sumOf { it.points.size } - new.size
        val gap =
            maxOf(
                GAP,
                (new + sides).sumOf { it.long() } / USUAL,
                new.sumOf { it.long() } / max(1, room),
            )
        val counts =
            new.map {
                val long = it.long()
                if (long < SHORT) 0
                else if (nodes.size == 2) line else max(2, ((long - 2 * EDGE) / gap).toInt() + 1)
            }
        while (free.size < counts.sum() && going.isNotEmpty()) free(going.removeAt(0))
        for ((side, count) in new zip counts) {
            if (count > free.size) continue
            val long = side.long()
            side.points = IntArray(count) { free.removeFirst() }
            side.done = BooleanArray(count)
            side.front = min(1.0, LINE / counts.sum().toDouble())
            side.late =
                DoubleArray(count) {
                    val at = EDGE + (long - 2 * EDGE) * side.part(it)
                    late(min(side.a.far + at, side.b.far + long - at) - EDGE, end)
                }
        }
    }

    private fun shine(side: Side, t: Double) {
        val wide = .7 * side.front
        val narrow = .09 * side.front
        for (i in side.points.indices) {
            val s = side.late[i]
            val far = s - (t - 2.4) / 1.6
            // Most points wait for the light, or it has passed them.
            if (t <= s * 1.5) continue
            val passed = t > s * 1.5 + wide && abs(far) > 3.5 * narrow
            if (passed && side.done[i]) continue
            side.done[i] = passed
            val on = smooth(s * 1.5, s * 1.5 + wide, t)
            val pulse = if (passed) .0 else exp(-(far / narrow).let { it * it })
            val size = 3.0 * on * (1 + .45 * pulse)
            lights.aim(side.points[i], side.place(i), size, LIT + (1 - LIT) * pulse, true)
        }
        side.rests = t >= ALL
    }

    /** The known place comes back, see [Back]: the light has a bright head. */
    private fun run(side: Side, eye: DoubleArray, t: Double) {
        val head = smooth(Back.RUN, Back.OTHER + .1, t)
        val narrow = .07 * side.front
        for (i in side.points.indices) {
            val s = side.late[i]
            if (s > head || side.done[i]) continue
            val passed = head >= 1 || head - s > 3.5 * narrow
            side.done[i] = passed
            val near = if (passed) .0 else exp(-((s - head) / narrow).let { it * it })
            lights.aim(side.points[i], side.place(i, eye), 3.0 + 3.2 * near, .5 + .5 * near, true)
        }
    }

    /** It opens in the middle, and what is left goes back to both ends. */
    private fun open(side: Side, t: Double) {
        for (i in side.points.indices) if (abs(2 * side.part(i) - 1) <= t)
            lights.rest(side.points[i])
    }

    private fun free(side: Side) {
        for (i in side.points) {
            lights.rest(i)
            free += i
        }
    }

    companion object {
        /** So many points are there. */
        const val POINTS = 130
        /**
         * The blue light around a point. A little less would let some of them stop one step lower
         * until the light has passed again.
         */
        const val LIT = .41
        /** So many are between two stations, also while the known place comes back. */
        private const val LINE = 45
        private const val THROWN = 41
        /**
         * A way around the room has about this many, but no two closer to each other than [GAP].
         */
        private const val USUAL = 90
        /** All that follows is in m. */
        private const val GAP = .1
        /** The light ends before the middle of the station. */
        private const val EDGE = .14
        /** Two stations so close to each other need no light between them. */
        private const val SHORT = .4
        /** A station that has jumped farther is another one. */
        private const val SAME = .5
        /** So far it can move and keep its neighbours. */
        private const val MOVED = .3
        /** Nobody sees that the end of a line is so far off. */
        private const val STILL = .002
        /** All the light is there and rests, s. */
        private const val ALL = 4.5
        private const val OPENS = .5

        private fun ahead(n: Node, head: Move) =
            sub(n.at, head.p).let { dot(it, mv(head.r, vec(.0, .0, -1.0))) / norm(it) }

        private fun late(far: Double, end: Double) =
            (far / max(1e-6, end - 2 * EDGE)).coerceIn(.0, 1.0)

        /** The [late] of each station for the light that starts at the first one. */
        fun arrivals(stations: List<DoubleArray>): List<Double> {
            val circuit = Circuit(stations)
            val far = circuit.spread { it == 0 }
            return far.map { late(it - 2 * EDGE, circuit.end(far)) }
        }
    }
}
