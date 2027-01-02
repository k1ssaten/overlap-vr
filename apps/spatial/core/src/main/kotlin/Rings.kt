package io.github.haor.overlap.core

/** A controller or tracker where SteamVR shows it, in the world of the head poses. */
class Device(val n: Int, val kind: String, val at: Move, val time: Double)

/** Sample times are on the headset clock, including any delay on the link. */
fun rings(devices: List<Device>, stage: Move, now: Double) =
    devices.mapNotNull { if (now - it.time in 0.0..0.5) stage * it.at else null }
