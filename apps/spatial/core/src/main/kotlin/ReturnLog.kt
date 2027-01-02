package io.github.haor.overlap.core

import java.util.Locale

/**
 * One line for each return to a known room: where the time went, and what it cost. Without places,
 * names or pictures. Times are on the boot clock, s.
 */
class ReturnLog(
    /** Why the place was missing: "wake", "start" or "lost". */
    private val cause: String,
    private val begun: Double,
    /** Now the known room and somebody who needs it are both there. */
    private val asked: Double,
) {
    private var allowed = Double.NaN
    private var networks = Double.NaN
    private var picture = Double.NaN
    private var station = Double.NaN
    private var back = Double.NaN
    private var how = ""
    private var unit = "-"
    private var finds = 0
    private var rooms = 0
    private var looking = false
    private var opened = 0
    private var seconds = .0

    @Synchronized
    fun begins() {
        looking = true
    }

    /** One look has closed its cameras. Those of a measurement do not belong to this return. */
    @Synchronized
    fun ends(opened: Int, seconds: Double) {
        looking = false
        this.opened += opened
        this.seconds += seconds
    }

    /**
     * Nothing more can change this line. A measurement can take the place away as soon as it is
     * back, before anybody has noticed the return.
     */
    @Synchronized
    fun over(missing: Boolean, sameWear: Boolean) =
        !looking && (!back.isNaN() || !missing || !sameWear)

    /** The cameras may be opened. */
    @Synchronized
    fun allowed(now: Double) {
        if (allowed.isNaN()) allowed = now
    }

    @Synchronized
    fun loaded(now: Double, on: String) {
        if (networks.isNaN()) networks = now
        unit = on
    }

    @Synchronized
    fun pictured(at: Double) {
        if (picture.isNaN()) picture = at
    }

    @Synchronized
    fun searched(at: Double, met: Boolean) {
        finds++
        if (met && station.isNaN()) station = at
    }

    /** Short looks that count for themselves. */
    @Synchronized
    fun looked(pictures: Int) {
        finds += pictures
    }

    @Synchronized
    fun compared() {
        rooms++
    }

    @Synchronized
    fun back(now: Double, how: String) {
        if (!back.isNaN()) return
        back = now
        this.how = how
    }

    fun back(now: Double, answer: Recall.Result) =
        back(
            now,
            when {
                answer.mapPlacement -> "map+detail"
                answer.confirmedBy != null -> "map+walls"
                answer.byRoom -> "walls"
                answer.exact -> "station"
                else -> "outline"
            },
        )

    @Synchronized
    fun line(now: Double, heat: Int?): String {
        fun after(t: Double) = if (t.isNaN()) "-" else "%.1f".format(Locale.ROOT, t - begun)
        val end = if (back.isNaN()) "no after=${after(now)}" else "$how after=${after(back)}"
        return "return: from=$cause back=$end asked=${after(asked)} cameras=${after(allowed)} " +
            "networks=${after(networks)} picture=${after(picture)} station=${after(station)} s; " +
            "finder=$finds on=$unit walls=$rooms opened=$opened for=%.1fs heat=${heat ?: "?"}"
                .format(Locale.ROOT, seconds)
    }
}
