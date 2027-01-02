package io.github.haor.overlap

import io.github.haor.overlap.core.Find
import io.github.haor.overlap.core.ImageSize
import io.github.haor.overlap.core.Known
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.OtherSystem
import io.github.haor.overlap.core.Patch
import io.github.haor.overlap.core.PendingSweep
import io.github.haor.overlap.core.Pose
import io.github.haor.overlap.core.Rig
import io.github.haor.overlap.core.Shape
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.Stored
import io.github.haor.overlap.core.vec
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.math.cos
import kotlin.math.sin

internal fun waitingRoomChecks() {
    val image = ImageSize(1728, 1728, 1.0)
    val sight = Sightings(Rig.design(image))
    for (i in 0 until 28) {
        val pose = Pose(i * .25, Move.NONE.r, vec(.0, 1.55, .0), DoubleArray(3), DoubleArray(3))
        val points = FloatArray(22)
        for (j in 0..10) {
            points[2 * j] = (if (i < 14) 520f else 1070f) + if (j < 3) 0f else (26 * cos(j * Math.PI / 4)).toFloat()
            points[2 * j + 1] = 610f + if (j < 3) 0f else (26 * sin(j * Math.PI / 4)).toFloat()
        }
        val spots = sight.spots(i, pose, listOf(Find(.95f, points))) { _, x, y, w, h ->
            Patch(x, y, w, h, ByteArray(3 * w * h))
        }
        sight.take(spots, most = 0, lens = false)
    }
    val snapshot = PendingSweep(sight, 2, .05, 1.55)
    val folder = Files.createTempDirectory("offline-room").toFile()
    try {
        val disk = WaitingRoom(folder, "one", image)
        disk.save(snapshot)
        check(
            runCatching { WaitingRoom(folder, "updated", image).load() }.exceptionOrNull() is IOException
        )
        // The reason stays over a restart, until the next measurement.
        check(disk.load() == null && WaitingRoom(folder, "updated", image).outdated)
        disk.save(snapshot)
        check(!disk.outdated)
        val file = File(folder, "pending.bin")
        file.writeBytes(file.readBytes().copyOf(100))
        check(runCatching { disk.load() }.exceptionOrNull() is IOException)
        check(disk.load() == null && !disk.outdated)
        disk.save(snapshot)
        disk.clear()
        check(disk.load() == null && folder.listFiles()!!.isEmpty())
        replacements(folder, snapshot)
    } finally {
        folder.deleteRecursively()
    }
}

/** Simulate process death at each file boundary without an Android context. */
private fun replacements(folder: File, snapshot: PendingSweep) {
    val room = File(folder, "room.bin")
    val part = File(folder, "room.bin.new")
    val crops = File(folder, "pending.bin")
    val pending = File(folder, "pending.bin.new")
    val image = snapshot.sight.rig.image
    fun restart() = WaitingRoom(folder, "one", image)
    val bodies = listOf(Move.NONE, Move(Move.NONE.r, vec(.0, .0, 3.0)))
    val known = Known(Rig.design(image), Shape("box", DoubleArray(0)), bodies, DoubleArray(2), .0)
    fun stored(name: String, value: Known = known) =
        Stored(value, .0, 1.55, List(2) { emptyList() }, name)
    val first = stored("previous").bytes()
    val second = stored("new").bytes()
    check(restart().saveRoom(stored("previous")))
    // Exiting or crashing during the new capture has not replaced the old file.
    check(restart().load() == null && room.readBytes().contentEquals(first))
    pending.writeBytes(byteArrayOf(1))
    part.writeBytes(byteArrayOf(2))
    check(restart().load() == null && room.readBytes().contentEquals(first))
    check(!part.exists() && !pending.exists())
    val bad = PendingSweep(snapshot.sight, 1, .0, .0)
    check(runCatching { restart().save(bad) }.exceptionOrNull() is IOException)
    check(restart().load() == null && room.readBytes().contentEquals(first))
    // Two files can coexist until the room is removed. The room still wins at that point.
    crops.outputStream().use { snapshot.write(it, "one") }
    check(restart().load() == null && room.readBytes().contentEquals(first) && !crops.exists())
    // While the PC is absent the sweep takes priority, including across a restart.
    restart().save(snapshot)
    check(!room.exists() && restart().load()?.floor == snapshot.floor)
    part.writeBytes(second)
    pending.writeBytes(first)
    check(restart().load()?.floor == snapshot.floor)
    check(runCatching { restart().save(bad) }.exceptionOrNull() is IOException)
    check(restart().load()?.floor == snapshot.floor)
    restart().save(PendingSweep(snapshot.sight, 2, .12, 1.55))
    check(restart().load()?.floor == .12)
    val limited =
        Known(known.rig, known.shape, bodies, known.fat, .0, handSpread = .055)
    check(!restart().saveRoom(stored("limited", limited)))
    check(restart().load() == null && !crops.exists() && room.readBytes().contentEquals(first))
    check(!restart().saveRoom(stored("limited", limited)))
    restart().save(snapshot)
    // A matched new room wins even if the process dies before the old crops are removed.
    room.writeBytes(second)
    check(restart().load() == null && room.readBytes().contentEquals(second) && !crops.exists())
    restart().save(snapshot)
    check(restart().saveRoom(stored("new")))
    check(restart().load() == null && !crops.exists())
    check(restart().readRoom { it.answer } == "new" && !restart().outdated)
    // A system update ends the use of the room. Each start tells the reason until there is a new one.
    check(restart().readRoom<String> { throw OtherSystem() } == null && !room.exists())
    repeat(2) { check(restart().load() == null && restart().readRoom { it.answer } == null && restart().outdated) }
    check(restart().saveRoom(stored("limited", limited)) && !restart().outdated)
    check(restart().readRoom { it.answer } == "limited")
    // Another reason is not blamed on the system.
    room.writeBytes(second.copyOf(40))
    check(runCatching { restart().readRoom { it.answer } }.getOrNull() == null && !restart().outdated)
    room.delete()
}
