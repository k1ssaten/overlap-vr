package io.github.haor.overlap

import android.content.Context
import android.os.Build
import android.util.Log
import io.github.haor.overlap.core.Find
import io.github.haor.overlap.core.Live
import io.github.haor.overlap.core.Obs
import io.github.haor.overlap.core.Pose
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * The last measurements as numbers: head poses and where the pictures showed the stations. The lens
 * of a headset that cannot finish is checked with them on a computer. No picture is ever in it, and
 * nothing leaves the headset by itself.
 */
internal class Trace(private val context: Context) {
    private val name = "$VISIT${System.currentTimeMillis()}.txt"
    private val rows = ArrayList<String>()

    /** What the finder saw in the left picture, px of the full picture. */
    fun add(id: Int, pose: Pose, finds: List<Find>) {
        val new =
            finds.map { f ->
                "F $id ${place(pose)} ${text(f.score.toDouble())} ${f.points.joinToString(" ") { text(it.toDouble()) }}"
            }
        synchronized(rows) {
            if (rows.size > 6000) rows.subList(0, 2000).clear()
            rows += new
        }
    }

    private class Record(
        val k: Int,
        val id: Int,
        val shape: Int,
        val pose: Pose,
        val obs: List<Obs>,
    )

    /** The outlines of an answer, and what else it takes to calculate it again. */
    private class Fit(live: Live, r: Live.Result) {
        val rig = live.rig
        val layout = live.layout
        val answer = r
        val records =
            r.used.mapIndexed { i, (k, s) ->
                Record(k, s.id, r.shape, s.pose, r.obs.subList(2 * i, 2 * i + 2))
            }
    }

    /**
     * Writes what there is so far, with the outlines of the answer when there is one. The system
     * can stop the app at any time, so do this also during a measurement.
     */
    fun save(live: Live?) {
        val now = synchronized(rows) { rows.toList() }
        if (now.isEmpty()) return
        // Queue only numbers. The solver can reuse the pictures or restart during a write.
        val fit = live?.result?.let { Fit(live, it) }
        writer.execute { write(now, fit) }
    }

    /** The answer from the kept pictures, after the cameras are closed. */
    fun saveLate(live: Live) {
        val fit = Fit(live, live.result ?: return)
        writer.execute {
            write(LATE + name.removePrefix(VISIT)) { it.fit(fit) }
        }
    }

    // Accessed only on the writer thread. A later restart can leave just finder points.
    private var lastFit: Fit? = null

    private fun write(rows: List<String>, fit: Fit?) {
        if (fit != null) lastFit = fit
        write(name) {
            for (r in rows) it.appendLine(r)
            val last = lastFit ?: return@write
            if (fit == null) it.appendLine("# Last fit before the restart. No current fit.")
            it.fit(last)
        }
    }

    private fun write(name: String, content: (Appendable) -> Unit) {
        val folder = context.getExternalFilesDir("numbers") ?: return
        try {
            val kind = name.substringBefore('-')
            folder
                .listFiles { f -> f.name != name && f.name.startsWith(kind) }
                ?.sortedBy(File::lastModified)
                ?.dropLast(KEEP - 1)
                ?.forEach { it.delete() }
            val new = File(folder, "new")
            new.bufferedWriter().use {
                it.appendLine(
                    "# ${BuildConfig.VERSION_NAME} ${Build.VERSION.INCREMENTAL} ${Build.DISPLAY}"
                )
                it.appendLine("# F picture, pose (s, m, turn w x y z, m/s, rad/s), score, points")
                it.appendLine("# L lens of the answer: 33 numbers, size bias, skew (s), see Rig")
                it.appendLine("# T station of the list, from the first one: place, turn w x y z")
                it.appendLine("# A cost, readings, left out, answer of the solver")
                it.appendLine("# R station picture shape, pose")
                it.appendLine("# O eye, points of the shape (m), seen at, across, spread (px)")
                content(it)
            }
            if (!new.renameTo(File(folder, name))) throw IOException("cannot rename")
        } catch (e: IOException) {
            Log.w(TAG, "numbers not saved", e)
        }
    }

    private fun Appendable.fit(f: Fit) {
        appendLine("L ${text(f.rig.n)} ${text(f.rig.sizeBias)} ${text(f.rig.skew)}")
        f.layout.stations.forEachIndexed { k, s -> appendLine("T $k ${text(s.p + wxyz(s.r))}") }
        val a = f.answer
        appendLine("A ${text(a.cost)} ${a.n} ${a.bad} ${text(a.q)}")
        for (r in f.records) {
            appendLine("R ${r.k} ${r.id} ${r.shape} ${place(r.pose)}")
            for (o in r.obs) appendLine(
                "O ${o.eye} ${text(o.y)} ; ${text(o.t)} ; ${text(o.n)} ; ${text(o.s)}"
            )
        }
    }

    private fun place(p: Pose) =
        "%.4f ".format(Locale.ROOT, p.t) + text(p.p + wxyz(p.r) + p.v + p.w)

    private fun text(v: DoubleArray) = v.joinToString(" ", transform = ::text)

    private fun text(v: Double) = "%.7g".format(Locale.ROOT, v)

    private companion object {
        const val KEEP = 10
        const val VISIT = "measure-"
        const val LATE = "late-"
        // All visits share one temporary file. Publish saves in request order.
        val writer =
            ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue()) { job ->
                Thread(job, "numbers").apply {
                    priority = Thread.MIN_PRIORITY
                    isDaemon = true
                }
            }
    }
}
