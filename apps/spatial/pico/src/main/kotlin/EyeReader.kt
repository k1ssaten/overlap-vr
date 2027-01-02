package io.github.haor.overlap

import android.content.Context
import android.content.pm.PackageManager
import com.pico.spatial.tracking.DataProvider
import com.pico.spatial.tracking.eye.EyeTrackingProvider
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.vec

const val EYE_PERMISSION = "com.picovr.permission.EYE_TRACKING"

private class PicoEyes : EyeSource {
    private val eye = EyeTrackingProvider()

    override val unsupported
        get() = eye.supportState.takeUnless { it == DataProvider.SupportState.SUPPORTED }?.name

    override val ready
        get() = eye.state == DataProvider.State.STARTED

    override fun start() {
        // PENDING also registers the callback. The same provider will become STARTED.
        eye.start()
    }

    override fun read(clock: EyeClock, now: Double, head: Move): DoubleArray? {
        val data = eye.latestData
        if (!clock.fresh(now, data.timestamp)) return null
        val p = data.eyePose.position
        val q = data.eyePose.rotation
        return eyeRay(
            head,
            vec(p.x.toDouble(), p.y.toDouble(), p.z.toDouble()),
            doubleArrayOf(q.x.toDouble(), q.y.toDouble(), q.z.toDouble(), q.w.toDouble()),
        )
    }

    override fun stop() = eye.stop()
}

/** One Full Space measurement. Keep only time and a count, never a history of looks. */
class EyeReader(
    private val allowed: () -> Boolean,
    private val connect: () -> EyeSource,
    private val note: (String) -> Unit,
) : GazeSource {
    constructor(context: Context, note: (String) -> Unit) : this(
        { context.checkSelfPermission(EYE_PERMISSION) == PackageManager.PERMISSION_GRANTED },
        ::PicoEyes,
        note,
    )

    private val clock = EyeClock()
    private var provider: EyeSource? = null
    private var state = "NONE"
    private var retry = .0

    override fun read(now: Double, head: Move): DoubleArray? {
        if (state == "DEVICE_NOT_SUPPORTED") return null
        if (!allowed()) {
            stop()
            state = "WITHOUT_PERMISSION"
            retry = .0
            return null
        }
        try {
            if (provider == null) {
                if (now < retry) return null
                val eye = connect()
                val unavailable = eye.unsupported
                state = unavailable ?: "SUPPORTED"
                if (unavailable != null) {
                    retry =
                        if (unavailable == "WITHOUT_PERMISSION") Double.POSITIVE_INFINITY
                        else now + 1
                    return null
                }
                provider = eye
                eye.start()
            }
            return provider?.takeIf { it.ready }?.read(clock, now, head)
        } catch (_: RuntimeException) {
            // The optional service can disappear during a Stage handoff.
            state = "UNKNOWN"
            retry = now + 1
            stop()
        } catch (_: LinkageError) {
            stop()
            state = "DEVICE_NOT_SUPPORTED"
        }
        return null
    }

    private fun stop() {
        val eye = provider ?: return
        provider = null
        clock.reset()
        try {
            eye.stop()
        } catch (_: RuntimeException) {
            state = "UNKNOWN"
        } catch (_: LinkageError) {
            state = "DEVICE_NOT_SUPPORTED"
        }
    }

    override fun close() {
        stop()
        note("eye support=$state samples=${clock.samples}")
    }
}
