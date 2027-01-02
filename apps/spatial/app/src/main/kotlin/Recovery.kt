package io.github.haor.overlap

import io.github.haor.overlap.AnswerPublication.Companion.changeAnswer
import io.github.haor.overlap.AnswerPublication.Companion.jobs
import io.github.haor.overlap.AnswerPublication.Companion.readAnswer
import io.github.haor.overlap.Link.replies
import io.github.haor.overlap.core.Backdrops
import io.github.haor.overlap.core.Lookout
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Places
import io.github.haor.overlap.core.Pose
import io.github.haor.overlap.core.Recall
import io.github.haor.overlap.core.ReturnLog
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.TrackedFit

/**
 * Look for the known place with open cameras until it is back, see [Lookout]. This begins as soon as
 * the display is on. The networks load while the cameras must still stay closed.
 */
internal fun Hub.watch(world: String, task: Revisit, log: ReturnLog) {
    val began = epoch
    val first = task.search.result
    val begun = bootTime()
    val owner =
        object : Held {
            @Volatile var shown = false

            // A list that has come late can place the saved pictures without any camera.
            private fun open() =
                jobs.lookout.holds(bootTime(), missing) &&
                    owns(world, task) &&
                    jobs.sweep?.retry(Link.session, world, usableFit, replies.fits && !rechecking) != true

            override fun awake() = alive && epoch == began && room == world && mayUseCamera()

            override fun wanted() =
                !roomBusy &&
                    mayRecall &&
                    !Updates.pauseRecall &&
                    awake() &&
                    readAnswer { open() }

            override fun begins() {
                shown = true
                if (task.firstAllowed.isNaN()) task.firstAllowed = bootTime()
                if (first == null) progress("quiet")
            }

            override fun settle(search: Recall): Recall? {
                if (!wanted() || !camerasMayOpen()) return null
                return withAnswer {
                    if (!open()) return null
                    conclude(world, task, first, search, false, begun, log)
                    task.search.resume().takeIf { open() }
                }
            }

            override fun missed(pictures: Int, met: Boolean, body: Boolean) =
                withAnswer {
                    if (returns.revisit === task) task.missed(bootTime(), pictures, met, body)
                }

            override fun wallsMissed() {
                task.walls++
            }
        }
    if (!owner.wanted()) return
    var problem: String? = null
    try {
        jobs.beginWatch(task)
        val look =
            HeldLook(
                context,
                kit,
                brain,
                track,
                jobs.lookout,
                task.trigger,
                task.search,
                wallSurvey = task.survey.takeUnless { task.byMap },
                log,
                owner,
            )
        look.use {
            while (it.going) {
                if (owner.shown) recallSight = it.progress()
                Thread.sleep(25)
            }
        }
        problem = look.problem
        // The cameras are closed and both workers have joined. Use a stronger observation
        // already in flight without another exposure or a wait for the next wall.
        val previous = task.search
        val correction =
            if (problem != null) null
            else look.correction(previous)?.takeIf { owner.awake() && camerasMayOpen() }
        withAnswer {
            if (returns.revisit === task && missing) task.search = task.search.after(look.rest())
            else if (
                correction != null &&
                    epoch == began &&
                    owns(world, task) &&
                    task.search === previous &&
                    task.survey === archive.survey
            )
                conclude(world, task, previous.result, correction, false, begun, log)
        }
    } catch (e: Throwable) {
        if (e !is InterruptedException) problem = "$e"
        throw e
    } finally {
        jobs.endWatch(task, problem != null)
        recallSight = null
        if (owner.shown) {
            withAnswer { returns.tried(bootTime()) }
            if (first == null) progress("idle")
        }
        if (!jobs.lookout.lasts(bootTime())) note("recall: short looks from now on")
    }
}

internal fun Hub.recover(
    world: String,
    task: Revisit,
    pose: Pose,
    manual: Boolean,
    log: ReturnLog?,
) {
    fun wanted() =
        alive &&
            !roomBusy &&
            mayRecall &&
            (manual || !Updates.pauseRecall) &&
            room == world &&
            jobs.revisit === task &&
            mayUseCamera()
    if (!wanted() || !camerasMayOpen()) return
    if (task.search.result == null) brain.hold()
    var probes = true
    withAnswer {
        if (returns.revisit !== task) return
        probes = task.trigger.attempted(pose)
        if (task.firstAllowed.isNaN()) task.firstAllowed = bootTime()
    }
    val first = task.search.result
    val search = task.search.resume()
    val begun = bootTime()
    try {
        if (first == null) progress("quiet")
        val automatic = search.canPlace && !manual
        // Where the head was at the last picture. It can turn while the look waits for calm.
        var seenFrom = pose
        if (automatic && probes && !task.byMap) {
            val reader = Backdrops(search.rig)
            val probe = Places.Probe()
            try {
                val view = roomView(context, track, reader, ::wanted, probe)
                if (view == null) {
                    // The finder would get no better pictures now.
                    if (task.trigger.blank(pose)) return
                    seenFrom = track.now() ?: pose
                } else {
                    seenFrom = view.pose
                    task.trigger.saw(view.pose)
                    if (!wanted()) probe.stop("cancelled")
                    else {
                        probe.reason = "read"
                        search.room(reader.read(view), floor, probe)
                            ?: search.confirmMap(
                                task.survey.stationary,
                                mapFrame,
                                bootTime(),
                                probe,
                            )
                    }
                }
            } finally {
                note(probe.line(bootTime() - begun))
            }
        }
        // Only a failed room check needs the networks. A new room should not start
        // a continuous search merely because the user looks at a blank wall.
        var pictures = 0
        if (!automatic || task.trigger.tryStation(seenFrom, search)) {
            if (!wanted() || !camerasMayOpen()) return
            val finder =
                CameraMeasure(
                    context,
                    kit,
                    brain,
                    track,
                    null,
                    Sightings(search.rig),
                    true,
                    ::wanted,
                    ::camerasMayOpen,
                    search,
                )
            finder.use { m ->
                while (wanted() && !m.ended && bootTime() - begun < 20) {
                    recallSight = m.progress()
                    Thread.sleep(25)
                }
                note("recall: ${m.problem ?: m.report().first()}")
            }
            pictures = finder.finderPictures ?: return
        }
        if (!wanted() || !camerasMayOpen()) return
        withAnswer {
            if (!owns(world, task)) return
            log?.looked(pictures)
            task.missed(bootTime(), pictures, search.met, search.sawBody)
            conclude(world, task, first, search, manual, begun, log)
        }
    } finally {
        recallSight = null
        withAnswer { returns.tried(bootTime()) }
        if (first == null) progress("idle")
    }
}

/** False: another search, a change of world or of the list has overtaken this one. */
internal fun Hub.owns(world: String, task: Revisit) =
    jobs.revisit === task &&
        !roomBusy &&
        recoveryList.size >= 2 &&
        currentRoom() &&
        world == room &&
        (pc == null || mayRecall) &&
        task.survey.matches(recoveryList) &&
        cameraService

/** Publish what a look has found, or tell why not. Only [owns] permits this. */
internal fun Hub.conclude(
    world: String,
    task: Revisit,
    first: Recall.Result?,
    search: Recall,
    manual: Boolean,
    begun: Double,
    log: ReturnLog?,
): Unit = changeAnswer {
    val position = head ?: return
    val result = search.result
    if (search.conflict) {
        note("recall: a station is not where the survey had it")
        returns.conflict()
        keepRoom(task.survey.afterPush(search.pushedStation, Link.session.measurement))
        clearMeasurement()
        Link.invalidate(withdraw = true)
        return
    }
    if (first?.byRoom == true && result?.paired != true) {
        // One background check only. A lone outline must not replace the room.
        returns.end()
        fits.tracker?.keep?.ask(bootTime())
        return
    }
    if (result == null) {
        if (!manual) task.trigger.missed()
        // Commit only the geometry of an uncancelled first look.
        if (search.hasView) task.search = search.resume()
        return
    }
    if (result === first) return
    // Tracking or the measurement may have changed while the walls were compared.
    if (result.confirmedBy != null && (result.confirmedBy !== mapFrame || task.survey !== archive.survey))
        return
    val candidate = task.survey.place(world, result, recoveryList, at = bootTime())
    val old = fits.tracker
    val preferMap = old?.preferMap(task.survey.known, result, bootTime(), position) == true
    if ((preferMap || placingSweep || old?.keep?.needsRecall == true) && !result.paired) {
        // No placement was published. Keep the first burst and allow more room probes.
        task.search = search.resume(awaitPair = true)
        return
    }
    // After a gap the old places can be right, or wrong by any amount.
    val unsure = old != null && (old.keep.lost || old.checking)
    val far =
        unsure && candidate?.anotherWorld(checkNotNull(found), position, result.sd) == true
    fun rememberStation() {
        // A move detected by the cameras can be later than both the map and the collected views.
        if (far || archive.survey !== task.survey || archive.seen?.offline != null) return
        val views =
            if (!task.pairOnly && (task.search.canPlace || task.checkingRoom))
                search.extended(frameSince) { note(it) }
            else null
        task.survey.updated(result, mapFrame?.stationary, views)?.let(this::keepRoom)
    }
    if (
        !result.byRoom &&
            old != null &&
            unsure &&
            !old.keep.lost &&
            !old.provisional &&
            (!old.byMap || preferMap) &&
            !far &&
            candidate != null
    ) {
        // A lone body tells less than DriftTracker, which knows where to look.
        if (!result.exact && !old.byMap) return
        val off = candidate.unmoved(checkNotNull(found), position)
        if (off != null) {
            rememberStation()
            returns.end()
            old.unmoved(bootTime(), result.best.stations.first())
            sinceFit.watched()
            returns.saw(result.best.stations.size)
            Link.changed()
            note(
                "recall: the room did not move, off by %.0f mm, in %.2f s"
                    .format(1e3 * off, bootTime() - begun)
            )
            return
        }
    }
    if (preferMap) return
    returns.observed(task, search, result.paired)
    val pending = archive.seen?.takeIf { found == null && it.needsPlacement(world) }
    if (pending != null && !pending.placingIn(Link.session, world)) return
    if ((task.pairOnly || pending != null) && !result.paired) return
    if (candidate == null) return
    if (pending != null) {
        archive.place(pending, Link.session, bootTime()) { placed ->
            if (placed.until.isFinite())
                keepRoom(task.survey.updated(result, mapFrame?.stationary) ?: task.survey)
        }
    } else rememberStation()
    val f =
        if (far) {
            renameWorld("recall")
            candidate.moved(room, Move.NONE)
        } else candidate
    val k =
        TrackedFit(f, search.placed(result), bootTime(), position, result, tracking = sinceFit)
    if (result.byRoom) {
        // Keep the trigger's last pose. Only a later view of a station needs the finder.
        returns.foundByRoom(task, search)
        note("room found without networks in %.2f s".format(bootTime() - task.firstAllowed))
    }
    val count = if (result.exact) f.count.done else result.best.stations.size
    install(f, k, null, count, Tell.MEASURED, fromRecovery = true)
    log?.back(bootTime(), result)
    note("recovery accepted")
    if (result.paired) floorAgain(task.survey.floor + result.best.by.p[1])
    returns.saw(result.best.stations.size, result.paired)
    Link.changed()
    note(
        "recall%s: %d stations, %d ways, error %.0f mm in %.2f s"
            .format(
                if (result.exact) " by the surroundings" else "",
                locked,
                1 + f.others.size,
                k.keep.error(bootTime(), position) * 1000,
                bootTime() - begun,
            )
    )
}
