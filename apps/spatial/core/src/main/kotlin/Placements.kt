package io.github.haor.overlap.core

import io.github.haor.overlap.core.Live.Way
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ln
import kotlin.math.max

private const val DEG = PI / 180

/** Match directions to the rigid list before reading the stereo outlines. */
internal class Placements(private val layout: Layout, shapes: List<Shape>) {
    /** Without the size of the station a clear look still gives a rough distance. */
    private val sized = shapes.distinctBy { it.generation }.size < 2

    private fun exact(p: Place) = sized && p.sharp

    /** Every way to lay the listed stations over the seen directions, best first. */
    private fun ways(memory: List<Place>): List<Way> {
        val all =
            memory.filter { it.worth > .6 && !it.strange }.sortedByDescending { it.worth }
        val m = all.filter { !it.wrong }.let { if (it.size < 2) all else it }.take(10)
        val out = ArrayList<Way>()
        for (a in m) for (b in m) {
            if (a === b) continue
            val got = norm(sub(b.best, a.best))
            for (i in 0 until layout.size) for (j in i + 1 until layout.size) {
                val want = norm(sub(layout.stations[j].p, layout.stations[i].p))
                val slack = if (exact(a) && exact(b)) .1 + .06 * want else .35 * want
                if (abs(got - want) > slack) continue
                var who = listOf(i to a, j to b)
                var x = lay(who) ?: continue
                // Use the pair to predict where the other stations belong.
                val more =
                    (0 until layout.size)
                        .filter { it != i && it != j }
                        .mapNotNull { k ->
                            val p = placeOf(x, k)
                            m.filter { it !== a && it !== b && stands(it, p) }
                                .minByOrNull { norm(sub(it.best, p)) }
                                ?.let { k to it }
                        }
                        .distinctBy { it.second }
                if (more.isNotEmpty()) {
                    who = who + more
                    x = lay(who) ?: continue
                }
                // A stale range may project onto the right spot from one side of the room.
                // Start again from the agreeing subset before ranking the station orders.
                if (who.size >= 3) {
                    val agreed =
                        who.filterNot { (k, p) ->
                            val sd = p.rangeSD ?: return@filterNot false
                            sd < Live.MAX_SD &&
                                norm(sub(checkNotNull(p.crossing).at, placeOf(x, k))) > .35
                        }
                    if (agreed.size < who.size) {
                        if (agreed.size != who.size - 1) continue
                        who = agreed
                        x = lay(who) ?: continue
                    }
                }
                val q = incline(start(x), who)
                val s = support(who, x, q)
                // A station that was hardly seen yet does not speak against the others.
                val firm = who.filter { s[it.first] > Live.FIRM }
                if (firm.size < 2) continue
                out +=
                    Way(
                        q,
                        s.sum(),
                        firm.minOf { s[it.first] },
                        firm.size,
                        firm.flatMap { (k, p) -> p.spots.map { k to it } },
                    )
            }
        }
        return out.sortedWith(compareBy({ -it.count }, { -it.support }))
    }

    /** x: turn of the PC's world, and the place of the first station. */
    private fun placeOf(x: DoubleArray, k: Int) =
        add(vec(x[1], x[2], x[3]), mv(rot(0.0, x[0], 0.0), layout.stations[k].p))

    private fun stands(it: Place, p: DoubleArray): Boolean {
        val o = it.spots.last().o
        val l = norm(sub(p, o))
        val z = norm(sub(it.best, o))
        return angle(sub(p, o), sub(it.best, o)) < 4 &&
            abs(ln(l / z)) < if (exact(it)) .08 + .02 * z else .4
    }

    /** Directions to within .6 deg; distances as good as they are known. */
    private fun misfits(
        who: List<Pair<Int, Place>>,
        x: DoubleArray,
        q: DoubleArray? = null,
    ): DoubleArray {
        val o = DoubleArray(4 * who.sumOf { it.second.spots.size })
        var n = 0
        for ((k, a) in who) {
            val p = if (q == null) placeOf(x, k) else stationPlace(q, layout, k)
            val best = a.best
            for (u in a.spots) {
                val v = sub(p, u.o)
                val l = norm(v)
                val c = cross(mul(v, 1 / l), u.r)
                for (h in 0..2) o[n++] = c[h] / (.6 * DEG)
                o[n++] =
                    if (exact(a)) norm(sub(best, u.o)).let { ln(l / it) / (.03 + .01 * it) }
                    else ln(l / u.z) / .25
            }
        }
        return o
    }

    /** The placement that fits these stations best; tilt comes later. */
    private fun lay(who: List<Pair<Int, Place>>): DoubleArray? {
        val (i, a) = who[0]
        val (j, b) = who[1]
        val want = sub(layout.stations[j].p, layout.stations[i].p)
        val got = sub(b.best, a.best)
        var x = doubleArrayOf(atan2(got[0], got[2]) - atan2(want[0], want[2]), 0.0, 0.0, 0.0)
        val turn = rot(0.0, x[0], 0.0)
        val mid =
            sub(
                mul(add(a.best, b.best), .5),
                mv(turn, mul(add(layout.stations[i].p, layout.stations[j].p), .5)),
            )
        for (l in 0..2) x[1 + l] = mid[l]
        val score = who.flatMap { w -> w.second.spots.map { it.score } }
        for (step in 0 until 8) {
            val e = misfits(who, x)
            val jac =
                Array(4) { h ->
                    val y = x.copyOf()
                    y[h] += 1e-4
                    val r = misfits(who, y)
                    DoubleArray(e.size) { (r[it] - e[it]) / 1e-4 }
                }
            val m = DoubleArray(16)
            val v = DoubleArray(4)
            for (n in e.indices) {
                val w = score[n / 4] / (1 + e[n] * e[n] / 4)
                for (h in 0..3) {
                    v[h] += w * jac[h][n] * e[n]
                    for (l in 0..3) m[h * 4 + l] += w * jac[h][n] * jac[l][n]
                }
            }
            for (h in 0..3) m[5 * h] += 1e-6
            val l = cholesky(m, 4) ?: return null
            x = sub(x, back(l, 4, v))
        }
        return x
    }

    /** For each station, the points of its pictures that fit. */
    private fun support(who: List<Pair<Int, Place>>, x: DoubleArray, q: DoubleArray): DoubleArray {
        val e = misfits(who, x, q)
        val s = DoubleArray(layout.size)
        var n = 0
        for ((k, a) in who) for (u in a.spots) {
            var c = 1.0
            repeat(4) {
                c += e[n] * e[n]
                n++
            }
            s[k] += max(0.0, u.score - .3) / c
        }
        return s
    }

    // A level start can miss the outline even in the four-view sample. A triangle
    // supplies a starting tilt without borrowing the turns fitted for another order.
    private fun incline(q: DoubleArray, who: List<Pair<Int, Place>>): DoubleArray {
        if (who.size < 3) return q
        val visible = who.map { it.first }
        val predicted = visible.map { Move(Move.NONE.r, stationPlace(q, layout, it)) }
        val measured =
            who.mapIndexed { i, (_, p) ->
                val sd = p.rangeSD ?: return q
                val at = checkNotNull(p.crossing).at
                if (sd >= Live.MAX_SD || norm(sub(at, predicted[i].p)) >= 6 * Live.MAX_SD) return q
                Move(Move.NONE.r, at)
            }
        val change = settle(predicted, measured, arm = .0)
        if (
            predicted.indices.any {
                norm(sub(change.at(predicted[it].p), measured[it].p)) > 3 * Live.MAX_SD
            }
        )
            return q
        val turn = turnOf(change.r)
        if (norm(turn) > 3.4 * DEG) return q
        // First-order increments suffice for the initial crop. The fit uses the full rotation.
        return q.copyOf().also {
            it[0] += turn[1]
            it[1] = turn[0]
            it[2] = turn[2]
            change.at(stationPlace(q, layout, 0)).copyInto(it, 3)
        }
    }

    private fun start(x: DoubleArray) =
        DoubleArray(size(layout)).also {
            it[0] = x[0]
            it[3] = x[1]
            it[4] = x[2]
            it[5] = x[3]
        }

    fun same(a: DoubleArray, b: DoubleArray) =
        layout.stations.indices.all { k ->
            norm(sub(stationPlace(a, layout, k), stationPlace(b, layout, k))) < .35
        }

    /** Only the places we saw can tell two orders apart. A hidden station can move. */
    fun alike(a: DoubleArray, b: DoubleArray, seen: Iterable<Int>): Boolean {
        val r = List(layout.size) { stationPlace(b, layout, it) }
        return seen.all { k ->
            val p = stationPlace(a, layout, k)
            r.any { norm(sub(p, it)) < .35 }
        }
    }

    /** The placements that are worth a closer look, the best first. */
    fun candidates(memory: List<Place>): List<Way> {
        val out = ArrayList<Way>()
        for (w in ways(memory)) if (out.none { same(it.q, w.q) }) out += w
        // One that leaves out a station that others explain is wrong.
        val count = out.firstOrNull()?.count ?: return out
        val full = out.takeWhile { it.count == count }
        val top = full.maxOf { it.least }
        // In a square room, half of the ways have the stations look aside. They must not push out
        // one that is as good as the best.
        val best = full.filter { it.least > .5 * top }.sortedBy(::aside).take(6)
        // A few millimetres of error in the list can put the same faint spot on opposite
        // sides of FIRM after a half turn. Only the stereo fit can decide between orders
        // of the same places. Give each such order the same pictures, even past the cut.
        val other =
            out.filterNot { it in best }.mapNotNull { w ->
                best.firstNotNullOfOrNull { orderOf(it, w) }
            }
        return best + other
    }

    private fun orderOf(best: Way, other: Way): Way? {
        val places = List(layout.size) { stationPlace(other.q, layout, it) }
        val order =
            best.sights.map { it.first }.distinct().associateWith { k ->
                val p = stationPlace(best.q, layout, k)
                places.indices.singleOrNull { norm(sub(p, places[it])) < 2 * Live.MAX_SD }
                    ?: return null
            }
        if (order.values.distinct().size != order.size) return null
        return Way(
            other.q,
            best.support,
            best.least,
            best.count,
            best.sights.map { (k, spot) -> order.getValue(k) to spot },
        )
    }

    /** Whether the stations of this way, seen from above, look past where they were seen from. */
    private fun aside(w: Way) =
        w.sights
            .map { (k, s) ->
                val to = sub(s.o, stationPlace(w.q, layout, k))
                val front = mv(stationTurn(w.q, layout, k), vec(0.0, 0.0, -1.0))
                abs(wrapDegrees((atan2(to[0], to[2]) - atan2(front[0], front[2])) / DEG))
            }
            .average() > 70
}
