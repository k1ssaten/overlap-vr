package io.github.haor.overlap.core

/**
 * The boot clock runs during sleep. The two readings of the awake clock bound the sampling error.
 */
class SleepTime private constructor(private val offset: Long, val width: Long) {
    /** Seconds asleep. A wide bracket cannot distinguish sleep from a delayed thread. */
    val seconds: Double?
        get() = if (width <= MAX_WIDTH) offset * 1e-9 else null

    companion object {
        private const val MAX_WIDTH = 2_000_000L

        /** All clock readings and the bracket width are in ns. */
        fun read(awake: () -> Long, boot: () -> Long): SleepTime {
            var narrowest = Long.MAX_VALUE
            var offset = 0L
            repeat(3) {
                val before = awake()
                val time = boot()
                val width = awake() - before
                if (width < narrowest) {
                    narrowest = width
                    offset = time - before - width / 2
                    if (width <= MAX_WIDTH) return SleepTime(offset, width)
                }
            }
            return SleepTime(offset, narrowest)
        }
    }
}
