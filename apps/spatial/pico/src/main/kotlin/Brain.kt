package io.github.haor.overlap

import android.content.Context
import android.util.Log
import com.pico.spatial.ml.securemr.GlobalTensor
import io.github.haor.overlap.core.EyeShift
import io.github.haor.overlap.core.Grace
import io.github.haor.overlap.core.Judge
import io.github.haor.overlap.core.Net
import io.github.haor.overlap.core.Networks
import io.github.haor.overlap.core.NoOutput
import io.github.haor.overlap.core.NoUnit
import io.github.haor.overlap.core.Processor
import io.github.haor.overlap.core.Recall
import io.github.haor.overlap.core.Rig
import io.github.haor.overlap.core.SelfCal
import io.github.haor.overlap.core.Shape
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.Table
import io.github.haor.overlap.core.Units
import io.github.haor.overlap.core.WallsFirst

/** The finder and outline networks share the station geometry. */
class Kit(context: Context, private val note: (String) -> Unit) {
    private val table =
        Table(context.assets.open("ml/station-shapes.txt").use { it.readBytes().decodeToString() })
    val rig = Rig.design(Device.image)
    private val key = table.numbers("key")

    /** 1 or 2 is the generation of the stations; 0: all shapes. */
    fun shapes(kind: Int = 0): List<Shape> = table.shapes(kind)

    fun judge(shapes: List<Shape>, net: Net, camera: Rig = rig) = Judge(camera, shapes, key, net)

    fun judge(search: Recall, net: Net) = Judge(search.rig, listOf(search.known.shape), key, net)

    /** saved: what an earlier measurement found out about the eyes of this headset. */
    fun sightings(saved: EyeShift?, calibration: SelfCal.Estimate?) =
        Sightings(rig, saved = saved, calibration = calibration, say = note)
}

/**
 * Both networks, on a thread of their own. To load them takes most of the time that a user would
 * wait, so they stay loaded for a while: from the window to the room, and until a second look. They
 * go when the display goes off, because nobody knows what the service does with the cameras then.
 */
class Brain(
    private val context: Context,
    private val host: VisionHost,
) : Vision {
    private val processors = Processors(context)
    private val bootTime = host.bootTime
    override val image = Device.image
    override val initialInterval = processors.last.interval

    override fun frame() = Vision.Frame(image, SIDE)

    override fun openCamera(forFinder: Boolean, active: () -> Boolean): Vision.Camera {
        val ml = Ml(context, host, image.width, image.height, active = active)
        try {
            return PicoCamera(ml, forFinder)
        } catch (e: Throwable) {
            ml.close()
            throw e
        }
    }

    override fun inspection(): Vision.Inspection =
        object : Vision.Inspection {
            private val units = processors.networkUnits(host)

            override val recovering
                get() = units.recovering

            override fun available() = units.order(processors.forOutlines).isNotEmpty()

            override fun run(active: () -> Boolean, work: (Vision.Camera, Net, String) -> Unit) {
                Ml(context, host, image.width, image.height, active = active).use { ml ->
                    val (net, on) = processors.precise(ml, units)
                    work(PicoCamera(ml, forFinder = false), net, "$on")
                }
            }
        }

    private inner class Tools(
        private val ml: Ml,
        private val source: GlobalTensor,
        private val finder: Finder,
        override val net: Net,
        private val unit: Processor<Backend>,
    ) : Vision.Tools {
        override val processor = Vision.FinderInfo("$unit", unit.interval)
        override val resting
            get() = units.resting(unit)

        override fun find(frame: Vision.Frame, step: (String) -> Unit): List<Detection> {
            step("input")
            ml.writeBytes(source, frame.small)
            return units.picture(unit, ml::checkActive) {
                step("submit")
                finder.submit()
                step("await")
                finder.await()
                step("result")
                finder.result()
            }
        }
    }

    private val units = processors.networkUnits(host)
    private val outlines = processors.networkUnits(host)

    @Volatile private var quick = false
    /** Somebody waits for the networks who has no use for the known walls, such as a measurement. */
    @Volatile private var urgent = false
    private val grace = Grace()

    // This grace period is for the camera-free session only. A new burst still needs Wake.
    private fun active() =
        host.mayUseCamera() || grace.lasts(bootTime()) && host.cameraReady() && !host.lost()

    private val worker =
        Networks<Session>(bootTime, ::active, host.networksMayLoad, ::load) {
            Log.w(TAG, "networks", it)
            host.note("networks failed: $it")
        }

    override fun warm() = worker.warm { it.tools }

    /** The networks wait for the walls, see [WallsFirst]. No station can be found meanwhile. */
    @Volatile
    override var held = false
        private set

    private fun after(walls: WallsFirst, ml: Ml) {
        val since = bootTime()
        try {
            while (!urgent && host.wallsMayFind(walls, since)) {
                ml.checkActive()
                held = true
                Thread.sleep(30)
            }
        } finally {
            held = false
        }
    }

    /** A replacement list can arrive during loading. Keep the session across the helper's exit. */
    override fun outlines(work: (() -> Unit, Net) -> Unit) {
        worker.run {
            work(it.ml::checkActive, it.outline.first)
            grace.used(bootTime())
        }
    }

    override fun withFinder(short: Boolean, work: (Vision.Tools) -> Unit) {
        quick = short
        urgent = !short
        try {
            worker.run { work(it.tools) }
            if (short) grace.used(bootTime())
        } finally {
            quick = false
            urgent = false
        }
    }

    /**
     * The walls can bring the place back while the finder still works, and that cancels its run. The
     * check that follows needs the networks at the next sight of a station.
     */
    override fun used() = grace.used(bootTime())

    /** The user still looks around for a station, and one can come into view at any moment. */
    override fun hold() = grace.hold(bootTime())

    private fun order() = units.order(processors.forFinder(host.visible() || quick), processors.last)

    /**
     * How long the first run may take, ms. The guide waits 60 s for all tries together, so each one
     * leaves time for the next. A look during a game has no such limit.
     */
    private fun patience(p: Processor<Backend>) =
        if (host.visible()) (p.patience * 1000).toLong() else 40_000L

    private fun load(use: (Session, () -> Boolean) -> Unit) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_LESS_FAVORABLE * 2)
        val begun = bootTime()
        val epoch = host.epoch()
        val valid = { active() && epoch == host.epoch() }
        Ml(context, host, SIDE, SIDE, cameras = false, active = valid).use { ml ->
            use(Session(ml, bootTime() - begun), valid)
        }
    }

    // Both initializers run on the network thread, once per session. A normal look still
    // builds the finder first. Only a look needs its input image and score maps.
    private inner class Session(val ml: Ml, private val opening: Double) {
        private fun ms(seconds: Double) = (seconds * 1000).toLong()

        val outline by lazy {
            ml.checkActive()
            val start = bootTime()
            processors.precise(ml, outlines).also {
                host.note("precise ${it.second} ms: ${ms(bootTime() - start)}")
            }
        }

        val tools by lazy {
            val opened = bootTime()
            val source = ml.image(SIDE, SIDE)
            var made: Pair<Finder, Processor<Backend>>? = null
            for (p in order()) try {
                if (Device.BUILDS_ALONE && !units.recovering && !outlines.recovering)
                    after(WallsFirst(p.build), ml)
                val f = Finder(ml, p.id, source, SIDE, SIDE, "f4_896${p.files}")
                val built = bootTime()
                units.warm(p, ml::checkActive) {
                    f.submit()
                    f.await(patience(p))
                }
                host.note(
                    "finder $p ms: session ${ms(opening)}, build ${ms(built - opened)}, warm ${ms(bootTime() - built)}"
                )
                made = f to p
                break
            } catch (e: InterruptedException) {
                throw e
            } catch (e: NoOutput) {
                throw e
            } catch (e: Exception) {
                ml.checkActive()
                units.refused(p)
                Log.w(TAG, "finder on $p", e)
                host.note("no finder on $p: $e")
            }
            val (finder, processor) = made ?: throw NoUnit("finder")
            val (net, on) = outline
            val seconds = opening + bootTime() - opened
            host.note("networks loaded in %.1f s on $processor and $on".format(seconds))
            Tools(ml, source, finder, net, processor)
        }
    }
}

private fun Processors.networkUnits(host: VisionHost) = Units(host.bootTime, host.note, ::networkPause)

private fun Processors.precise(
    ml: Ml,
    units: Units<Processor<Backend>>,
): Pair<Net, Processor<Backend>> {
    for (p in units.order(forOutlines)) try {
        val net = Aligner(ml, p.id, "c3${p.files}")
        val blank = FloatArray(Aligner.INPUT)
        units.warm(p, ml::checkActive) { net.run(blank, blank) }
        val checked =
            object : Net {
                override fun run(left: FloatArray, right: FloatArray) =
                    units.picture(p, ml::checkActive) { net.run(left, right) }
            }
        return checked to p
    } catch (e: InterruptedException) {
        throw e
    } catch (e: NoOutput) {
        throw e
    } catch (e: Exception) {
        ml.checkActive()
        units.refused(p)
        Log.w(TAG, "precise on $p", e)
    }
    throw NoUnit("precise network")
}
