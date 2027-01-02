package io.github.haor.overlap

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

// T11. Both PCs have a key and receive a greeting. The second PC finishes first.
private class Peers : Host.Keys, Host.Events {
    val changes = LinkedBlockingQueue<String>()
    private val keys = listOf("a", "b").associateWith { Host.PREFIX + Host.secret(32) }

    override fun key(pc: String) = keys.getValue(pc)

    override fun keep(pc: String, name: String, key: String) = check(key == key(pc))

    override fun forget(pc: String): Boolean = error("unexpected removal")

    override fun allow(code: String, deadline: Double): String? = error("already paired")

    override fun outdated(app: Host.Old) {
        changes.add("old ${app.app}")
    }

    override fun connected(id: String, pc: String, app: String?) {
        changes.add("$id $app")
    }

    override fun closed() {
        changes.add("closed")
    }

    override fun message(type: String, m: JSONObject) = error(type)
}

// The PC side of link version 3, independent of the headset implementation.
private class PC(private val socket: Socket, private val id: String) : AutoCloseable {
    private val input = DataInputStream(socket.getInputStream().buffered())
    private var transcript = ByteArray(0)
    private val keys = ArrayList<ByteArray>()
    private var sent = 0L
    private var got = 0L

    private fun mac(key: ByteArray, m: ByteArray) =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, algorithm))
            doFinal(m)
        }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    private fun bytes(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun coordinate(v: BigInteger) = "%064x".format(v)

    private fun line(): ByteArray? {
        val b = ByteArrayOutputStream()
        while (true)
            when (val c = input.read()) {
                -1 -> return null
                10 -> return b.toByteArray()
                else -> b.write(c)
            }
    }

    fun greet(version: Int, busy: Boolean = false): JSONObject? {
        val request =
            JSONObject().put("t", "hello").put("v", version).put("id", id).put("name", id)
        if (busy) request.put("busy", true)
        socket.getOutputStream().write(request.toString().toByteArray() + 10)
        return line()?.let { JSONObject(String(it)) }
    }

    fun hello() {
        val own =
            KeyPairGenerator.getInstance("EC").run {
                initialize(ECGenParameterSpec("secp256r1"))
                generateKeyPair()
            }
        val public = own.public as ECPublicKey
        val first =
            JSONObject()
                .put("t", "hello")
                .put("v", 3)
                .put("id", id)
                .put("name", id)
                .put("app", "build-$id")
                .put("pub", "04" + coordinate(public.w.affineX) + coordinate(public.w.affineY))
                .toString()
                .toByteArray() + 10
        socket.getOutputStream().write(first)
        val second = checkNotNull(line())
        val reply = JSONObject(String(second))
        check(reply.optString("t") == "hello" && reply.get("known") == true)
        check(reply.optInt("v") == 3)
        val point = reply.optString("pub")
        val other =
            KeyFactory.getInstance("EC")
                .generatePublic(
                    ECPublicKeySpec(
                        ECPoint(
                            BigInteger(point.substring(2, 66), 16),
                            BigInteger(point.substring(66), 16),
                        ),
                        public.params,
                    )
                )
        val shared =
            KeyAgreement.getInstance("ECDH").run {
                init(own.private)
                doPhase(other, true)
                generateSecret()
            }
        transcript = MessageDigest.getInstance("SHA-256").digest(first + second + 10)
        val prk = mac(transcript, shared)
        repeat(2) {
            keys +=
                mac(
                    prk,
                    (keys.lastOrNull() ?: ByteArray(0)) +
                        "Overlap v3".toByteArray() +
                        (it + 1).toByte(),
                )
        }
    }

    private fun crypt(mode: Int, key: ByteArray, count: Long, head: ByteArray, b: ByteArray) =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            val iv = ByteBuffer.allocate(12).putInt(0).putLong(count).array()
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            updateAAD(head)
            doFinal(b)
        }

    fun read(): JSONObject? {
        val head = ByteArray(4)
        try {
            input.readFully(head)
        } catch (_: IOException) {
            return null
        }
        val b = ByteArray(ByteBuffer.wrap(head).int + 16)
        input.readFully(b)
        return JSONObject(String(crypt(Cipher.DECRYPT_MODE, keys[1], got++, head, b)))
    }

    fun finish(key: String) {
        val saved = bytes(key.removePrefix(Host.PREFIX))
        fun proof(side: String) =
            hex(mac(saved, "Overlap v3 $side".toByteArray() + transcript))
        val b = JSONObject().put("t", "proof").put("mac", proof("pc")).toString().toByteArray()
        val head = ByteBuffer.allocate(4).putInt(b.size).array()
        socket
            .getOutputStream()
            .write(head + crypt(Cipher.ENCRYPT_MODE, keys[0], sent++, head, b))
        val ready = checkNotNull(read())
        check(ready.optString("t") == "ready" && ready.optString("mac") == proof("headset"))
    }

    override fun close() = socket.close()
}

fun main() {
    val peers = Peers()
    val host = Host("headset", "JVM", HEADSET_VERSION, peers, peers, ::bootTime)
    val loop = InetAddress.getLoopbackAddress()
    // Supply accepted sockets on a private port. Never advertise a test headset on the LAN.
    val server = Host::class.java.getDeclaredField("server").apply { isAccessible = true }
    val accept =
        Host::class.java.getDeclaredMethod("accept", Socket::class.java).apply {
            isAccessible = true
        }
    server.set(host, Thread.currentThread())
    try {
        ServerSocket(0, 4, loop).use { listener ->
            fun connect(id: String): PC {
                val socket = Socket(loop, listener.localPort)
                socket.soTimeout = 3000
                accept.invoke(host, listener.accept())
                return PC(socket, id)
            }
            // The app with the lower version is the one to update. The PC asks again and again, the user is told once.
            for ((version, app) in listOf(2 to "PC", 2 to null, 4 to "headset", 4 to null)) connect("a").use { other ->
                val reply = checkNotNull(other.greet(version))
                check(reply.optString("t") == "hello" && reply.optInt("v") == 3)
                check(reply.optString("why") == "Please update the ${if (version < 3) "PC" else "headset"} app" && !reply.has("pub"))
                check(other.read() == null)
                check(peers.changes.poll() == app?.let { "old $it" })
            }
            connect("a").use { a ->
                a.hello()
                connect("b").use { b ->
                    b.hello()
                    b.finish(peers.key("b"))
                    check(peers.changes.poll() == "b build-b")
                    check(a.read() == null)
                    connect("a").use {
                        val reply = checkNotNull(it.greet(3, busy = true))
                        check(reply.optString("t") == "busy" && reply.optInt("v") == 3)
                        check(reply.data.size() == 2)
                    }
                    connect("a").use { check(it.greet(3) == null) }
                    check(peers.changes.isEmpty())
                    host.send(JSONObject().put("t", "s").put("room", "first"))
                    check(b.read()?.optString("room") == "first")
                }
            }
            check(peers.changes.poll(3, TimeUnit.SECONDS) == "closed")
            connect("a").use { a ->
                a.hello()
                a.finish(peers.key("a"))
                check(peers.changes.poll() == "a build-a")
            }
            check(peers.changes.poll(3, TimeUnit.SECONDS) == "closed")
            check(peers.changes.isEmpty())
        }
    } finally {
        server.set(host, null)
        host.stop()
    }
}
