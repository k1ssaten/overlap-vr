package io.github.haor.overlap

import io.github.haor.overlap.core.ImageSize
import io.github.haor.overlap.core.OtherSystem
import io.github.haor.overlap.core.PendingSweep
import io.github.haor.overlap.core.Stored
import io.github.haor.overlap.core.exact
import java.io.File
import java.io.IOException

/** One offline measurement. All file operations run on the same worker as room.bin. */
internal class WaitingRoom(
    folder: File,
    private val system: String,
    private val image: ImageSize,
    private val room: File = File(folder, "room.bin"),
) {
    private val nextRoom = File(room.path + ".new")
    private val previous = File(folder, "previous.bin")

    private val file = File(folder, "pending.bin")
    private val part = File(folder, "pending.bin.new")

    // The user can open the app several times before the next measurement. Each time has to tell the reason.
    private val updated = File(folder, "system.updated")

    /** There was a measurement, and an update of the system has ended its use. */
    val outdated
        get() = updated.exists()

    /**
     * The room as [read] sees it. A room of no use is removed: another version of the app or of the
     * system can have other camera pictures. Only for the system the user has to know the reason.
     */
    fun <T : Any> readRoom(read: (Stored) -> T?): T? {
        if (!room.exists()) return null
        var other = false
        val result =
            try {
                Stored.read(room.readBytes(), image)?.let(read)
            } catch (e: OtherSystem) {
                other = true
                null
            }
        if (result == null) remove(room)
        if (other) outdate()
        return result
    }

    private fun outdate() {
        updated.createNewFile()
    }

    fun save(sweep: PendingSweep) {
        try {
            part.outputStream().use { sweep.write(it, system) }
            if (!part.renameTo(file)) throw IOException("cannot install the pending measurement")
            // If both files exist after a crash, room.bin is still the committed one.
            if (room.exists() && !room.renameTo(previous))
                throw IOException("cannot set aside the previous room")
            remove(updated)
        } finally {
            remove(part)
        }
    }

    /** A limited fit can be used now without displacing an exact room on the next start. */
    fun saveRoom(next: Stored): Boolean {
        val old = if (room.exists()) room else previous
        if (!next.known.exact && old.exists() && Stored.read(old.readBytes(), image)?.known?.exact == true) {
            if (old == previous && !previous.renameTo(room))
                throw IOException("cannot restore the previous room")
            clear()
            return false
        }
        try {
            nextRoom.writeBytes(next.bytes())
            if (!nextRoom.renameTo(room)) throw IOException("cannot install the room")
            clear()
            return true
        } finally {
            remove(nextRoom)
        }
    }

    fun load(): PendingSweep? {
        remove(nextRoom)
        if (room.exists()) {
            clear()
            return null
        }
        remove(part)
        if (!file.exists()) return null
        return try {
            file.inputStream().use { PendingSweep.read(it, system, image) }
        } catch (e: IOException) {
            remove(file)
            if (e is OtherSystem) outdate()
            if (previous.exists() && !previous.renameTo(room))
                throw IOException("cannot restore the previous room", e)
            throw e
        }
    }

    fun clear() {
        remove(file)
        remove(part)
        remove(previous)
        remove(updated)
    }

    private fun remove(f: File) {
        if (f.exists() && !f.delete()) throw IOException("cannot remove ${f.name}")
    }
}
