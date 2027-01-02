package io.github.haor.overlap

import io.github.haor.overlap.core.CameraRest
import io.github.haor.overlap.core.Exposure
import io.github.haor.overlap.core.Wake

private class Denied : RuntimeException()

private class PlayedSystem : HeadsetSystem {
    var now = 0L
    var slept = 0L
    var on = true
    var permitted = true
    var reading: () -> Unit = {}
    lateinit var off: () -> Unit

    override fun bootNanos() = now

    override fun awakeNanos() = now - slept

    override fun displayOn() = on.also { reading() }

    override fun watchDisplay(off: () -> Unit) {
        this.off = off
    }

    override fun cameraPermission() = permitted

    override fun serviceDenied(error: RuntimeException) = error is Denied || error is SecurityException
}

private class Headset {
    val system = PlayedSystem()
    val owner = Any()
    val outgoing = Any()
    val wake = Wake(CameraRest(display = 2.5, poses = 1.0))
    val notes = ArrayList<String>()
    val policy = CameraPolicy(system, wake, owner, outgoing, { true }, { false }, notes::add)

    init {
        policy.watchDisplay { notes.add("off") }
        policy.show()
    }

    fun ready() {
        synchronized(owner) { check(policy.startService(true)) }
        repeat(14) {
            system.now += 200_000_000L
            check(policy.awake())
            wake.pose(system.now * 1e-9)
        }
        check(policy.camerasMayOpen())
    }

    fun exposure() = Exposure(wake.epoch, { wake.epoch }, { true }, policy::cameraReady, policy::poseReady)
}

internal fun cameraPolicyChecks() {
    // A positive display answer can already be stale when the system returns it.
    Headset().run {
        ready()
        val picture = exposure()
        check(picture.submit {})
        val before = wake.epoch
        system.reading = {
            check(!Thread.holdsLock(wake) && !Thread.holdsLock(outgoing))
            system.on = false
            system.off()
        }
        check(!picture.submit { error("picture after screen-off") })
        check(wake.epoch == before + 1 && notes.takeLast(2) == listOf("off", "display off"))
        system.reading = {}
        system.on = true
        system.now += 100_000_000L
        check(policy.awake() && !policy.camerasMayOpen())
        repeat(14) {
            system.now += 200_000_000L
            wake.pose(system.now * 1e-9)
            check(policy.awake())
        }
        check(policy.camerasMayOpen())
        check(!picture.submit { error("old session after wake") })
    }
    Headset().run {
        ready()
        val before = wake.epoch
        system.now += 200_000_000L
        system.slept += 100_000_000L
        check(!policy.camerasMayOpen() && wake.epoch == before + 1)
        synchronized(outgoing) { check(runCatching { policy.awake() }.exceptionOrNull() is IllegalStateException) }
    }
    Headset().run {
        ready()
        val picture = exposure()
        system.reading = { system.permitted = false }
        check(!picture.submit { error("permission lost during the display query") })
        policy.checkPermission()
        system.permitted = true
        check(policy.alive && policy.noCamera && !policy.camerasMayOpen())
        check(notes.last() == "camera permission revoked")
    }
    Headset().run {
        ready()
        policy.hide()
        check(policy.mayUseCamera())
        system.now += 1_000_000_000L
        check(!policy.mayUseCamera())
        check(policy.promote(true) { error("repeat start in background") } == CameraPolicy.Start.KEEP)
        policy.requestService { throw Denied() }
        check(policy.cameraService && !policy.serviceUnavailable)
    }
    Headset().run {
        val calls = ArrayList<Boolean>()
        val result = policy.promote(true) { camera ->
            calls += camera
            if (camera) throw SecurityException("camera refused")
        }
        check(result == CameraPolicy.Start.TRACKING && calls == listOf(true, false))
        check(policy.promote(true) { throw Denied() } == CameraPolicy.Start.REFUSED)
        check(policy.serviceUnavailable && !policy.alive)
        val error = IllegalStateException("unexpected")
        check(runCatching { policy.requestService { throw error } }.exceptionOrNull() === error)
    }
}
