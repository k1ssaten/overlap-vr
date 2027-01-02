package io.github.haor.overlap.core

import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

// The 80th percentile of distance is about 1.25 times RMS for one to three axes.
internal const val P80 = 1.25
internal const val HAND_DISTANCE = .6

/** Typical error radii in metres. The PC adds its own errors. */
class Accuracy(val stationError: Double, val handError: Double) {
    internal fun plus(station: Double, hand: Double) =
        Accuracy(hypot(stationError, station), hypot(handError, hand))
}

/**
 * An error radius as the user sees it, mm. From 10 mm on one millimetre more or less means nothing.
 * The PC app uses the same steps.
 */
fun typicalMM(error: Double): Int {
    val mm = (error * 1000).roundToInt()
    return if (mm < 10) maxOf(mm, 1) else 5 * (error * 200).roundToInt()
}

/** RMS horizontal distance from the pivot to a station. */
internal fun Known.radius(pivot: DoubleArray) =
    sqrt(
        bodies.sumOf {
            val x = it.p[0] - pivot[0]
            val z = it.p[2] - pivot[2]
            x * x + z * z
        } / bodies.size
    )
