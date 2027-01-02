package io.github.haor.overlap.core

import java.io.File
import java.io.IOException
import kotlin.random.Random

enum class UpdateProblem {
    DOWNLOAD,
    DAMAGED,
    PACKAGE,
    VERSION,
    SIGNATURE,
    SPACE,
    PERMISSION,
    CANCELLED,
    REFUSED,
}

class UpdateFailure(val problem: UpdateProblem) : Exception()

/** Only the current signers count. An old signing certificate in the history is not enough. */
data class Apk(val name: String, val code: Long, val version: String?, val signers: Set<String>)

// The manifest is unsigned. Discard only the affected language.
private val unsafeNews =
    Regex(
        """(?i)[<>\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}]|\]\s*\(|//|www\.|(?:https?|ftp|file|mailto|tel|javascript|data|intent|steam):|[a-z0-9-]\.[a-z]{2,}\b"""
    )

fun newsLines(count: Int, item: (Int) -> Any?): List<String>? {
    if (count !in 1..4) return null
    return List(count) { i ->
        val line = item(i) as? String ?: return null
        if (
            line.isBlank() ||
                line.codePointCount(0, line.length) > 120 ||
                unsafeNews.containsMatchIn(line)
        )
            return null
        line
    }
}

data class HeadsetUpdate(
    val versionName: String,
    val versionCode: Long,
    val size: Long,
    val sha256: String,
    val urls: List<String>,
    val news: Map<String, List<String>> = emptyMap(),
) {
    init {
        require(versionName.matches(Regex("""(0|[1-9][0-9]{0,4})(\.(0|[1-9][0-9]{0,4})){2}""")))
        require(versionCode in 1..2100000000L && size in 1..(1L shl 30))
        require(sha256.matches(Regex("[a-f0-9]{64}")))
        require(urls.size in 1..6)
    }

    /** Simplified Chinese has the key zh. It also helps those who read Traditional, before English. */
    fun newsFor(language: String): List<String> =
        news[language]
            ?: news["zh"].takeIf { language.startsWith("zh") }
            ?: news["en"].orEmpty()

    fun verify(current: Apk, candidate: Apk?) {
        when {
            candidate == null -> throw UpdateFailure(UpdateProblem.DAMAGED)
            candidate.name != current.name -> throw UpdateFailure(UpdateProblem.PACKAGE)
            candidate.code <= current.code ||
                candidate.code != versionCode ||
                candidate.version != versionName -> throw UpdateFailure(UpdateProblem.VERSION)
            candidate.signers.isEmpty() || candidate.signers != current.signers ->
                throw UpdateFailure(UpdateProblem.SIGNATURE)
        }
    }

    fun <T> useApk(apk: File, active: () -> Unit, use: (File) -> T): T {
        active()
        try {
            return use(apk)
        } catch (e: UpdateFailure) {
            apk.removeUpdate()
            throw e
        }
    }
}

internal fun File.removeUpdate() {
    if (!delete() && exists()) throw IOException("Cannot remove update")
}

/** One schedule across window recreation. All times are elapsed milliseconds, including sleep. */
class UpdateSchedule {
    private var next = 0L
    private var lastSuccess: Long? = null
    private var failures = 0
    private var automaticAfter = 0L
    private var manualAfter = 0L

    fun windowOpened(now: Long, switchedOn: Boolean = false) {
        val last = lastSuccess
        if (failures == 0 && (switchedOn || last == null || now - last > 30 * MINUTE)) next = 0L
    }

    fun delayMillis(now: Long, manual: Boolean = false): Long {
        val due = if (manual) manualAfter else maxOf(next, automaticAfter)
        return (due - now).coerceAtLeast(0L)
    }

    /** A cancelled read counts towards the rate limit, but tells us nothing about the feed. */
    fun started(now: Long, manual: Boolean) {
        if (manual) manualAfter = now + 5000 else automaticAfter = now + MINUTE
    }

    fun completed(now: Long, success: Boolean) {
        if (success) {
            lastSuccess = now
            failures = 0
            // Spread checks across half an hour around the six-hour mark.
            next = now + Random.nextLong(345 * MINUTE, 375 * MINUTE)
        } else {
            val minutes =
                when (failures) {
                    0 -> 5
                    1 -> 15
                    else -> 60
                }
            next = now + minutes * MINUTE
            failures++
        }
    }

    private companion object {
        const val MINUTE = 60_000L
    }

    fun allowed(
        enabled: Boolean,
        foreground: Boolean,
        guiding: Boolean,
        measuring: Boolean,
        downloading: Boolean = false,
    ) = enabled && (foreground || downloading) && !guiding && !measuring
}
