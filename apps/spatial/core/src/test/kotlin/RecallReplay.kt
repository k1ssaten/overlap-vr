package io.github.haor.overlap.core

import kotlin.math.sqrt

/**
 * Offline replay. Both visits start in the same recorded frame. Only B receives the artificial
 * change of world. The original coordinates are used for masking and scoring, never as a fit seed.
 */
class RecallReplay(private val known: Known, key: DoubleArray, net: Net) {
    class Frame(val id: Int, val pose: Pose, val finds: List<Find>, val cutter: () -> Cutter?)

    class Sample(
        val time: Double,
        val sinceVisible: Double,
        val ways: Int,
        val wrong: Boolean,
        val mm: Double,
        val bestMM: Double,
        val reportedMM: Double,
    )

    private val search = Recall(known)
    private val sight = Sightings(search.rig)
    private val judge = Judge(search.rig, listOf(known.shape), key, net)

    val withdrawn
        get() = search.conflict

    fun run(frames: Sequence<Frame>, change: Move, seconds: Double): List<Sample> {
        val samples = ArrayList<Sample>()
        val at = known.bodies.map { change.at(it.p) }
        var first = -1
        var start = Double.NaN
        var visible = Double.NaN
        var last = Double.NEGATIVE_INFINITY
        for (frame in frames) {
            val p = frame.pose
            if (norm(p.w) > .5 || p.t - last < .14 || frame.finds.isEmpty()) continue
            if (samples.isEmpty() && p.t - start >= seconds) break
            if (samples.isNotEmpty() && p.t - start < seconds) continue
            val pose =
                Pose(p.t, mm(change.r, p.r), change.at(p.p), mv(change.r, p.w), mv(change.r, p.v))
            if (samples.isNotEmpty() && !search.expected(pose)) continue
            val crop = frame.cutter() ?: continue
            val spots = sight.spots(frame.id, pose, frame.finds, crop)
            val matched =
                spots.filter { it.score >= .6 }.mapNotNull { s -> s.nearest(at)?.let { it to s } }
            if (first < 0) {
                first = matched.firstOrNull()?.first ?: continue
                start = p.t
            }
            val (id, spot) =
                matched.firstOrNull { (it.first == first) == samples.isEmpty() } ?: continue
            if (visible.isNaN()) visible = p.t
            last = p.t
            val answer = search.take(listOf(spot), judge, Double.NaN, false)
            if (withdrawn) break
            if (answer == null) continue
            val expected = if (samples.isEmpty()) listOf(first) else listOf(first, id)
            val keep = DriftTracker(search.placed(answer), p.t, pose.p)
            if (!answer.paired) keep.recalled(answer.best.stations.single())
            fun error(way: Recall.Way): Double {
                val square =
                    POINTS.map {
                        val x = add(p.p, it)
                        val d = sub(way.by.at(x), change.at(x))
                        dot(d, d)
                    }
                return 1000 * sqrt(square.average())
            }
            samples +=
                Sample(
                    p.t - start,
                    p.t - visible,
                    answer.ways.size,
                    answer.best.stations != expected,
                    error(answer.best),
                    answer.ways.minOf { error(it) },
                    1000 * keep.error(p.t, pose.p),
                )
            if (answer.paired) break
            visible = Double.NaN
        }
        return samples
    }

    companion object {
        private val POINTS =
            listOf(
                vec(.0, -.6, .0),
                vec(.5, -.4, .0),
                vec(-.5, -.4, .0),
                vec(.0, -.4, .5),
                vec(.0, -1.5, .0),
            )

        fun survey(table: Table, net: Net, frames: Sequence<Frame>): Known? {
            val rig = table.rig(ImageSize.PICO)
            val shapes = table.shapes(2)
            val live =
                Live(
                    rig,
                    table.layout(),
                    shapes,
                    net,
                    judge = Judge(rig, shapes, table.numbers("key"), net),
                )
            var good: Known? = null
            for (f in frames) {
                if (f.finds.isEmpty()) continue
                live.add(f.id, f.pose, f.finds, f.cutter() ?: continue)
                if (live.sound && live.seen.count { it >= Guide.PICTURES } >= 2) good = live.known()
            }
            // A recording may end before the last comparison of the two halves.
            return good ?: if (live.settle()) live.known() else null
        }
    }
}
