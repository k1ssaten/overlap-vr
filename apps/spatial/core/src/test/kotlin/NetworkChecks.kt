package io.github.haor.overlap.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private fun CountDownLatch.waitFor() = check(await(3, TimeUnit.SECONDS))

private fun <T> call(block: () -> T) = FutureTask(block).also { Thread(it).start() }

/** A recovery that goes on keeps the networks, but not for ever. */
fun networksInRecovery() {
    fun closed(until: Double, runs: List<Double> = emptyList()): Double {
        val grace = Grace()
        grace.used(.0)
        // A short look every 1.5 s, and some of them use the networks.
        for (i in 1..200) {
            val t = i * 1.5
            if (!grace.lasts(t)) return t
            if (t < until) grace.hold(t)
            if (t in runs) grace.used(t)
        }
        error("they stay for ever")
    }
    check(closed(.0) == 12.0) { "nobody looks around" }
    check(closed(15.0) == 25.5) { "found after 15 s: ${closed(15.0)}" }
    check(closed(300.0) == 40.5) { "never found: ${closed(300.0)}" }
    // Only a run of its own can keep them longer, for the usual time.
    check(closed(300.0, listOf(39.0)) == 51.0)
    val grace = Grace()
    check(!grace.lasts(.0))
    grace.hold(.0)
    check(!grace.lasts(.1)) { "looks alone do not load the networks" }
}

/** A build that nobody waits for lets the walls go first, and never waits for long. */
fun wallsBeforeBuild() {
    fun end(first: WallsFirst, firstLook: Double, missed: List<Double> = emptyList()): Double {
        var t = 0.0
        while (
            first.waits(
                t,
                .0,
                // Without head poses this stays at the whole pause.
                kotlin.math.min(firstLook - t, REST.display),
                if (t < firstLook) Double.NaN else firstLook,
                missed.count { it <= t },
            )
        ) t += .1
        return t
    }
    val slow = WallsFirst(build = 12.5)
    check(end(slow, 1.0) in 4.9..5.1) { "the user has time to look around: ${end(slow, 1.0)}" }
    check(end(slow, 1.0, listOf(1.7, 2.3, 3.0)) in 2.9..3.1) { "three looks in vain" }
    check(end(slow, Double.POSITIVE_INFINITY) in 9.9..10.1) { "the cameras never open" }
    val quick = WallsFirst(build = 3.5)
    check(end(quick, 1.0, listOf(1.7, 2.5)) in 2.4..2.6) { "two looks before a quick build" }
    check(end(quick, 1.0) in 3.4..3.6)
    check(end(WallsFirst(build = 1.0), 2.5) == .0) { "over before the cameras open" }
}

fun networkChecks() {
    silentNetwork()
    val on = AtomicBoolean(true)
    val clock = AtomicInteger()
    val loads = AtomicInteger()
    val closing = CountDownLatch(1)
    val resume = CountDownLatch(1)
    val released = CountDownLatch(1)
    val worker =
        Networks<Int>(
            { clock.get().toDouble() },
            on::get,
            on::get,
            { serve ->
                val n = loads.incrementAndGet()
                try {
                    serve(n, on::get)
                } finally {
                    if (n == 1) {
                        closing.countDown()
                        resume.waitFor()
                    } else released.countDown()
                }
            },
            { throw it },
        )
    // Opening the window during a fit must prepare the finder on the same owner,
    // even if no camera job has arrived by the time the fit ends.
    val fitting = CountDownLatch(1)
    val finishFit = CountDownLatch(1)
    val warm = CountDownLatch(1)
    lateinit var owner: Thread
    val fit = call {
        worker.run {
            check(it == 1)
            owner = Thread.currentThread()
            fitting.countDown()
            finishFit.waitFor()
        }
    }
    fitting.waitFor()
    worker.warm {
        check(it == 1 && Thread.currentThread() === owner && finishFit.count == 0L)
        warm.countDown()
    }
    finishFit.countDown()
    fit.get(3, TimeUnit.SECONDS)
    warm.waitFor()
    worker.run { check(it == 1) }
    clock.set(121)
    closing.waitFor()
    worker.warm()
    val next = call { worker.run { check(it == 2) } }
    resume.countDown()
    next.get(3, TimeUnit.SECONDS)
    on.set(false)
    released.waitFor()
    check(loads.get() == 2)

    // The display was off and is back before the loader returns.
    val wake = Wake(REST)
    wake.look(0.0, true, 0.0)
    val before = wake.epoch
    val sleeping =
        Networks<Unit>(
            { 0.0 },
            { true },
            { true },
            { serve ->
                wake.look(.1, false, 0.0)
                wake.look(.2, true, 0.0)
                serve(Unit) { wake.epoch == before }
            },
            { throw it },
        )
    check(
        runCatching { sleeping.run { error("stale job") } }.exceptionOrNull()
            is InterruptedException
    )
    val after = wake.epoch
    wake.look(.3, true, .1)
    check(wake.epoch != after)

    val begin = CountDownLatch(1)
    val finish = CountDownLatch(1)
    val dead = AtomicBoolean(false)
    val queuedRequest = CountDownLatch(1)
    val broken =
        Networks<Unit>(
            {
                if (begin.count == 0L) queuedRequest.countDown()
                1.0
            },
            { true },
            { true },
            { serve ->
                if (!dead.getAndSet(true)) throw LinkageError("loading")
                serve(Unit) { true }
            },
            {},
        )
    check(runCatching { broken.run { error("unreachable") } }.exceptionOrNull() is LinkageError)
    val failed = call {
        runCatching {
                broken.run {
                    begin.countDown()
                    finish.waitFor()
                    throw LinkageError("running")
                }
            }
            .exceptionOrNull()
    }
    begin.waitFor()
    val queued = call {
        runCatching { broken.run { error("ran on a failed session") } }.exceptionOrNull()
    }
    queuedRequest.waitFor()
    finish.countDown()
    val cause = failed.get(3, TimeUnit.SECONDS)
    check(cause is LinkageError)
    check(queued.get(3, TimeUnit.SECONDS) === cause)

    val gate = Gate()
    val entered = CountDownLatch(1)
    val leave = CountDownLatch(1)
    val count = AtomicInteger()
    val fake =
        object : Net {
            override fun run(left: FloatArray, right: FloatArray): Array<FloatArray> {
                count.incrementAndGet()
                entered.countDown()
                leave.waitFor()
                return arrayOf(left, right)
            }
        }
    val x = FloatArray(1)
    val waiting = call { runCatching { gate.all(List(4) { arrayOf(x, x) }) }.exceptionOrNull() }
    val serving = call { gate.serve(2000, fake) }
    entered.waitFor()
    gate.close()
    check(waiting.get(3, TimeUnit.SECONDS) is InterruptedException)
    check(runCatching { gate.run(x, x) }.exceptionOrNull() is InterruptedException)
    leave.countDown()
    serving.get(3, TimeUnit.SECONDS)
    check(count.get() == 1)

    // One late run costs a new load of the networks, not the whole measurement.
    val reloaded = Gate()
    var late = true
    val once =
        object : Net {
            override fun run(left: FloatArray, right: FloatArray): Array<FloatArray> {
                if (late) throw IllegalStateException("not finished").also { late = false }
                return arrayOf(left, right)
            }
        }
    val patient = call { reloaded.all(List(4) { arrayOf(x, x) }).size }
    check(runCatching { reloaded.serve(2000, once) }.exceptionOrNull() is IllegalStateException)
    check(!patient.isDone)
    // The whole batch, including the retry, is already queued.
    reloaded.serve(200, once, idle = 1)
    check(patient.get(3, TimeUnit.SECONDS) == 4)
    reloaded.close()
}

/** Completion of the last copy is independent of the model writing either output. */
private class FakeGraph {
    private var output = 1f
    var ack = 0

    fun run(writes: Boolean): Float {
        output = NoOutput.MARK
        if (writes) output = 1f // A still picture can give exactly the same value each time.
        ack++
        NoOutput.check(output)
        return output
    }
}

private fun silentNetwork() {
    // A first visit can lose either warm-up, or either model after both warm-ups succeeded.
    for (broken in 0..1) for (duringWarm in listOf(true, false)) {
        val log = mutableListOf<String>()
        val units = List(2) { Units<String>({ .0 }, log::add) { 10.0 } }
        val open = AtomicBoolean(true)
        val closed = CountDownLatch(1)
        var sessions = 0
        val judged = mutableListOf<Int>()
        val worker = Networks<Int>(
            { .0 }, open::get, open::get,
            { serve ->
                val session = ++sessions
                check(session <= 2)
                try {
                    serve(session, open::get)
                } finally {
                    if (session == 2) closed.countDown()
                }
            },
            { throw it },
        )
        val graphs = List(2) { FakeGraph() }
        fun run(session: Int, warm: Boolean) {
            for (k in graphs.indices) {
                val unit = units[k].order(listOf("NPU"), "CPU").first()
                check(unit == "NPU")
                val writes = session != 1 || k != broken || warm != duringWarm
                if (warm) units[k].warm(unit, {}) { graphs[k].run(writes) }
                else units[k].picture(unit, {}) { graphs[k].run(writes) }
            }
        }
        if (duringWarm) worker.warm { run(it, true) }
        try {
            worker.run {
                if (!duringWarm) run(it, true)
                run(it, false)
                judged += it
            }
            check(judged == listOf(2) && graphs[broken].ack == if (duringWarm) 3 else 4)
            check(log == listOf("network did not run on NPU, loading again", "network back on NPU"))
            check(units.none { it.resting("NPU") })
        } finally {
            open.set(false)
            closed.waitFor()
        }
    }

    // The replacement may finish loading, only to lose its first real run again.
    var now = .0
    val units = Units<String>({ now }) { 10.0 }
    val graph = FakeGraph()
    val tried = mutableListOf<String>()
    val worker = Networks<Unit>(
        { now }, { true }, { true },
        { serve ->
            check(tried.size <= 4) { "endless reloads" }
            serve(Unit) { true }
        },
        {},
    )
    val failure = runCatching {
        worker.run {
            val unit = units.order(listOf("NPU"), "CPU").firstOrNull() ?: throw NoUnit("finder")
            tried += unit
            units.warm(unit, {}) { graph.run(unit == "NPU") }
            units.picture(unit, {}) { graph.run(false) }
        }
    }
    check(failure.exceptionOrNull() is NoUnit)
    check(tried == listOf("NPU", "NPU", "CPU", "CPU"))
    check(units.order(listOf("NPU"), "CPU").isEmpty())
    now = 10.0
    check(units.order(listOf("NPU"), "CPU") == listOf("NPU", "CPU"))
}
