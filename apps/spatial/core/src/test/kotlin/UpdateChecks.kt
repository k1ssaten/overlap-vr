package io.github.haor.overlap.core

import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CancellationException

private fun problem(want: UpdateProblem, work: () -> Unit) {
    try {
        work()
        error("Expected $want")
    } catch (e: UpdateFailure) {
        check(e.problem == want)
    }
}

private fun update(bytes: ByteArray) =
    HeadsetUpdate(
        "1.2.3",
        42,
        bytes.size.toLong(),
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) },
        listOf("https://one.invalid/a", "https://two.invalid/a"),
    )

private fun newsChecks() {
    fun lines(vararg values: Any?) = newsLines(values.size, values::get)
    val full = "🖥".repeat(120)
    val valid = listOf("Version 0.13.1", "修正。", "修復。", full)
    check(newsLines(valid.size, valid::get) == valid)
    check(lines() == null && lines("1", "2", "3", "4", "5") == null)
    for (bad in
        listOf(
            null,
            42,
            "",
            "  ",
            full + "x",
            "a\nb",
            "a\rb",
            "a\tb",
            "a\u0085b",
            "a\u2028b",
            "a\u2029b",
            "a\u202eb",
            "https://example.org",
            "see www.example.org",
            "[more](here)",
            "<b>text</b>",
        )) {
        check(lines("first", bad) == null)
    }
    val item = update(byteArrayOf(1)).copy(news = mapOf("zh" to listOf("新版"), "en" to valid))
    check(item.newsFor("zh") == listOf("新版"))
    check(item.newsFor("zh-Hans") == listOf("新版") && item.newsFor("zh-Hant") == listOf("新版"))
    val both = item.copy(news = item.news + ("zh-Hant" to listOf("新版本")))
    check(both.newsFor("zh-Hant") == listOf("新版本") && both.newsFor("zh-Hans") == listOf("新版"))
    check(item.newsFor("ko") == valid)
    check(item.copy(news = emptyMap()).newsFor("ja").isEmpty())
}

private fun languageChecks() {
    val tags =
        mapOf(
            "zh-TW" to "zh-Hant",
            "zh-HK" to "zh-Hant",
            "zh-MO" to "zh-Hant",
            "zh-Hant" to "zh-Hant",
            "zh-Hant-HK" to "zh-Hant",
            "zh" to "zh-Hans",
            "zh-CN" to "zh-Hans",
            "zh-SG" to "zh-Hans",
            "zh-Hans" to "zh-Hans",
            "zh-Hans-HK" to "zh-Hans",
            "ja-JP" to "ja",
            "en-GB" to "en",
        )
    for ((tag, want) in tags) check(appLanguage(Locale.forLanguageTag(tag)) == want) { tag }
}

internal fun updateChecks() {
    newsChecks()
    languageChecks()
    val schedule = UpdateSchedule()
    val start = 123L
    check(schedule.delayMillis(start) == 0L)
    schedule.started(start, manual = false)
    schedule.completed(start, success = true)
    check(schedule.delayMillis(start) in 345 * MINUTE until 375 * MINUTE) {
        "A successful foreground check left a delay of ${schedule.delayMillis(start)} ms"
    }
    schedule.windowOpened(start + 1000, switchedOn = true)
    check(schedule.delayMillis(start + 1000) == 59000L)
    check(schedule.delayMillis(start + MINUTE) == 0L)
    check(!schedule.allowed(true, true, false, true))
    check(!schedule.allowed(true, true, true, false))
    check(!schedule.allowed(true, false, false, false))
    check(!schedule.allowed(false, true, false, false))
    check(schedule.allowed(true, true, false, false))
    checkDay()
    manualChecks()

    val release = update(byteArrayOf(1))
    val apk = Apk("app", 42, "1.2.3", setOf("a", "b"))
    val old = apk.copy(code = 41)
    release.verify(old, apk)
    problem(UpdateProblem.VERSION) { release.verify(apk, apk) }
    problem(UpdateProblem.VERSION) { release.verify(apk.copy(code = 43), apk) }
    problem(UpdateProblem.VERSION) { release.verify(old, apk.copy(code = 43)) }
    problem(UpdateProblem.VERSION) { release.verify(old, apk.copy(version = "2.0.0")) }
    problem(UpdateProblem.PACKAGE) { release.verify(old, apk.copy(name = "other")) }
    problem(UpdateProblem.SIGNATURE) { release.verify(old, apk.copy(signers = setOf("a"))) }
    problem(UpdateProblem.SIGNATURE) { release.verify(old, apk.copy(signers = setOf("c"))) }
    problem(UpdateProblem.DAMAGED) { release.verify(old, null) }

    val folder = Files.createTempDirectory("update").toFile()
    try {
        transfer(folder)
    } finally {
        folder.deleteRecursively()
    }
}

private const val MINUTE = 60_000L

/** 200 openings, no network from 01:00 to 05:00, asleep from 06:00 to 14:00. */
private fun checkDay() {
    val schedule = UpdateSchedule()
    val checks = mutableListOf<Long>()
    var opens = 0
    fun tick(now: Long, open: Boolean = false, switchedOn: Boolean = false) {
        if (open) {
            opens++
            schedule.windowOpened(now, switchedOn)
        }
        if (schedule.delayMillis(now) > 0) return
        check(checks.isEmpty() || now - checks.last() >= MINUTE)
        checks += now
        schedule.started(now, manual = false)
        schedule.completed(now, success = now !in 60 * MINUTE until 300 * MINUTE)
    }
    tick(0)
    tick(30 * MINUTE, open = true)
    tick(30 * MINUTE + 1000, open = true)
    for (minute in 60 until 24 * 60) {
        if (minute in 360 until 840) continue
        if (minute in 60 until 258 && minute % 6 == 0) {
            repeat(6) { tick(minute * MINUTE + it * 10000, open = true, switchedOn = true) }
        } else tick(minute * MINUTE)
    }
    check(opens == 200)
    val expected =
        listOf(0L, 30 * MINUTE + 1000) +
            listOf(60, 65, 80, 140, 200, 260, 320, 840).map { it * MINUTE }
    check(checks.size == 11 && checks.dropLast(1) == expected) { "Unexpected checks: $checks" }
    check(checks.last() - checks[9] in 345 * MINUTE..375 * MINUTE)
}

private fun manualChecks() {
    val schedule = UpdateSchedule()
    schedule.started(0, manual = false)
    // Leaving before the request finishes does not turn it into a network failure.
    schedule.windowOpened(1000)
    check(schedule.delayMillis(1000) == 59000L)
    schedule.started(MINUTE, manual = false)
    schedule.completed(MINUTE, success = false)
    check(schedule.delayMillis(MINUTE, manual = true) == 0L)
    schedule.started(MINUTE, manual = true)
    schedule.completed(MINUTE, success = false)
    check(schedule.delayMillis(MINUTE) == 15 * MINUTE)
    check(schedule.delayMillis(MINUTE + 4999, manual = true) == 1L)
    check(schedule.delayMillis(MINUTE + 5000, manual = true) == 0L)
    val now = MINUTE + 5000
    schedule.started(now, manual = true)
    schedule.completed(now, success = true)
    schedule.windowOpened(now + 30 * MINUTE)
    check(schedule.delayMillis(now + 30 * MINUTE) > 0)
    schedule.windowOpened(now + 30 * MINUTE + 1)
    check(schedule.delayMillis(now + 30 * MINUTE + 1) == 0L)
    schedule.started(now + 31 * MINUTE, manual = false)
    schedule.completed(now + 31 * MINUTE, success = false)
    check(schedule.delayMillis(now + 31 * MINUTE) == 5 * MINUTE)
}

private class Response(url: URL, val bytes: ByteArray, val range: String? = null) :
    HttpURLConnection(url) {
    override fun getResponseCode() = if (range != null) 206 else 200

    override fun getInputStream() = ByteArrayInputStream(bytes)

    override fun getHeaderField(name: String) = if (name == "Content-Range") range else null

    override fun usingProxy() = false

    override fun disconnect() {}

    override fun connect() {}
}

private fun transfer(folder: File) {
    val plain = ByteArray(100000) { it.toByte() }
    val release = update(plain)
    val part = plain.copyOf(2345)
    val broken = UpdateHttp({}) { Response(it, part) }
    problem(UpdateProblem.SPACE) { broken.download(release, folder, { 1 }) {} }
    problem(UpdateProblem.DOWNLOAD) { broken.download(release, folder) {} }
    val requests = mutableListOf<Response>()
    val http =
        UpdateHttp({}) {
            val response =
                if (requests.isEmpty()) Response(it, part, "bytes 1-2345/100000")
                else Response(it, plain.copyOfRange(2345, plain.size), "bytes 2345-99999/100000")
            requests += response
            response
        }
    val apk = http.download(release, folder) {}
    check(requests.map { it.url.host } == listOf("one.invalid", "two.invalid"))
    check(requests.all { it.getRequestProperty("Range") == "bytes=2345-" })
    release.useApk(apk, {}) { check(it.readBytes().contentEquals(plain)) }
    problem(UpdateProblem.SIGNATURE) {
        release.useApk(apk, {}) { throw UpdateFailure(UpdateProblem.SIGNATURE) }
    }
    check(!apk.exists())
    var cancelled = false
    val resume =
        UpdateHttp({ if (cancelled) throw CancellationException() }) { Response(it, plain) }
    try {
        resume.download(release, folder) { cancelled = true }
        error("Cancelled transfer continued")
    } catch (_: CancellationException) {
        check(apk.length() in 1 until release.size)
    }
    cancelled = false
    // Range ignored: the full response must replace the cancelled prefix.
    check(resume.download(release, folder) {}.readBytes().contentEquals(plain))
    apk.delete()
    problem(UpdateProblem.DAMAGED) {
        UpdateHttp({}) { Response(it, ByteArray(plain.size)) }.download(release, folder) {}
    }
    check(!apk.exists())
}
