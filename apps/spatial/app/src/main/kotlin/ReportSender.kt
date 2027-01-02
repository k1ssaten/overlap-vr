package io.github.haor.overlap

import android.os.Build
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import org.json.JSONObject

/** One credit for one chunk. Never queue a second chunk behind the first one. */
internal class ReportSender(private val id: String, private val send: (JSONObject) -> Boolean) {
    private val worker = Thread(::run, "feedback").apply {
        priority = Thread.MIN_PRIORITY
        isDaemon = true
    }
    private val credits = ArrayBlockingQueue<Int>(1)
    private var sequence = 0
    private var partial = false
    private val deadline = bootTime() + 120

    val running get() = worker.isAlive

    fun start() = worker.start()
    fun cancel() = worker.interrupt()

    fun next(request: String, n: Int) {
        if (request == id) credits.offer(n)
    }

    private fun reply(message: JSONObject) {
        if (sequence >= 4096 || bootTime() > deadline) throw InterruptedException()
        message.put("t", "report").put("id", id).put("n", sequence++)
        while (!send(message)) {
            if (bootTime() > deadline) throw InterruptedException()
            Thread.sleep(10)
        }
        if (!message.optBoolean("done")) {
            if (credits.poll(10, TimeUnit.SECONDS) != sequence) throw InterruptedException()
            Thread.sleep(10)
        }
    }

    private fun waitForMeasurement() {
        // A held look can last longer than the PC waits for this report.
        while (measuringStations && !Hub.watchesForPlace) {
            reply(JSONObject().put("wait", true))
            Thread.sleep(1000)
        }
    }

    private fun run() {
        val context = Hub.context
        try {
            reply(JSONObject()
                .put("model", Build.MODEL)
                .put("system", "Android ${Build.VERSION.RELEASE} ${Build.DISPLAY}")
                .put("app", BuildConfig.VERSION_NAME)
                .put("language", context.resources.configuration.locales[0].toLanguageTag()))
            val flushed = CountDownLatch(1)
            Diagnostics.flush { flushed.countDown() }
            if (!flushed.await(3, TimeUnit.SECONDS)) partial = true
            waitForMeasurement()
            Diagnostics.exits(context)
            val logs = context.getExternalFilesDir("logs")
            if (logs == null) partial = true
            else {
                for (name in listOf("log.txt", "log.txt.old") +
                    processNames.flatMap { listOf("crash-$it.txt", "exit-$it.txt") }) {
                    val file = File(logs, name)
                    if (file.exists()) transfer(file, name)
                }
            }
            val numbers = context.getExternalFilesDir("numbers")?.listFiles()
            if (numbers == null) partial = true
            else {
                val pattern = Regex("(measure|late)-[0-9]{13}\\.txt")
                val files = numbers.filter { pattern.matches(it.name) }.groupBy { it.name.substringBefore('-') }
                for (group in files.values) {
                    for (file in group.sortedByDescending { it.name }.take(10))
                        transfer(file, "numbers/${file.name}")
                }
            }
            reply(JSONObject().put("done", true).put("partial", partial))
        } catch (_: InterruptedException) {
            // The connection closed, the PC stopped asking, or the deadline expired.
        }
    }

    private fun transfer(file: File, name: String) {
        waitForMeasurement()
        try {
            if (!file.isFile || Files.isSymbolicLink(file.toPath()) || file.length() > 2 shl 20)
                throw IOException("invalid feedback file")
            val bytes = ByteArrayOutputStream()
            file.inputStream().use { input ->
                GZIPOutputStream(bytes).use { gzip ->
                    val buffer = ByteArray(16384)
                    var size = 0
                    while (true) {
                        val n = input.read(buffer)
                        if (n == -1) break
                        size += n
                        if (size > 2 shl 20) throw IOException("feedback file too long")
                        gzip.write(buffer, 0, n)
                    }
                }
            }
            val data = bytes.toByteArray()
            for (i in data.indices step 8192) {
                waitForMeasurement()
                val end = minOf(i + 8192, data.size)
                reply(JSONObject()
                    .put("name", name)
                    .put("data", Base64.getEncoder().encodeToString(data.copyOfRange(i, end)))
                    .put("last", end == data.size))
            }
        } catch (e: IOException) {
            partial = true
            Log.w(TAG, "feedback file skipped", e)
        }
    }
}
