package io.github.haor.overlap

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.Window
import io.github.haor.overlap.core.Net
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One counter per stage. The solver's elapsed time includes waits for the precise network. */
internal class Timing {
    private var count = 0
    private var total = 0L
    private var longest = 0L

    inline fun <T> time(work: () -> T): T {
        val start = System.nanoTime()
        try {
            return work()
        } finally {
            add(System.nanoTime() - start)
        }
    }

    @Synchronized
    fun add(ns: Long) {
        count++
        total += ns
        longest = maxOf(longest, ns)
    }

    @Synchronized
    override fun toString() = "$count/${total / maxOf(1, count) / 1000}/${longest / 1000}"
}

private class Frames {
    private var count = 0
    private var late = 0
    private var longest = 0L

    @Synchronized
    fun add(ns: Long) {
        count++
        if (ns > 20_000_000) late++
        longest = maxOf(longest, ns)
    }

    @Synchronized override fun toString() = "$late/$count/${longest / 1_000_000}"
}

/**
 * The minute covers the process. The end line covers the whole measurement, even on cancellation.
 */
internal class Cost private constructor(private val kind: String) : AutoCloseable {
    private val start = SystemClock.elapsedRealtime()
    private val cpu = Process.getElapsedCpuTime()
    private val window = Frames()
    private val room = Frames()
    @Volatile private var missed = 0
    val camera = Timing()
    val copy = Timing()
    val finder = Timing()
    val crop = Timing()
    val precise = Timing()
    val solver = Timing()
    @Volatile var taken = 0
    @Volatile var repeat = 0
    @Volatile var cold = 0
    @Volatile var busy = 0
    @Volatile var used = 0
    @Volatile var copyErrors = 0
    @Volatile var findErrors = 0
    @Volatile var noPose = 0
    @Volatile var evicted = 0

    fun timed(net: Net) =
        object : Net {
            override fun run(left: FloatArray, right: FloatArray) =
                precise.time { net.run(left, right) }
        }

    override fun close() {
        active = null
        report("end", this)
    }

    private fun report(label: String, m: Cost?) {
        val wall = SystemClock.elapsedRealtime() - start
        val spent = Process.getElapsedCpuTime() - cpu
        // Only scalar counters cross into the PC log, which keeps 400 characters per line.
        val pictures =
            if (m == null) "idle"
            else
                with(m) {
                    val errors = copyErrors + findErrors
                    val dropped = taken - used
                    val pending = dropped - repeat - cold - busy - errors
                    "$kind pic=$taken/$used/$dropped dup=$repeat cold=$cold busy=$busy err=$errors " +
                        "left=$pending poseMiss=$noPose evict=$evicted " +
                        "us(n/avg/max) cam=$camera copy=$copy find=$finder crop=$crop net=$precise solve=$solver"
                }
        Hub.note(
            "cost $label ms=$wall cpu=$spent ${resources()} late/n/maxMs win=$window miss=$missed room=$room $pictures"
        )
    }

    companion object {
        private lateinit var app: Application
        @Volatile private var minute = Cost("minute")
        @Volatile private var active: Cost? = null

        fun begin(kind: String) = Cost(kind).also { active = it }

        fun gap(ns: Long) {
            minute.room.add(ns)
            active?.room?.add(ns)
        }

        fun start(application: Application) {
            app = application
            app.registerActivityLifecycleCallbacks(Windows())
            CoroutineScope(Dispatchers.IO).launch {
                while (true) {
                    delay(60_000)
                    val previous = minute
                    minute = Cost("minute")
                    previous.report("minute", active)
                }
            }
        }

        private fun resources(): String {
            var rss = "?"
            var threads = "?"
            try {
                File("/proc/self/status").forEachLine {
                    if (it.startsWith("VmRSS:"))
                        rss = it.substringAfter(':').trim().substringBefore(' ')
                    if (it.startsWith("Threads:")) threads = it.substringAfter(':').trim()
                }
            } catch (_: IOException) {
                // Some systems restrict procfs.
            } catch (_: SecurityException) {}
            val temp =
                try {
                    app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                        ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                        ?.takeUnless { it == Int.MIN_VALUE }
                } catch (_: RuntimeException) {
                    null
                }
            return "rssKB=$rss ${shared()} thr=$threads bat10C=${temp ?: "?"} heat=${heat() ?: "?"}"
        }

        fun heat(): Int? =
            try {
                app.getSystemService(PowerManager::class.java).currentThermalStatus
            } catch (_: RuntimeException) {
                null
            }

        /**
         * Shared memory that this process holds open: number and MB. The system counts it when
         * memory is short, but it is not in the resident size.
         */
        private fun shared() =
            Shared.held()?.let { (ash, dma, bytes) ->
                "shm=$ash dma=$dma shmMB=${bytes shr 20} freed=${Shared.freed}"
            } ?: "shm=?"

        private class Windows : Application.ActivityLifecycleCallbacks {
            private val handler = Handler(Looper.getMainLooper())
            private val listener =
                Window.OnFrameMetricsAvailableListener { _, metrics, missed ->
                    val ns = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
                    minute.window.add(ns)
                    minute.missed += missed
                    active?.let {
                        it.window.add(ns)
                        it.missed += missed
                    }
                }

            override fun onActivityStarted(activity: Activity) {
                if (activity is MainActivity)
                    activity.window.addOnFrameMetricsAvailableListener(listener, handler)
            }

            override fun onActivityStopped(activity: Activity) {
                if (activity is MainActivity)
                    activity.window.removeOnFrameMetricsAvailableListener(listener)
            }

            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit

            override fun onActivityResumed(activity: Activity) = Unit

            override fun onActivityPaused(activity: Activity) = Unit

            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit

            override fun onActivityDestroyed(activity: Activity) = Unit
        }
    }
}
