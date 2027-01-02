package io.github.haor.overlap

/** The boot clock advances during sleep. The awake clock stops. Both report nanoseconds. */
interface HeadsetSystem {
    fun bootNanos(): Long

    fun awakeNanos(): Long

    fun displayOn(): Boolean

    fun watchDisplay(off: () -> Unit)

    fun cameraPermission(): Boolean

    fun serviceDenied(error: RuntimeException): Boolean
}
