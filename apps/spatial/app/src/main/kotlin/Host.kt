package io.github.haor.overlap

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONException
import org.json.JSONObject

/**
 * The address that the user can type on the PC when the search finds nothing. Empty: no network.
 */
fun ownAddress(): String =
    try {
        NetworkInterface.getNetworkInterfaces()
            ?.asSequence()
            .orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .sortedBy { !it.name.startsWith("wlan") }
            .flatMap { it.inetAddresses.asSequence() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?.hostAddress ?: ""
    } catch (_: SocketException) {
        ""
    }

/**
 * The headset's side of the link to the PC: docs/development/protocol.md. It answers searches and
 * serves one PC at a time.
 */
class Host(
    private val id: String,
    private val name: String,
    private val app: String,
    private val keys: Keys,
    private val events: Events,
    private val clock: () -> Double,
) {
    interface Keys {
        fun key(pc: String): String?

        fun keep(pc: String, name: String, key: String)

        fun forget(pc: String): Boolean

        fun canAsk(): Boolean = true

        /** The two apps cannot talk, because this one is too old for the other. */
        fun outdated(app: Old) {}
    }

    enum class Old(val app: String) {
        PC("PC"),
        HEADSET("headset"),
    }

    interface Events {
        /** Asks the user: null for yes, or the reason for no. It may wait. */
        fun allow(code: String, deadline: Double): String?

        fun connected(id: String, pc: String, app: String?)

        fun closed()

        fun message(type: String, m: JSONObject)
    }

    @Volatile private var server: Thread? = null
    @Volatile private var search: Thread? = null
    private val alive
        get() = Thread.currentThread() === server || Thread.currentThread() === search

    private val pending = LinkedHashSet<Link>()
    private var asking: Link? = null
    private var tryAfter = 0.0
    private var outdated: Old? = null
    private var tcp: ServerSocket? = null
    private var udp: DatagramSocket? = null
    @Volatile private var link: Link? = null

    /** Passes a message to the PC. It does nothing without a link. */
    fun send(m: JSONObject) {
        link?.send(m)
    }

    // Capture this connection. A late report must never reach the next PC.
    internal fun reportSender(): (JSONObject) -> Boolean {
        val current = checkNotNull(link)
        return current::whenIdle
    }

    @Synchronized
    fun start() {
        if (server != null) return
        server =
            Thread(
                {
                    try {
                        serve()
                    } catch (_: InterruptedException) {
                        // stop also wakes a pending pairing question.
                    }
                },
                "link",
            )
        search = Thread(::answer, "search")
        server?.start()
        search?.start()
    }

    @Synchronized
    fun stop() {
        val previous = server
        server = null
        search = null
        tcp?.close()
        udp?.close()
        pending.forEach { it.close() }
        pending.clear()
        asking = null
        link?.close()
        previous?.interrupt()
        if (link != null) {
            link = null
            events.closed()
        }
    }

    // The last proof and revocation use the same lock. An old proof cannot restore a key.
    @Synchronized
    fun forget(pc: String): Boolean {
        if (!keys.forget(pc)) return false
        for (l in pending.filter { it.pc == pc }) {
            pending.remove(l)
            if (asking === l) asking = null
            l.close()
        }
        link
            ?.takeIf { it.pc == pc }
            ?.let {
                link = null
                it.close()
                events.closed()
            }
        return true
    }

    private fun answer() {
        while (alive) try {
            DatagramSocket(null).use { s ->
                synchronized(this) {
                    if (!alive) return
                    udp = s
                }
                s.reuseAddress = true
                s.bind(InetSocketAddress(PORT))
                val reply =
                    JSONObject()
                        .put(DISCOVERY_FIELD, DISCOVERY)
                        .put("id", id)
                        .put("name", name)
                        .put("port", PORT)
                        .toString()
                        .toByteArray()
                val p = DatagramPacket(ByteArray(2048), 2048)
                while (alive) {
                    p.length = 2048
                    s.receive(p)
                    val m = parse(String(p.data, 0, p.length)) ?: continue
                    if (m.optInt(DISCOVERY_FIELD) == DISCOVERY && m.optString("ask") == "who")
                        s.send(DatagramPacket(reply, reply.size, p.socketAddress))
                }
            }
        } catch (e: IOException) {
            pause(e, "search")
        }
    }

    private fun serve() {
        while (alive) try {
            ServerSocket().use { s ->
                synchronized(this) {
                    if (!alive) return
                    tcp = s
                }
                s.reuseAddress = true
                s.bind(InetSocketAddress(PORT))
                while (alive) accept(s.accept())
            }
        } catch (e: IOException) {
            pause(e, "link")
        }
    }

    private fun pause(e: IOException, what: String) {
        if (!alive) return
        Log.w(TAG, "$what: $e")
        Thread.sleep(1000)
    }

    // A question can outlive several connection attempts. Leave room for proof from a known PC.
    @Synchronized
    private fun accept(socket: Socket) {
        val current = link
        if (!alive) {
            socket.close()
            return
        }
        if (current != null && !current.reportedBusy) {
            current.reportedBusy = true
            Log.i(TAG, "connection refused: already linked")
        }
        if (pending.size >= 4) {
            val oldest = pending.first { it !== asking }
            pending.remove(oldest)
            oldest.close()
        }
        val l = Link(socket)
        // Read the greeting on a bounded worker, never under the host lock.
        if (current != null) l.deadline = clock() + QUIET
        pending += l
        l.reader.start()
    }

    private fun one(l: Link) {
        try {
            l.socket.tcpNoDelay = true
            if (!shake(l)) return
            l.startWriter()
            while (link === l) {
                val m = l.next(clock() + QUIET)
                if (link !== l) return
                val type = m.text("t", 64)
                if (type == "clock") {
                    val pcTime = m.number("pc")
                    l.send(
                        JSONObject()
                            .put("t", "c")
                            .put("n", m.integer("n", 0..Int.MAX_VALUE))
                            .put("pc", pcTime)
                            .put("hs", clock())
                    )
                } else synchronized(this) { if (link === l) events.message(type, m) }
            }
        } catch (_: GeneralSecurityException) {
            Log.w(TAG, "link ended: authentication failed")
        } catch (_: JSONException) {
            Log.w(TAG, "link ended: invalid message")
        } catch (_: InterruptedException) {
            // A known PC took over the prompt or the service stopped.
        } catch (e: IOException) {
            Log.i(TAG, "link ended: ${e.javaClass.simpleName}")
        } finally {
            synchronized(this) {
                pending.remove(l)
                if (asking === l) asking = null
                if (link === l) {
                    link = null
                    events.closed()
                }
            }
            l.close()
        }
    }

    // The user answers here only. The PC shows the same code, for those who want to compare.
    private fun pair(l: Link, commitment: ByteArray, compare: ByteArray): JSONObject? {
        if (!keys.canAsk()) {
            l.reply(JSONObject().put("t", "no").put("why", HIDDEN))
            return null
        }
        synchronized(this) {
            if (l !in pending || asking != null || clock() < tryAfter) return null
            asking = l
        }
        val random = randomBytes(32)
        l.reply(
            JSONObject()
                .put("t", "challenge")
                .put("value", Base64.getEncoder().encodeToString(random))
        )
        val pc = l.want("open").value32()
        if (!MessageDigest.isEqual(commitment, sha256(pc))) throw IOException("invalid commitment")
        val bits = ByteBuffer.wrap(mac(compare, pc + random)).int.toLong() and 0xffffffffL
        val code = String.format(Locale.ROOT, "%06d", bits % 1000000)
        val until = clock() + ANSWER
        l.deadline = until + QUIET
        l.reply(JSONObject().put("t", "show"))

        // Keep reading while the user decides. A PC that goes away closes the question.
        var allowed = false
        val question =
            Thread(
                {
                    try {
                        val why = events.allow(code, until)
                        if (clock() < until) {
                            if (why == null) {
                                allowed = true
                                l.reply(JSONObject().put("t", "yes"))
                            } else {
                                if (why == BY_USER)
                                    synchronized(this) {
                                        if (asking === l) tryAfter = clock() + REFUSED
                                    }
                                l.reply(JSONObject().put("t", "no").put("why", why))
                            }
                        }
                    } catch (_: InterruptedException) {
                        // The reader has already finished.
                    } catch (e: IOException) {
                        Log.i(TAG, "pairing ended: ${e.javaClass.simpleName}")
                    } catch (_: GeneralSecurityException) {
                        Log.w(TAG, "pairing reply failed")
                    } finally {
                        if (!allowed) l.close()
                    }
                },
                "compare codes",
            )
        question.start()
        return try {
            val proof = l.want("proof")
            question.join()
            if (allowed) proof else null
        } finally {
            question.interrupt()
        }
    }

    private fun shake(l: Link): Boolean {
        // Both peers include the original hello bytes in the pairing transcript.
        val raw = l.greeting()
        val hello = JSONObject(String(raw, Charsets.UTF_8))
        if (hello.text("t", 64) != "hello") return false
        val pc = hello.text("id", 128)
        if (pc.isBlank()) return false
        val current = link
        if (current != null) {
            if (
                current.pc != pc &&
                    hello.has("busy") &&
                    hello.get("busy") == true &&
                    hello.integer("v", 0..Int.MAX_VALUE) == VERSION
            ) {
                l.greet(JSONObject().put("t", "busy").put("v", VERSION))
            }
            return false
        }
        val reply = JSONObject().put("t", "hello").put("v", VERSION).put("id", id)
        val version = hello.integer("v", 0..Int.MAX_VALUE)
        if (version != VERSION) {
            val old = if (version < VERSION) Old.PC else Old.HEADSET
            l.greet(reply.put("why", "Please update the ${old.app} app"))
            synchronized(this) {
                // The PC asks again and again. Once is enough for the user.
                if (outdated != old) {
                    outdated = old
                    keys.outdated(old)
                }
            }
            return false
        }
        val pcName = hello.text("name", 256).take(60)
        val pcApp = if (hello.has("app")) hello.text("app", 64).ifBlank { null } else null
        var key =
            synchronized(this) {
                if (l !in pending) return false
                l.pc = pc
                keys
                    .key(pc)
                    ?.takeIf { it.startsWith(PREFIX) }
                    ?.let { decode(it.removePrefix(PREFIX), 32) }
            }
        val own =
            KeyPairGenerator.getInstance("EC").run {
                initialize(ECGenParameterSpec("secp256r1"))
                generateKeyPair()
            }
        val public = own.public as ECPublicKey
        val point = decode(hello.text("pub", 130), 65)
        if (point[0] != 4.toByte()) return false
        val xy =
            ECPoint(
                BigInteger(1, point.copyOfRange(1, 33)),
                BigInteger(1, point.copyOfRange(33, 65)),
            )
        val other = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(xy, public.params))
        val shared =
            KeyAgreement.getInstance("ECDH").run {
                init(own.private)
                doPhase(other, true)
                generateSecret()
            }
        val ownRaw =
            l.greet(
                reply
                    .put("name", name)
                    .put("model", name)
                    .put("app", app)
                    .put("pub", "04" + coordinate(public.w.affineX) + coordinate(public.w.affineY))
                    .put("known", key != null)
            )
        val transcript = sha256(raw + 10.toByte() + ownRaw + 10.toByte())
        // RFC 5869, SHA-256. Each block is exactly one key.
        val prk = mac(transcript, shared)
        var previous = ByteArray(0)
        val blocks =
            Array(4) { i -> mac(prk, previous + INFO + (i + 1).toByte()).also { previous = it } }
        l.rx = Traffic(blocks[0])
        l.tx = Traffic(blocks[1])
        var proof = l.want("pair", "proof")
        if (proof.text("t", 64) == "pair") {
            proof = pair(l, proof.value32(), blocks[3]) ?: return false
            key = blocks[2]
        }
        val secret = key ?: return false
        fun proofFor(side: String) = mac(secret, INFO + " $side".toByteArray() + transcript)
        if (!MessageDigest.isEqual(proofFor("pc"), decode(proof.text("mac", 64), 32))) return false
        synchronized(this) {
            if (l !in pending || link != null || clock() >= l.deadline) return false
            keys.keep(pc, pcName, PREFIX + hex(secret))
            pending.remove(l)
            pending.forEach { it.close() }
            pending.clear()
            asking = null
            link = l
            events.connected(pc, pcName, pcApp)
        }
        l.reply(JSONObject().put("t", "ready").put("mac", hex(proofFor("headset"))))
        return true
    }

    private class Traffic(bytes: ByteArray) {
        private val key = SecretKeySpec(bytes, "AES")
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private var seq = 0L

        fun crypt(mode: Int, header: ByteArray, input: ByteArray): ByteArray {
            if (seq >= 1L shl 32) throw IOException("link expired")
            val iv = ByteBuffer.allocate(12).putInt(0).putLong(seq++).array()
            cipher.init(mode, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(header)
            return cipher.doFinal(input)
        }
    }

    private inner class Link(val socket: Socket) {
        var reportedBusy = false
        var deadline = clock() + 30
        val reader = Thread({ one(this) }, "link in")
        var pc = ""
        lateinit var rx: Traffic
        lateinit var tx: Traffic
        private val queue = LinkedBlockingQueue<JSONObject>(400)
        @Volatile private var open = true
        private val input by lazy { socket.getInputStream().buffered() }
        private val output by lazy { socket.getOutputStream() }
        private val writer = Thread(::write, "link out")

        private fun timeout(until: Double) {
            val ms = ((until - clock()) * 1000).toInt()
            if (ms <= 0) throw SocketTimeoutException()
            socket.soTimeout = ms
        }

        fun greeting(): ByteArray {
            val raw = ByteArrayOutputStream()
            while (raw.size() <= MAX_HELLO) {
                if (input.available() == 0) timeout(deadline)
                when (val byte = input.read()) {
                    -1 -> throw IOException("closed")
                    10 -> return raw.toByteArray()
                    else -> raw.write(byte)
                }
            }
            throw IOException("greeting too long")
        }

        fun greet(m: JSONObject): ByteArray {
            val raw = m.toString().toByteArray()
            if (raw.size > MAX_HELLO) throw IOException("greeting too long")
            output.write(raw + 10.toByte())
            return raw
        }

        // The writer starts only after the last handshake reply.
        fun reply(m: JSONObject) {
            val bytes = m.toString().toByteArray()
            if (bytes.size !in 1..LONGEST) throw IOException("invalid record length")
            val header = ByteBuffer.allocate(4).putInt(bytes.size).array()
            output.write(header + tx.crypt(Cipher.ENCRYPT_MODE, header, bytes))
        }

        fun startWriter() = writer.start()

        fun send(m: JSONObject) {
            if (!queue.offer(m)) close()
        }

        fun whenIdle(m: JSONObject) = open && queue.isEmpty() && queue.offer(m)

        private fun write() {
            try {
                while (open) reply(queue.take())
            } catch (_: GeneralSecurityException) {
                close()
            } catch (_: IOException) {
                close()
            } catch (_: InterruptedException) {}
        }

        private fun read(size: Int, until: Double): ByteArray {
            val buffer = ByteArray(size)
            var at = 0
            while (at < size) {
                timeout(until)
                val n = input.read(buffer, at, size - at)
                if (n < 0) throw IOException("closed")
                at += n
            }
            return buffer
        }

        fun next(until: Double): JSONObject {
            val header = read(4, until)
            val size = ByteBuffer.wrap(header).int
            if (size !in 1..LONGEST) throw IOException("invalid record length")
            val raw = rx.crypt(Cipher.DECRYPT_MODE, header, read(size + 16, until))
            return JSONObject(String(raw, Charsets.UTF_8))
        }

        fun want(vararg types: String): JSONObject {
            val m = next(deadline)
            if (m.text("t", 64) !in types) throw IOException("unexpected message")
            return m
        }

        fun close() {
            open = false
            if (Thread.currentThread() !== reader) reader.interrupt()
            writer.interrupt()
            runCatching { socket.close() }
        }
    }

    companion object {
        const val PORT = 47290
        const val VERSION = 3
        private const val DISCOVERY_FIELD = "overlap"
        private const val DISCOVERY = 1
        private const val MAX_HELLO = 4096
        const val QUIET = 5.0
        const val ANSWER = 85.0
        /** No other question after a refusal, s. */
        private const val REFUSED = 10.0
        const val LONGEST = 1 shl 20
        const val BY_USER = "user"
        const val HIDDEN = "hidden"
        const val PREFIX = "v3:"
        private val INFO = "Overlap v3".toByteArray()
        private val random = SecureRandom()

        fun parse(s: String): JSONObject? =
            try {
                JSONObject(s)
            } catch (_: JSONException) {
                null
            }

        private fun JSONObject.value32(): ByteArray {
            val value =
                try {
                    Base64.getDecoder().decode(text("value", 44))
                } catch (_: IllegalArgumentException) {
                    throw IOException("invalid value")
                }
            if (value.size != 32) throw IOException("invalid value")
            return value
        }

        private fun coordinate(n: BigInteger) = n.toString(16).padStart(64, '0')

        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

        private fun decode(s: String, size: Int): ByteArray {
            if (s.length != size * 2 || s.any { it !in '0'..'9' && it !in 'a'..'f' })
                throw IOException("invalid hex")
            return ByteArray(size) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }

        private fun randomBytes(size: Int) = ByteArray(size).also { random.nextBytes(it) }

        fun secret(bytes: Int) = hex(randomBytes(bytes))

        private fun sha256(value: ByteArray) = MessageDigest.getInstance("SHA-256").digest(value)

        private fun mac(key: ByteArray, text: ByteArray) =
            Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(key, algorithm))
                doFinal(text)
            }
    }
}
