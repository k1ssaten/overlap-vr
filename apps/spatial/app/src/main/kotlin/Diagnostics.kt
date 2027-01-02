package io.github.haor.overlap

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal val processNames = listOf("main", "pose", "anchors")

/** Only the main process publishes notes. Each process owns a separate exception file. */
internal object Diagnostics {
    private val pending = ArrayDeque<Pair<Long, String>>()
    private val writer = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "log").apply { priority = Thread.MIN_PRIORITY; isDaemon = true }
    }.apply {
        setKeepAliveTime(10, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
    }

    private fun folder(context: Context) =
        context.getExternalFilesDir("logs") ?: throw IOException("no external storage")

    fun note(text: String) {
        synchronized(pending) {
            if (pending.isEmpty()) writer.schedule({ write() }, 2, TimeUnit.SECONDS)
            if (pending.size == 512) pending.removeFirst()
            pending += System.currentTimeMillis() to text.take(2048)
        }
    }

    fun flush(done: () -> Unit) {
        writer.execute {
            try { write() } finally { done() }
        }
    }

    private fun write() {
        val batch = synchronized(pending) {
            if (pending.isEmpty()) return
            pending.toList().also { pending.clear() }
        }
        try {
            val stamp =
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSXXX")
                    .withZone(ZoneId.systemDefault())
            val log = File(folder(Hub.context), "log.txt")
            val lines = buildString {
                for ((time, line) in batch) {
                    append(stamp.format(Instant.ofEpochMilli(time))).append(" $TAG: ")
                    appendLine(line.replace('\n', ' ').replace('\r', ' '))
                }
            }.toByteArray()
            if (log.length() + lines.size > 1 shl 20 && log.exists() &&
                !log.renameTo(File(log.parentFile, "log.txt.old"))) throw IOException("cannot rotate log")
            log.appendBytes(lines)
        } catch (e: IOException) {
            Log.w(TAG, "log not written", e)
        }
    }

    fun install(context: Context, process: String) {
        if (process !in processNames) return
        val previous = Thread.getDefaultUncaughtExceptionHandler() ?: return
        Thread.setDefaultUncaughtExceptionHandler { thread, thrown ->
            try {
                File(folder(context), "crash-$process.txt").bufferedWriter().use { out ->
                    out.appendLine("${Instant.now()} $process")
                    // An exception message can contain paths or input from another application.
                    for (e in generateSequence(thrown) { it.cause }.take(8)) {
                        out.appendLine(e.javaClass.name)
                        for (frame in e.stackTrace.take(128)) out.appendLine("    at $frame")
                    }
                }
            } catch (e: IOException) {
                Log.w(TAG, "crash not saved", e)
            } finally {
                previous.uncaughtException(thread, thrown)
            }
        }
    }

    // Query again on export. A service may have died without restarting the main process.
    @Synchronized
    fun exits(context: Context) {
        val recent = context.getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(null, 0, 64)
        val seen = mutableSetOf<String>()
        for (e in recent) {
            val process = e.processName.substringAfter(':', "main")
            val native = e.reason == ApplicationExitInfo.REASON_CRASH_NATIVE
            if (!native && e.reason != ApplicationExitInfo.REASON_ANR) continue
            if (process !in processNames || !seen.add(process)) continue
            try {
                val file = File(folder(context), "exit-$process.txt")
                val header = "${Instant.ofEpochMilli(e.timestamp)} $process ${if (native) "native" else "ANR"}"
                if (file.exists() && file.bufferedReader().use { it.readLine() } == header) continue
                val frames = e.traceInputStream?.use { input ->
                    if (native) nativeFrames(input.readNBytes(8 shl 20))
                    else String(input.readNBytes(2 shl 20)).lineSequence()
                        .map { it.trim() }.filter { it.startsWith("at ") || it.startsWith("native: #") }
                        .take(512).joinToString("\n") { it.take(400) }
                }
                file.writeText("$header\n${frames?.takeIf { it.isNotBlank() } ?: "trace unavailable"}\n")
            } catch (e: IOException) {
                Log.w(TAG, "exit trace not saved", e)
            }
        }
    }
}

// Android debuggerd/proto/tombstone.proto. Read only the crashing thread's relative
// PCs and library basenames. The other fields can contain memory, logs and open files.
internal fun nativeFrames(bytes: ByteArray): String {
    val tombstone = ByteBuffer.wrap(bytes)
    var tid = 0L
    val threads = mutableMapOf<Long, ByteBuffer>()
    tombstone.fields { field, number, data ->
        if (field == 6) tid = number
        if (field == 16) {
            var id = 0L
            var thread: ByteBuffer? = null
            data?.fields { key, value, body ->
                if (key == 1) id = value
                if (key == 2) thread = body
            }
            thread?.let { threads[id] = it }
        }
    }
    return buildString {
        threads[tid]?.fields { field, _, frame ->
            if (field == 4 && frame != null && length < 65536) {
                var pc = 0L
                var library = "?"
                frame.fields { key, value, data ->
                    if (key == 1) pc = value
                    if (key == 6 && data != null && data.remaining() <= 1024)
                        library = Charsets.UTF_8.decode(data).toString().substringAfterLast('/')
                }
                appendLine("pc ${pc.toString(16)} $library")
            }
        }
    }
}

private fun ByteBuffer.varint(): Long {
    var n = 0L
    for (shift in 0..63 step 7) {
        if (!hasRemaining()) break
        val b = get().toInt()
        n = n or ((b.toLong() and 127) shl shift)
        if (b >= 0) return n
    }
    throw IOException("invalid tombstone integer")
}

private fun ByteBuffer.fields(visit: (Int, Long, ByteBuffer?) -> Unit) {
    while (hasRemaining()) {
        val tag = varint().toInt()
        val field = tag ushr 3
        if (tag and 7 == 0) {
            visit(field, varint(), null)
            continue
        }
        val size = when (tag and 7) {
            1 -> 8L
            2 -> varint()
            5 -> 4L
            else -> throw IOException("unknown tombstone field")
        }
        if (size < 0 || size > remaining()) throw IOException("short tombstone")
        if (tag and 7 == 2) visit(field, 0, slice().apply { limit(size.toInt()) })
        position(position() + size.toInt())
    }
}
