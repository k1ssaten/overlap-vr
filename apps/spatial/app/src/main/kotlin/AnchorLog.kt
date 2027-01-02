package io.github.haor.overlap

import io.github.haor.overlap.core.AnchorBaseline
import io.github.haor.overlap.core.AnchorBaseline.Companion.difference
import io.github.haor.overlap.core.AnchorBaseline.Observation
import io.github.haor.overlap.core.AnchorTrial
import io.github.haor.overlap.core.Live
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Shape
import io.github.haor.overlap.core.norm
import io.github.haor.overlap.core.sub
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun AnchorBaseline.corrected(
    owner: Found?,
    expected: Found,
    next: Found,
): AnchorBaseline? {
    if (owner !== expected) return null
    val places =
        stations.zip(next.stations) { old, updated ->
            AnchorBaseline.Station(old.id, old.kind, old.listed, updated.at)
        }
    return withStations(places, next.uncertain, next.bodies.firstOrNull()?.shape?.name)
}

/** A one-way observer. Even SDK and Binder waits run outside the pose, solver and link threads. */
internal object AnchorLog {
    private val file
        get() = File(Hub.context.noBackupFilesDir, "anchor-baseline.bin")

    private class Reference(val source: String, val by: Move?, val head: Move)

    @Volatile private var stage: AnchorSlot.Stage? = null
    private var reader: AnchorReader? = null
    private var base: AnchorBaseline? = null
    private var original: Found? = null
    private var worldSince = 0.0
    private var timer: Job? = null
    private var reference: Reference? = null
    private val observations = ArrayList<Observation>()
    private val scope = CoroutineScope(Dispatchers.IO)
    private val events = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        events.trySend {
            if (Hub.context.anchorStopFile().exists()) return@trySend
            val saved = AnchorBaseline.load(file, Hub::note) ?: return@trySend
            // The process can die after replacing the slot but before saving the new trial.
            val id = saved.id
            if (id == null || AnchorSlot.holds(id)) base = saved
            else {
                Hub.note("anchor baseline no longer matches slot")
                if (!file.delete()) Hub.note("anchor baseline cleanup failed")
            }
        }
        scope.launch {
            for (event in events) {
                try {
                    event()
                } catch (e: Throwable) {
                    if (e !is Exception && e !is LinkageError) throw e
                    // Vendor errors can include anchor and map IDs.
                    Hub.note("anchor observation failed")
                }
            }
        }
    }

    fun stage(world: String, by: Move?, at: Double) {
        stage = by?.let { AnchorSlot.Stage(world, it, at) }
    }

    fun stop() {
        events.trySend {
            timer?.cancel()
            reader?.close()
            reader = null
        }
    }

    private suspend fun read(
        id: UUID?,
        survey: Boolean,
        world: String,
        since: Double,
    ): AnchorSample {
        if (anchorHead(world) == null) return AnchorSample("no-head")
        if (Hub.context.anchorStopFile().exists()) return AnchorSample("stopped")
        val worker = reader ?: AnchorReader(Hub.context).also { reader = it }
        val sample = worker.sample(id, survey)
        val head = anchorHead(world) ?: return sample
        // The first read after binding or creating a UUID can outlast a head sample.
        if (
            sample.row != null &&
                (sample.status == "missing" || !sample.row.fresh(since, head.t, bootTime()))
        ) {
            delay(400)
            if (anchorHead(world) == null) return AnchorSample("no-head")
            return worker.sample(id, survey)
        }
        return sample
    }

    /** Keep the same layout and order checks for a fit read from disk. */
    private fun between(first: AnchorBaseline, next: Found): Move? {
        if (original === next) return Move.NONE
        if (first.uncertain || next.uncertain) return null
        val fit =
            original
                ?: Found(
                    first.room,
                    first.stations.map { Station(it.id, it.kind, it.at) },
                    list = first.stations.map { Station(it.id, it.kind, it.listed) },
                )
        val shape = first.shape?.let { Shape(it, DoubleArray(0)) }
        if (!fit.fits(next.list, shape)) return null
        return first.between(next.stations.associate { it.id to it.at })
    }

    fun measured(fit: Found) {
        val head = anchorHead(fit.room) ?: return
        val measuredMs = System.currentTimeMillis()
        events.trySend {
            if (fit.room != Hub.room || !alive) return@trySend
            if (Hub.context.anchorStopFile().exists()) {
                Hub.note("anchor reader disabled")
                return@trySend
            }
            val previous = base
            if (previous != null) {
                // The timer may not have fired yet. Finish the old read before removing its UUID.
                val truth = answer("survey", between(previous, fit), head)
                if (!observe(previous, fit.room, worldSince, truth)) return@trySend
                if (!Hub.inRoom || anchorHead(fit.room) == null) return@trySend
            }
            fun current() =
                stage?.takeIf {
                    it.world == fit.room &&
                        Hub.room == fit.room &&
                        bootTime() - it.at in 0.0..0.12 &&
                        anchorHead(fit.room) != null
                }
            val slot =
                try {
                    AnchorSlot.replace(fit, ::current)
                } catch (e: Throwable) {
                    if (e !is Exception && e !is LinkageError) throw e
                    Hub.note("anchor SDK unavailable")
                    null
                }
            // Keep a working trial if Stage went away before the old anchor was removed.
            val oldId = previous?.id
            if (slot == null && oldId != null && AnchorSlot.holds(oldId)) return@trySend
            // Once the slot changes we must retire its trial, even if tracking has stopped.
            timer?.cancel()
            base = null
            original = null
            if (anchorHead(fit.room) == null) return@trySend
            val sample = read(slot?.id, true, fit.room, fit.at)
            val now = anchorHead(fit.room) ?: return@trySend
            val row = sample.row?.takeIf { it.fresh(fit.at, now.t, bootTime()) }
            val anchor = slot?.let { row?.joined(now.local, it.inWorld) }
            val global = row?.global
            val check =
                if (slot != null && global != null) {
                    val place = Move(matrix(now.q), now.p)
                    val fromLocal = row.local?.let { now.local?.back()?.times(it) }
                    " stageGap=${difference(global,slot.inWorld,place)} pairGap=${difference(fromLocal,global,place)}"
                } else ""
            val control = row?.stationary
            Hub.note(
                "anchor baseline ${sample.status} joined=${anchor != null} map=${control != null}$check"
            )
            val stations =
                fit.stations.zip(fit.list) { placed, listed ->
                    AnchorBaseline.Station(placed.id, listed.kind, listed.at, placed.at)
                }
            original = fit
            base =
                AnchorBaseline(
                        fit.room,
                        stations,
                        fit.uncertain,
                        fit.bodies.firstOrNull()?.shape?.name,
                        slot?.id,
                        AnchorTrial(anchor, control),
                        measuredMs,
                    )
                    .also { it.save(file, Hub::note) }
            schedule(fit.room, fit.at, false)
        }
    }

    /** Update the measured places in event order, without sampling or replacing the anchor. */
    fun corrected(expected: Found, next: Found) {
        events.trySend {
            val old = base ?: return@trySend
            val updated = old.corrected(original, expected, next) ?: return@trySend
            val moved =
                updated.stations.indices.maxOf {
                    norm(sub(updated.stations[it].at.p, old.stations[it].at.p))
                }
            original = next
            base = updated
            updated.save(file, Hub::note)
            Hub.note("anchor baseline corrected by up to %.1f mm".format(Locale.ROOT, moved * 1000))
        }
    }

    fun world(world: String) {
        val since = bootTime()
        events.trySend { if (base != null && world == Hub.room) schedule(world, since, true) }
    }

    private fun schedule(world: String, since: Double, changed: Boolean) {
        timer?.cancel()
        worldSince = since
        observations.clear()
        reference = null
        val survey = base ?: return
        timer =
            scope.launch {
                val times =
                    if (changed) listOf(1, 2, 5, 10, 20, 60, 120, 180) else listOf(60, 120, 180)
                for (seconds in times) {
                    delay(((since + seconds - bootTime()) * 1000).toLong())
                    events.trySend {
                        if (alive && world == Hub.room && base === survey)
                            observe(survey, world, since)
                    }
                }
            }
    }

    private suspend fun observe(
        survey: AnchorBaseline,
        world: String,
        since: Double,
        truth: Reference? = reference,
    ): Boolean {
        val sample = read(survey.id, false, world, since)
        if (world != Hub.room || !alive) return false
        val head = anchorHead(world)
        val row = sample.row
        val at = "%.2fs".format(Locale.ROOT, (row?.end ?: bootTime()) - since)
        val map = survey.sameMap(row)?.toString() ?: "unknown"
        val line = "anchor +$at ${sample.status} sameMap=$map"
        if (row == null || head == null || !row.fresh(since, head.t, bootTime())) {
            Hub.note(line + if (row == null) "" else " stale")
            return false
        }
        val observation = survey.observe(row, head.local, at, System.currentTimeMillis())
        val guess = observation.guess
        val place = Move(matrix(head.q), head.p)
        val state =
            when {
                guess.unchanged -> " unchanged"
                row.global != null && guess.anchor == null -> " unjoined"
                else -> ""
            }
        Hub.note(
            "$line$state shift=${difference(guess.anchor,Move.NONE,place)} mapShift=${difference(guess.map,Move.NONE,place)}"
        )
        if (truth != null) compare(observation, truth) else observations += observation
        return true
    }

    fun recalled(survey: Found, world: String, by: Move) {
        val head = anchorHead(world) ?: return
        events.trySend {
            val first = base ?: return@trySend
            if (world != Hub.room || !first.restored && world == first.room) return@trySend
            val truth = answer("recall", between(first, survey)?.let { by * it }, head)
            observe(first, world, worldSince, truth)
        }
    }

    private fun answer(source: String, by: Move?, head: HeadPose): Reference {
        val truth = Reference(source, by, Move(matrix(head.q), head.p))
        // An ambiguous survey cannot identify the frame of the pending observations.
        if (by == null) return truth
        reference = truth
        for (observation in observations) compare(observation, truth)
        observations.clear()
        return truth
    }

    private fun compare(observation: Observation, truth: Reference) {
        Hub.note(observation.compare(truth.source, truth.by, truth.head))
    }
}
