package io.github.haor.overlap.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/** The pipeline ended but the model left its output untouched. Discard this session. */
class NoOutput : IllegalStateException("network did not run") {
    companion object {
        const val MARK = Float.NaN

        fun check(value: Float) {
            if (!value.isFinite()) throw NoOutput()
        }
    }
}

/** No processor remains for this network. Further requests must respect the rest times. */
class NoUnit(network: String) : IllegalStateException("the $network does not run here")

/** One owner for loading, using and releasing the networks. Only this thread receives the tools. */
class Networks<T>(
    private val now: () -> Double,
    private val awake: () -> Boolean,
    private val mayOpen: () -> Boolean,
    private val load: ((T, () -> Boolean) -> Unit) -> Unit,
    private val failed: (Throwable) -> Unit,
) {
    private class Job<T>(val work: (T) -> Unit) {
        val end = CompletableFuture<Unit>()
    }

    private val jobs = LinkedBlockingQueue<Job<T>>()
    private var running = false
    @Volatile private var wanted = 0.0

    private var preparation: ((T) -> Unit)? = null

    /** A window can ask for the finder while the worker is still fitting saved pictures. */
    @Synchronized
    fun warm(prepare: (T) -> Unit = {}) {
        preparation = prepare
        start()
    }

    private fun start() {
        wanted = now()
        if (!running) {
            running = true
            Thread(::live, "networks").start()
        }
    }

    /** After a silent run, work resumes on new tools. Keep progress outside the callback. */
    fun run(work: (T) -> Unit) {
        val job = Job(work)
        synchronized(this) {
            jobs.add(job)
            start()
        }
        try {
            job.end.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (e: InterruptedException) {
            // The caller owns the data used by work. Do not return while it is still in use.
            if (!jobs.remove(job)) job.end.handle { _, _ -> Unit }.join()
            throw e
        }
    }

    private fun live() {
        var active: Job<T>? = null
        var preparing: ((T) -> Unit)? = null
        var retry: (() -> Boolean)? = null
        try {
            while (true) {
                if (!awake() || retry?.invoke() == false) throw InterruptedException("display off")
                if (!mayOpen()) {
                    if (active != null || jobs.isNotEmpty()) throw InterruptedException("cannot open")
                    Thread.sleep(50)
                } else
                    load { tools, valid ->
                        if (retry?.invoke() == false) throw InterruptedException("session ended")
                        retry = null
                        while (valid()) {
                            if (active == null && preparing == null)
                                preparing = synchronized(this) { preparation.also { preparation = null } }
                            try {
                                preparing?.invoke(tools)
                                preparing = null
                                val job = active ?: jobs.poll(30, TimeUnit.MILLISECONDS)
                                if (job == null) {
                                    if (now() - wanted >= KEEP) return@load
                                    continue
                                }
                                active = job
                                if (!valid()) throw InterruptedException("session ended")
                                job.work(tools)
                                wanted = now()
                                active = null
                                job.end.complete(Unit)
                            } catch (_: NoOutput) {
                                // Close before loading. Retain the pending warm-up or job and its
                                // original epoch, even if the display cycles during close.
                                retry = valid
                                return@load
                            }
                        }
                        throw InterruptedException("session ended")
                    }
                // A request can arrive even during close. Decide under the same lock as warm.
                synchronized(this) {
                    if (retry == null && jobs.isEmpty() && now() - wanted >= KEEP) {
                        preparation = null
                        running = false
                        return
                    }
                }
            }
        } catch (e: Throwable) {
            synchronized(this) {
                running = false
                preparation = null
                active?.end?.completeExceptionally(e)
                while (true) (jobs.poll() ?: break).end.completeExceptionally(e)
            }
            if (e !is Exception && e !is LinkageError) throw e
            if (e !is InterruptedException) failed(e)
        }
    }

    private companion object {
        const val KEEP = 120.0
    }
}

/** Used only by the network thread. A warm-up does not prove that real pictures work. */
class Units<T>(
    private val now: () -> Double,
    private val note: (String) -> Unit = {},
    private val pause: (T) -> Double,
) {
    private class Rest(val length: Double, val until: Double)

    private val rests = HashMap<T, Rest>()
    private val errors = HashMap<T, Int>()
    private var retry: T? = null
    var recovering = false
        private set

    fun resting(unit: T) = rests[unit]?.let { now() < it.until } == true

    fun order(fast: List<T>, slow: T) = order(fast + slow)

    fun order(units: List<T>) = units.filterNot(::resting).sortedBy { it != retry }

    fun refused(unit: T) {
        if (retry == unit) retry = null
        val length = max(pause(unit), min(2 * (rests[unit]?.length ?: .0), LONGEST))
        rests[unit] = Rest(length, now() + length)
        errors.remove(unit)
    }

    /** A second silent session on the same unit earns a rest. A warm-up alone cannot
     * clear the streak: a service can die just after each successful load. */
    fun <R> warm(unit: T, active: () -> Unit, run: () -> R): R {
        try {
            return run()
        } catch (e: NoOutput) {
            active()
            if (!recovering) note("network did not run on $unit, loading again")
            recovering = true
            if (retry == unit) refused(unit) else retry = unit
            throw e
        }
    }

    /** Count only real runs, across bursts. An empty result is a successful run. */
    fun <R> picture(unit: T, active: () -> Unit, run: () -> R): R {
        val result =
            try {
                warm(unit, active, run)
            } catch (e: NoOutput) {
                throw e
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                active()
                val count = (errors[unit] ?: 0) + 1
                if (count >= 6) refused(unit) else errors[unit] = count
                throw e
            }
        if (recovering) note("network back on $unit")
        recovering = false
        retry = null
        errors.remove(unit)
        rests.remove(unit)
        return result
    }

    private companion object {
        const val LONGEST = 7200.0
    }
}

/**
 * The service of a headset can be unable to serve anybody else while it builds a network. The walls around
 * the user need no network, and they can bring the known room back within a second. So a build that nobody
 * waits for begins after their first looks. [build]: how long it takes, s. The walls never get more than a
 * part of that.
 */
class WallsFirst(private val build: Double) {
    /** The user can turn to another wall meanwhile. Later a station is the better chance. */
    private val turn = min(.7 * build, 4.0)
    /** The first look is often from a turning head, and another one costs less than a second. */
    private val looks = if (build > turn + 4) 3 else 2

    /**
     * All times in s. [opensIn]: how long the cameras must stay closed. [firstLook]: the first picture, or
     * NaN. [misses]: looks at the walls in vain.
     */
    fun waits(now: Double, since: Double, opensIn: Double, firstLook: Double, misses: Int) =
        now - since < LONGEST &&
            misses < looks &&
            // A build that is over before the cameras open disturbs nobody.
            opensIn < build &&
            (firstLook.isNaN() || now - firstLook < turn)

    private companion object {
        /** The head poses can stop again after a long sleep, and the cameras then wait for them. */
        const val LONGEST = 10.0
    }
}

/**
 * How long the networks stay after the short runs of a recovery. To load them again takes 4 s, just
 * when the station has come into view. A recovery that finds nothing must not keep them for ever:
 * the game needs the memory.
 */
class Grace {
    @Volatile private var until = Double.NEGATIVE_INFINITY
    private var since = .0

    fun lasts(now: Double) = now < until

    @Synchronized
    fun used(now: Double) {
        if (!lasts(now)) since = now
        until = now + IDLE
    }

    /** The recovery goes on, with looks that do not need the networks. */
    @Synchronized
    fun hold(now: Double) {
        if (lasts(now)) until = max(until, min(now + IDLE, since + LONGEST))
    }

    private companion object {
        const val IDLE = 12.0
        /** From the first run on, s. */
        const val LONGEST = 40.0
    }
}

/**
 * The solver asks for alignments between pictures. Close wakes all waiters, even during a batch.
 */
class Gate : Net, AutoCloseable {
    private class Question(val x: Array<FloatArray>) {
        val answer = CompletableFuture<Array<FloatArray>>()
    }

    private val questions = LinkedBlockingQueue<Question>()
    @Volatile private var open = true
    private var batch = emptyList<Question>()

    override fun run(left: FloatArray, right: FloatArray) = all(listOf(arrayOf(left, right)))[0]

    override fun all(x: List<Array<FloatArray>>): List<Array<FloatArray>> {
        val asked = x.map { Question(it) }
        synchronized(this) {
            if (!open) throw InterruptedException("closed")
            check(batch.isEmpty()) { "two solvers" }
            batch = asked
            questions.addAll(asked)
        }
        try {
            return asked.map { it.answer.get() }
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } finally {
            synchronized(this) {
                questions.clear()
                batch = emptyList()
            }
        }
    }

    fun serve(ms: Long, net: Net, idle: Long = ms) {
        val end = System.nanoTime() + ms * 1_000_000
        while (open) {
            val left = minOf(end - System.nanoTime(), idle * 1_000_000)
            if (left <= 0) return
            val q = questions.poll(left, TimeUnit.NANOSECONDS) ?: return
            if (!open) return
            try {
                q.answer.complete(net.run(q.x[0], q.x[1]))
            } catch (e: Throwable) {
                // The networks can be loaded again. The question waits for that, or for close.
                if (e is Exception && e !is InterruptedException) questions.add(q)
                else q.answer.completeExceptionally(e)
                throw e
            }
        }
    }

    @Synchronized
    override fun close() {
        open = false
        questions.clear()
        batch.forEach { it.answer.completeExceptionally(InterruptedException("closed")) }
    }
}
