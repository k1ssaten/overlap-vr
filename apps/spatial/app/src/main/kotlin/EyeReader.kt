package io.github.haor.overlap

import android.content.Context
import android.content.pm.PackageManager
import com.pico.spatial.tracking.DataProvider
import com.pico.spatial.tracking.eye.EyeTrackingProvider
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.angle
import io.github.haor.overlap.core.mv
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.quatMatrix
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.vec

internal const val EYE_PERMISSION = "com.picovr.permission.EYE_TRACKING"

/** No assumption about the unit or origin of the device timestamp. */
internal class EyeClock {
    private var previous = 0L
    private var changed = Double.NEGATIVE_INFINITY
    private var flowing = false
    var samples = 0
        private set

    fun reset() {
        previous = 0L
        changed = Double.NEGATIVE_INFINITY
        flowing = false
    }

    fun fresh(now: Double, stamp: Long): Boolean {
        if (stamp <= 0 || stamp < previous) {
            reset()
            return false
        }
        if (stamp > previous) {
            flowing = previous != 0L && now - changed in 0.0..0.18
            changed = now
            previous = stamp
            samples++
        }
        return flowing && now - changed in 0.0..0.18
    }
}

/** Both providers report global poses. A local eye origin or an inverted ray is unusable. */
internal fun eyeRay(head: Move, position: DoubleArray, q: DoubleArray): DoubleArray? {
    if (norm(sub(position, head.p)) !in 0.0..0.18 || norm(q) !in .99..1.01) return null
    val front = vec(.0, .0, -1.0)
    val ray = mv(quatMatrix(q), front)
    return ray.takeIf { angle(it, mv(head.r, front)) <= 42 }
}

/** A started provider may wait for calibration or tracking. No samples cross a visit. */
internal interface EyeSource {
    val unsupported: String?
    val ready: Boolean

    fun start()

    fun read(clock: EyeClock, now: Double, head: Move): DoubleArray?

    fun stop()
}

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
internal class EyeReader(
    private val allowed: () -> Boolean,
    private val connect: () -> EyeSource,
    private val note: (String) -> Unit,
) : AutoCloseable {
    constructor(context: Context, note: (String) -> Unit) : this(
        { context.checkSelfPermission(EYE_PERMISSION) == PackageManager.PERMISSION_GRANTED },
        ::PicoEyes,
        note,
    )

    private val clock = EyeClock()
    private var provider: EyeSource? = null
    private var state = "NONE"
    private var retry = .0

    fun read(now: Double, head: Move): DoubleArray? {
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
