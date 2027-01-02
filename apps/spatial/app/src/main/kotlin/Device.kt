package io.github.haor.overlap

import android.content.Context
import android.os.Build
import io.github.haor.overlap.core.CameraRest
import io.github.haor.overlap.core.ImageSize
import io.github.haor.overlap.core.MapError
import io.github.haor.overlap.core.Processor

/**
 * The values of this kind of headset: PICO OS 6.4.0 on the SM8850. Each was measured on its own, and the rest
 * of the app asks for it here. Another headset brings its own file.
 */
internal object Device {
    /**
     * Seconds after the display went on, with this app closed. After 10 to 90 s in the dark the last colour
     * camera of the system was open at 1.5 to 1.7, and the tracking was back at 1.0. After four minutes it
     * was 3.5 and 7.0, with another map at 8.1. So the steady poses cover a long sleep, and the display time
     * covers a short one.
     */
    val rest = CameraRest(display = 2.5, poses = 1.0)

    /** Hand and yaw discrepancies against station fixes precise enough to teach the room. */
    val mapError = MapError(.0281, Math.toRadians(.74))

    /** One picture of a colour camera, as the system gives it. Its rows are closer than its columns. */
    val image = ImageSize.PICO

    /** The service of the system serves no other session while it builds a network. */
    const val BUILDS_ALONE = true
}

internal class Processors(private val context: Context) {
    /** Finder 1.7 to 2.3 s, and the precise network 1.3 to 1.7 s, which then runs on the NPU. */
    private val gpu = Processor(Backend.LITE_RT_GPU, build = 3.5, patience = 12.0, interval = .100)
    /** The service compiles at every start: finder 7 to 11 s. In a picture it is the quickest. */
    private val npu = Processor(Backend.LITE_RT_NPU, build = 12.5, patience = 25.0, interval = .046)
    /** One picture of the finder takes 1.1 s. */
    private val cpu = Processor(Backend.LITE_RT_CPU, build = .5, patience = 12.0, interval = .046)

    /**
     * The NPU with networks that were compiled for this chip before the release. Both are ready in 0.4 s in
     * place of 11, other sessions wait 40 ms, and the results are the same bit for bit. Only the official
     * packages contain these files. Another chip or a system that refuses them gets the usual networks.
     */
    private val compiled by lazy {
        Processor(Backend.LITE_RT_NPU, build = .4, patience = 12.0, interval = .046, files = "_sm8850")
            .takeIf { p ->
                Build.SOC_MODEL.startsWith("SM8850") &&
                    context.assets.list("ml").orEmpty().count { it.endsWith("${p.files}.tflite") } == 2
            }
    }

    /** For the finder: a user who waits gets the quickest build, and a game keeps its GPU. */
    fun forFinder(waiting: Boolean) =
        listOfNotNull(compiled) + if (waiting) listOf(gpu, npu) else listOf(npu, gpu)

    // A refused GPU stayed down until reboot. Building the ordinary NPU network blocks cameras.
    fun networkPause(p: Processor<Backend>) = if (p == gpu || p == npu) 600.0 else 10.0

    val last = cpu

    /** For the precise network. Its build is short on the NPU too. */
    val forOutlines
        get() = listOfNotNull(compiled, npu, gpu, cpu)
}
