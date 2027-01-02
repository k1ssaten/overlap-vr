package io.github.haor.overlap.core

/** Only the first unanswered correction starts the grace period for a confirmed placement. */
data class PCReply(
    val word: String = "",
    val near: Double = 0.0,
    private val until: Double = Double.POSITIVE_INFINITY,
    val stationError: Double? = null,
    val handError: Double? = null,
) {
    fun corrected(now: Double) =
        if (word == "aligned" && !until.isFinite()) copy(until = now + .5) else this

    fun at(now: Double) = if (now < until) this else PCReply()
}

/**
 * What a word of the PC says about the present answer. Null: nothing, for example while the user
 * measures or while SteamVR does not show the headset.
 */
fun fitsPC(word: String): Boolean? =
    when (word) {
        "aligned" -> true
        "rough",
        "moved",
        "which",
        "step_farther",
        "carry_device",
        "station_wait",
        "glance",
        "relook",
        "remeasure" -> false
        else -> null
    }
