package io.github.haor.overlap

import android.os.SharedMemory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Shared memory that the SpatialML service gets for one call. */
object Shared {
    init {
        System.loadLibrary("handles")
    }

    // Other libraries in this process can also name regions. Keep our names private to this run.
    private val prefix = "overlap#${UUID.randomUUID()}#"
    private val count = AtomicInteger()
    /** Copies that the library has left behind and that were closed here. */
    val freed = AtomicInteger()

    /**
     * Fills a new region and lends it to [use]. The library copies the handle and forgets the copy.
     * Thousands of pictures would stay in memory, so the copy is found by its name and closed.
     */
    fun <R> lend(size: Int, fill: (ByteBuffer) -> Unit, use: (SharedMemory) -> R): R {
        val name = "$prefix${count.incrementAndGet()}#"
        try {
            return SharedMemory.create(name, size).use { m ->
                val b = m.mapReadWrite().order(ByteOrder.nativeOrder())
                try {
                    fill(b)
                } finally {
                    SharedMemory.unmap(b)
                }
                use(m)
            }
        } finally {
            freed.addAndGet(close(name))
        }
    }

    @JvmStatic private external fun close(name: String): Int

    /**
     * Number of shared regions and of graphics buffers that this process holds, and their bytes.
     */
    @JvmStatic external fun held(): LongArray?
}
