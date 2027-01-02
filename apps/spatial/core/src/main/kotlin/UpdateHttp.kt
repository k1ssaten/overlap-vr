package io.github.haor.overlap.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** A single check or download. Cancellation disconnects even a blocked read. */
class UpdateHttp(
    private val active: () -> Unit,
    private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    @Volatile private var current: HttpURLConnection? = null

    fun disconnect() {
        current?.disconnect()
    }

    private fun <T> get(address: String, offset: Long, read: (HttpURLConnection) -> T): T {
        var url = URL(address)
        repeat(6) {
            active()
            if (url.protocol != "https" || url.host.isEmpty() || url.userInfo != null)
                throw IOException("Expected HTTPS")
            val connection = open(url)
            current = connection
            try {
                active()
                connection.connectTimeout = 12000
                connection.readTimeout = 25000
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.setRequestProperty("User-Agent", "headset-updater")
                connection.setRequestProperty("Accept-Encoding", "identity")
                if (offset > 0) connection.setRequestProperty("Range", "bytes=$offset-")
                when (connection.responseCode) {
                    301,
                    302,
                    303,
                    307,
                    308 ->
                        url = URL(url, connection.getHeaderField("Location") ?: throw IOException())
                    200,
                    206 -> return read(connection)
                    else -> throw IOException("Unexpected response")
                }
            } finally {
                current = null
                connection.disconnect()
            }
        }
        throw IOException("Too many redirects")
    }

    fun manifest(address: String): String =
        get(address, 0) { connection ->
            if (connection.responseCode != 200) throw IOException()
            val bytes = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val block = ByteArray(4096)
                while (true) {
                    active()
                    val n = input.read(block)
                    if (n < 0) break
                    if (bytes.size() + n > 65536) throw IOException("Manifest too large")
                    bytes.write(block, 0, n)
                }
            }
            bytes.toString("UTF-8")
        }

    /** A mirror may ignore Range. Only append after an exact Content-Range match. */
    private fun fetch(url: String, file: File, size: Long, progress: (Long) -> Unit) {
        val offset = file.length()
        get(url, offset) { connection ->
            val append = connection.responseCode == 206
            if (
                append &&
                    connection.getHeaderField("Content-Range") != "bytes $offset-${size - 1}/$size"
            )
                throw IOException("Wrong range")
            var done = if (append) offset else 0L
            val length = connection.contentLengthLong
            if (length >= 0 && length != size - done) throw IOException("Wrong length")
            connection.inputStream.use { input ->
                active()
                java.io.FileOutputStream(file, append).use { out ->
                    val block = ByteArray(65536)
                    while (done < size) {
                        active()
                        val n =
                            input.read(block, 0, minOf(block.size.toLong(), size - done).toInt())
                        if (n < 0) throw IOException("Short download")
                        active()
                        out.write(block, 0, n)
                        done += n
                        progress(done)
                    }
                }
            }
        }
    }

    fun download(
        update: HeadsetUpdate,
        folder: File,
        free: () -> Long = { folder.usableSpace },
        progress: (Long) -> Unit,
    ): File {
        val file = File(folder, update.sha256 + ".apk")
        if (file.length() > update.size) file.removeUpdate()
        var problem = UpdateProblem.DOWNLOAD
        for (url in update.urls) {
            active()
            // Keep room for the download and the installer session.
            val required = update.size * 2 - file.length()
            if (free() < required) throw UpdateFailure(UpdateProblem.SPACE)
            try {
                if (file.length() != update.size) fetch(url, file, update.size, progress)
            } catch (e: IOException) {
                active()
                if (free() < update.size || e.message?.contains("ENOSPC") == true)
                    throw UpdateFailure(UpdateProblem.SPACE)
                continue
            }
            val hash = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val block = ByteArray(65536)
                while (true) {
                    active()
                    val n = input.read(block)
                    if (n < 0) break
                    hash.update(block, 0, n)
                }
            }
            if (
                file.length() == update.size &&
                    hash.digest().joinToString("") { "%02x".format(it) } == update.sha256
            )
                return file
            file.removeUpdate()
            problem = UpdateProblem.DAMAGED
        }
        throw UpdateFailure(problem)
    }
}
