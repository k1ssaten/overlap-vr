package io.github.haor.overlap.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Batch the expensive crop and network work. The cache belongs to the original sight. */
internal class Outlines(
    private val layout: Layout,
    private val shapes: List<Shape>,
    private val net: Net,
    private val trust: Double,
    private val sight: Sightings,
    private val overlap: Boolean = false,
) {
    // Keep the chosen centres through the updates, split fits and housing check of one order.
    var fittedCentres = emptySet<Int>()

    // The list is rigid, but an individual centre can miss the actual outline by several
    // centimetres. After ranking, centre the crops on independent rays where available.
    // The solver still fits the original list and must explain all the measured outlines.
    fun cropPoses(q: DoubleArray, views: List<Wish>, renew: Boolean): Map<Int, DoubleArray> {
        if (layout.size < 3 || renew && views.size < 3 * Live.MIN_VIEWS) return emptyMap()
        val rays = sight.witnesses.filter { it.rangeSD != null && it.rangeSD < Live.MAX_SD }
        if (rays.size < 3) return emptyMap()
        val matched = HashSet<Witness>()
        val crops = HashMap<Int, DoubleArray>()
        for (k in views.map { it.k }.distinct()) {
            val p = stationPlace(q, layout, k)
            val ray = rays.singleOrNull { norm(sub(it.at, p)) < 4 * Live.MAX_SD } ?: continue
            if (!matched.add(ray)) return emptyMap()
            crops[k] = q.copyOf().also { for (j in 0..2) it[3 + j] += ray.at[j] - p[j] }
        }
        if (crops.size < 3) return emptyMap()
        crops.keys.removeAll(fittedCentres)
        return crops
    }

    fun moved(a: DoubleArray, b: DoubleArray, k: Int): Boolean {
        val from = stationTurn(a, layout, k)
        val to = stationTurn(b, layout, k)
        val r = tv(from, vec(to[2], to[5], to[8]))
        val u = tv(from, vec(to[0], to[3], to[6]))
        return norm(sub(stationPlace(a, layout, k), stationPlace(b, layout, k))) > .0012 ||
            hypot(r[0], r[1]) > .006 ||
            abs(u[1]) > .006
    }

    /** One wish: station k in this picture, which has pose number f. */
    class Wish(val s: Sight, val f: Int, val k: Int)

    /**
     * The network's word on many stations in many pictures. An old word serves again while the
     * answer has hardly moved.
     */
    fun read(
        rig: Rig,
        all: List<Wish>,
        shape: Int,
        q: DoubleArray,
        d: DoubleArray?,
        renew: Boolean,
        most: Int = 999,
    ): List<List<Obs>?> {
        val crops = cropPoses(q, all, renew)
        val old =
            all.filter {
                    renew ||
                        it.s.readFor != it.k ||
                        it.s.readShape != shape ||
                        moved(it.s.readAt, crops[it.k] ?: q, it.k)
                }
                .sortedBy {
                    if (it.s.readFor == it.k && it.s.readShape == shape && it.s.read != null)
                        it.s.readNo
                    else -1
                }
                .let { l ->
                    val must =
                        l.count {
                            it.s.readFor != it.k || it.s.readShape != shape || it.s.read == null
                        }
                    l.take(max(must, most))
                }
        val begun = System.nanoTime()
        val ready = arrayOfNulls<Ready>(old.size)
        val paired = renew && old.size == all.size
        val maps = ArrayList<Array<FloatArray>>(old.size)
        var sent = 0
        var waited = 0L
        fun cut(i: Int): Ready? {
            val w = old[i]
            val crop = crops[w.k]
            return prepare(
                rig,
                layout,
                shapes[shape],
                w.s,
                w.f,
                w.k,
                crop ?: q,
                if (crop == null) d else null,
            )
        }
        fun ask(end: Int) {
            val inputs = (sent until end).mapNotNull { ready[it]?.x }
            sent = end
            if (inputs.isEmpty()) return
            val start = System.nanoTime()
            maps.addAll(net.all(inputs))
            waited += System.nanoTime() - start
        }
        if (overlap && old.size >= 4) {
            // A failed crop must not cause a one-station request. Try another station
            // first, but send only complete prefixes and keep the original order.
            val other = if (paired) old.indexOfFirst { it.k != old.first().k } else -1
            fun start(i: Int) = CompletableFuture.supplyAsync({ cut(i) }, workers)
            val probe = if (other >= 0) start(other) else null
            val tasks = Array(old.size) { i -> if (i == other) checkNotNull(probe) else start(i) }
            try {
                val send = !paired || probe?.join() != null && tasks[0].join() != null
                for (i in tasks.indices) {
                    ready[i] = tasks[i].join()
                    if (send && i < tasks.lastIndex && !tasks[i + 1].isDone) ask(i + 1)
                }
            } finally {
                CompletableFuture.allOf(*tasks).join()
            }
        } else cutTogether(old.size) { ready[it] = cut(it) }
        cutting += System.nanoTime() - begun - waited
        // With no cached views to add, a single station cannot give a placement.
        if (paired) {
            val first = ready.firstNotNullOfOrNull { it }?.k
            if (ready.none { it != null && it.k != first }) return List(all.size) { null }
        }
        ask(old.size)
        asking += waited
        var n = 0
        for ((i, w) in old.withIndex()) {
            w.s.read = ready[i]?.let { finish(it, maps[n++], trust) }
            w.s.readFor = w.k
            w.s.readShape = shape
            w.s.readAt = crops[w.k] ?: q
            w.s.readNo = ++reads
        }
        return all.map { w -> w.s.read?.obs?.map { it.of(w.f) } }
    }

    private fun cutTogether(size: Int, cut: (Int) -> Unit) {
        val next = AtomicInteger()
        fun cutPictures() {
            while (true) {
                val i = next.getAndIncrement()
                if (i >= size) return
                cut(i)
            }
        }
        if (size <= 1) cutPictures()
        else {
            val helpers = Array(min(2, size - 1)) { CompletableFuture.runAsync(::cutPictures, workers) }
            try {
                cutPictures()
            } finally {
                CompletableFuture.allOf(*helpers).join()
            }
        }
    }

    var reads = 0
        private set

    /** Time for the small pictures and for the network since the start, ns. */
    var cutting = 0L
        private set

    var asking = 0L
        private set

    companion object {
        // Two helpers plus the solver. Leave cores for tracking and the compositor.
        val workers: java.util.concurrent.Executor =
            ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, LinkedBlockingQueue()) { work ->
                    Thread(work, "picture worker").apply {
                        isDaemon = true
                        priority = Thread.NORM_PRIORITY - 1
                    }
                }
                .apply { allowCoreThreadTimeOut(true) }
    }
}
