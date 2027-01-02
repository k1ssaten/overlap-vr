package io.github.haor.overlap

import io.github.haor.overlap.core.Advice
import io.github.haor.overlap.core.Aim
import io.github.haor.overlap.core.Cue
import io.github.haor.overlap.core.Gaze
import io.github.haor.overlap.core.Glimpses
import io.github.haor.overlap.core.Guide
import io.github.haor.overlap.core.Hint
import io.github.haor.overlap.core.Live
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Progress
import io.github.haor.overlap.core.ReadingTime
import io.github.haor.overlap.core.Sightings
import io.github.haor.overlap.core.Step
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.Way
import io.github.haor.overlap.core.conflictingStation
import io.github.haor.overlap.core.way
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** The guide of one visit, with all that it measures. It can need several sessions of the cameras. */
internal class RoomGuide(
    private val visit: RoomVisit,
    private val card: RoomCard,
    private val room: RoomView,
    private val result: RoomResult,
) {
    private var ring = Glimpses(Hub::note)
    private var ringWorld = Hub.room

    @Volatile private var undo: Removal? = null

    fun undoRemoval(item: Removal) {
        if (item === card.removal && item.canUndo(bootTime())) undo = item
    }

    /** A retry card ends this visit. Keep only the pictures that can be resumed on exit. */
    private class Retry(val world: String, val sight: Sightings?)

    /** The looks that the user wants after the answer. Null: a few more seconds at any station. */
    private class Wish(val goal: Int?)

    private var retry: Retry? = null
    /** What the user has asked for when the cameras were closed already. */
    private var wanted: Wish? = null

    /** The card tells how to begin anew. Nothing more is measured in this visit. */
    val over
        get() = retry != null

    /** Restart after a change of room, list or camera availability. */
    suspend fun measure(): Boolean {
        if (visit.start.paused) return false
        // A short interruption can bring the answer back before cameras are allowed again.
        fun known() = (visit.start.answered || visit.reason == Visit.Reason.CHECK) && Hub.relyingOnMap
        if (known()) return true
        if (visit.start.complete && Hub.waitingForList && !Hub.resumeGuide) return result.awaitList(Hub.room)
        val session = Link.session
        val list = session.measurement ?: Play.layout.takeIf { it.size >= 2 }
        // The networks can load before that. Only the display and the tracking free the cameras.
        if (!Hub.camerasMayOpen()) {
            room.empty()
            card.say = cameraWords(Hub.serviceUnavailable, Hub.noCamera, Hub.lost)
            return false
        }
        fun waits() = visit.scope.isActive && !visit.start.paused && !known() && Hub.camerasMayOpen()
        if (!cameraTurns.measure(::waits)) return false
        val world = Hub.room
        var survey: Session? = null
        var restart = false
        try {
            if (ringWorld != world) {
                ringWorld = world
                ring = Glimpses(Hub::note)
            }
            if (Hub.holdsExact && Hub.found?.room == world)
                ring.remembered = Hub.knownBodies().map { it.at.p }
            val previous = Hub.resume(world, visit.start)
            val sight = previous ?: Hub.sightings()
            survey = Session(world, list, sight, previous != null, session)
            survey.log("begins")
            wanted = null
            if (!visit.scope.isActive || Hub.room != world || !Hub.camerasMayOpen()) return false
            val measurement =
                newMeasure(
                    visit.context,
                    Hub.kit,
                    Hub.brain,
                    list,
                    sight,
                    quiet = false,
                    wanted = { visit.scope.isActive },
                )

            measurement.use {
                try {
                    if (!survey.measure(it)) {
                        restart = visit.scope.isActive && retry == null
                        return false
                    }
                } finally {
                    room.stand?.stopEyes()
                    ring.pause()
                    room.focus.clear()
                    if (visit.finishedByUser && !visit.start.answered && retry == null && card.removal == null)
                        survey.finishByHand(it)
                    card.removal = null
                    survey.open?.invoke()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            survey?.end = "given up (${e.javaClass.simpleName})"
            throw e
        } finally {
            try {
                // A growing list may restart the cameras after an initial pair was saved.
                Hub.finishCapture(world, survey?.unfinished?.takeIf { !visit.start.complete || restart })
            } finally {
                cameraTurns.end()
            }
            survey?.ended()
        }
        if (survey.list == null) {
            if (!result.awaitList(world)) return false
            if (Hub.sweepStorage != SweepStorage.PREVIOUS) Hub.note("measurement accepted")
            visit.start.answered = true
        }
        // Give the picture a moment, with the text of the end. The lines turn white when the PC
        // agrees.
        val until = bootTime() + 2.5
        while (bootTime() < until) {
            delay(60)
            if (Hub.room != world || !result.measured()) return false
            result.doneText()
            if (survey.sight.unverified && result.confirmed())
                card.say = card.say?.copy(more = R.string.camera_refine)
            result.showAnswer(result.confirmed(), survey.unlisted)
        }
        return true
    }

    /** Only this camera session owns the reading interval, chimes and layout changes. */
    private inner class Session(
        private val world: String,
        var list: List<Station>?,
        sight: Sightings,
        private val resumed: Boolean,
        private var session: StationSession,
    ) {
        var end = "exit"

        fun log(event: String) {
            Hub.note(
                "measurement $event button=${visit.start.action.name.lowercase()} ${session.summary(bootTime())}"
            )
        }

        fun ended() {
            val reason =
                when {
                    !Hub.awake() -> "display off"
                    Hub.lost -> "lost"
                    visit.finishedByUser -> "finished by user"
                    Hub.room != world -> "world changed"
                    else -> end
                }
            log("ends ($reason)")
        }

        /** The pictures and the lens. A first visit can end with a better lens. */
        var sight = sight
            private set

        var unfinished = sight.takeIf { it.groups > 0 }
            private set

        private var guide = Guide(list?.let(::layoutOf), ring, firstLens = !sight.seasoned)
        private var shown = emptyList<Target>()
        var unlisted = emptyList<Target>()
            private set
        private var editable = false
        private val sounded = HashSet<Int>()
        private val filled = HashSet<Int>()
        private val reading = ReadingTime<Say>()
        private var aiming = Double.NaN
        private var released = Double.NaN
        private var standing = Double.NaN
        private var advice: Advice.Action? = null
        private var found = 0
        private var lastLean: Lean? = null
        private var more = MoreProgress()
        private var started = false
        /** The guide is complete, and the last calculation goes on without pictures. */
        private var ending: Cue? = null
        private var readyAt = .0
        /** The cameras go on until then, because the user wants another look after the answer. */
        private var extraUntil = Double.NaN
        private var wish = wanted.takeIf { Hub.found != null }
        /** So many complete looks end the extra time. Null: a look at any station is welcome. */
        private var goal = wish?.goal
        /** Logs what the answer still lacks. Null when there is nothing to tell. */
        var open: (() -> Unit)? = null
            private set

        suspend fun measure(m: Measure): Boolean {
            editable = visit.reason == Visit.Reason.MEASURE && m is CameraMeasure
            val begun = bootTime()
            var told = begun
            val steady = SteadyCount()
            result.expect()
            if (unfinished == null) {
                card.part = .0
                card.progress = Count(0, list?.size ?: 0, list != null)
                room.drawing.picture = null
            }
            readyAt = begun
            while (visit.scope.isActive) {
                delay(90)
                val remove = room.focus.request
                if (remove != null) {
                    if (stopped(m) || edit(remove, m)) return false
                    continue
                }
                // The answer from before the extra look stays, whatever ends that look.
                val answered = (wish != null || goal != null) && Hub.found != null
                m.problem?.let { if (answered) return true else throw IllegalStateException(it) }
                session = Link.session
                if (stopped(m)) return answered
                val current = session.forVisit(list)?.ifEmpty { Play.layout } ?: continue
                // A first station can arrive while a sweep is in progress. Keep the cameras
                // open for the others instead of ending the visit on a partial list.
                val before = list
                updateList(current, m)
                if (ending != null && list !== before) {
                    // The pictures are kept. Another list needs the guide again.
                    end = "list changed"
                    unfinished = sight
                    return false
                }
                val inWorld = readyPose(m, begun) ?: continue
                val now = m.progress()
                guide.held = Hub.holdsExact
                val previous = guide.finish
                val time = bootTime()
                val gaze = if (ending == null) room.stand?.gaze(time, inWorld) else null
                val next = ending ?: guide.next(time, inWorld, now, m.excluded(), gaze)
                unlisted = guide.unlisted(inWorld, now)
                if (ending == null) guide.glimpses.retried?.let(sight::readmit)
                // A replacement can have the same number of stations as the refuted pair.
                if (ending == null && previous?.progress?.refuted == true) more = MoreProgress()
                // The wish came from the last session. Its time begins when this one is ready.
                if (wish != null && extraUntil.isNaN()) lookFor(goal)
                // Before complete(): that one can close the cameras, and this look needs them.
                if (ending == null && extraUntil.isFinite() && Hub.found != null) {
                    // Keep the saved answer until another complete, steady one can replace it.
                    if (bootTime() < extraUntil && looksOn(next, inWorld, gaze)) continue
                    if (next.step != Step.DONE) {
                        unfinished = null
                        break
                    }
                }
                val selected = guide.finish?.progress ?: now
                if (ending == null && next.step == Step.DONE && selected.refuted) continue
                val unsure = next.step == Step.RETRY && next.hint == Hint.UNSURE
                val closing = list != null && (next.step == Step.DONE || unsure)
                val final = if (closing) m.complete(if (unsure) null else selected) else null
                val waits = closing && final == null
                if (waits && !unsure && !visit.start.complete) {
                    // Closing the room during the last lens fit must keep the finished pair.
                    Hub.keep(world, sight, next, m.surroundings() ?: sight.backdrops)
                }
                if (waits) ending = next
                // All stations stay complete, and the text says that this is being confirmed.
                val p = final?.progress ?: if (waits) selected else now
                final?.sight?.let {
                    if (it !== sight) unlisted = guide.unlisted(inWorld, p)
                    sight = it
                }
                val cue =
                    when {
                        waits -> Cue(Step.HOLD, next.targets, Way.AHEAD, null, Hint.NONE)
                        unsure ->
                            final?.progress?.let { guide.reconsider(time, inWorld, it) } ?: next
                        final != null && guide.finish != null &&
                            (selected.refuted || conflicts(p)) ->
                            Cue(Step.RETRY, next.targets, Way.AHEAD, null, Hint.UNSURE)
                        else -> next
                    }
                unfinished = sight.takeIf { keepPictures(cue) }
                if (cue.step == Step.RETRY) {
                    val n = awaitingCorrection(cue)
                    val rejected = list
                    if (n >= 2 && rejected != null)
                        Hub.keep(world, sight, cue, m.surroundings() ?: sight.backdrops, rejected)
                    visit.publishStep {
                        Hub.progress("idle")
                        retry = Retry(world, unfinished)
                        unfinished = null
                    }
                    Hub.note("fault hs.guide.${cue.hint.name.lowercase()}")
                    end = "given up (${cue.hint})"
                    room.empty()
                    card.say = stoppedWords(cue, Link.listed)
                    return false
                }

                if (cue.canFinish) savePair(cue, m)
                // Alternating finder boxes can keep HOLD on screen without adding a single view.
                if (list == null && more.idle(bootTime(), cue.targets)) {
                    end = "finished after pause"
                    break
                }
                Play.follow(cue)
                val listed = list
                val parts = visit.publishStep(world) { Hub.progress(cue, listed, p) } ?: return false
                if (listed != null && p.stations.isNotEmpty()) noteBars(parts, begun)
                open = { report(m, cue, p, parts) }.takeIf { cue.step != Step.DONE }
                // An open look in the first place gets a ring, and a ring asks for the look.
                // With an answer in hand the state of the solver must not change the page. Which open
                // station is meant, the ring says, see Guide.display.
                present(if (waits) cue.settled() else cue.optional(inWorld), inWorld, gaze)
                // The cameras are closed. Do not ask to keep looking.
                if (waits) card.say = Say(R.string.checking)
                card.part = cue.targets.firstOrNull()?.part ?: .0
                card.progress = steady.at(bootTime(), countOf(cue.targets, list?.size))
                val whole = cue.targets.count { it.outlined && it.part >= 1 }
                if (whole > 0 && cue.step != Step.DONE && sounded.add(whole)) Chime.MEASURED.play()
                if (cue.step == Step.DONE || bootTime() - told > 20) {
                    told = bootTime()
                    report(m, cue, p, parts)
                }
                if (cue.step == Step.DONE && listed != null) {
                    if (answered && goal == null && !Hub.improvedBy(p)) {
                        Hub.note("the longer look does not improve the answer")
                        unfinished = null
                        break
                    }
                    val around = m.surroundings() ?: sight.backdrops
                    if (!Hub.answer(world, listed, p, sight, around, bodiesOf(p, cue.targets))) {
                        // Let the running solver apply the new list to these pictures.
                        if (listed !== visit.currentList) continue
                        if (answered) {
                            unfinished = null
                            break
                        }
                        Hub.note("fault hs.fit_rejected")
                        end = "given up (fit not accepted)"
                        unfinished = sight
                        return false
                    }
                    end =
                        if (whole < listed.size) "finished after pause"
                        else "finished automatically"
                    if (!answered) Hub.note("measurement accepted")
                    visit.start.answered = true
                    visit.publishStep(world) { Hub.progress("done", listed) }
                    // Once after the first answer, and again after each further station.
                    val news =
                        extraUntil.isNaN() ||
                            whole < listed.size && goal?.let { whole >= it } == true
                    val offeredAt = bootTime()
                    if (
                        news &&
                            (listed.size == 2 || whole == listed.size) &&
                            visit.reason == Visit.Reason.MEASURE &&
                            whole >= 2 &&
                            result.offerFinish(world, listed.size, m, unlisted)
                    ) {
                        goal = (whole + 1).takeIf { onward(cue, inWorld) != null }
                        // The cameras are closed after the last calculation. Start them again.
                        if (ending != null) {
                            unfinished = sight
                            wanted = Wish(goal)
                            return false
                        }
                        lookFor(goal)
                        continue
                    }
                    if (room.focus.request != null) continue
                    if (bootTime() - offeredAt >= RoomResult.OFFER) end = "finished after pause"
                    // The list can grow while the completion card is up or the cameras close.
                    if (visit.currentList.size > listed.size) {
                        end = "list grew"
                        unfinished = sight
                        return false
                    }
                    break
                }
            }
            return true
        }

        /**
         * Keep the old solver private during Undo. It can finish a batch, but the guide cannot
         * publish it. At commit, take the surviving views including those five seconds.
         */
        private suspend fun edit(choice: StationChoice, m: Measure): Boolean {
            room.focus.clear()
            val selected = choice.selected(shown + unlisted) ?: return false
            val at = selected.at.p
            val before = sight
            val old = guide
            val left = shown - selected
            val beside = unlisted - selected
            val step = if (left.any { it.part >= 1 }) Step.OTHER else Step.FIND
            val cue = Cue(step, left, Way.AHEAD, null, Hint.NONE)
            val marks = left.filter { it.outlined && it.part >= 1 }
            val saved = card.progress
            // Without a picture the card would leap to where it waits for the first pose.
            fun show(): Boolean {
                val frame = room.drawing
                val stage = frame.stage ?: return false
                val h = room.head ?: return false
                if (frame.world != world) return false
                frame.picture =
                    Picture(
                        h,
                        marks.map { it.inStage(stage) },
                        stage = stage,
                        aim = Aim.FREE,
                        removed = stage * choice.place,
                        unlisted = beside.map { it.inStage(stage) },
                    )
                return true
            }
            if (!show()) room.drawing.picture = null
            // Taking down an independent outline does not withdraw a listed answer.
            val restore =
                if (selected in unlisted) null
                else {
                    visit.publishStep(world) {
                        val restore = Hub.withdrawStation(visit.start, at)
                        Hub.progress(
                            cue,
                            null,
                            Progress(Live.Phase.LOOKING, emptyList(), emptyList(), false),
                        )
                        restore
                    } ?: return true
                }
            val item = Removal(choice.number, bootTime())
            card.removal = item
            Hub.note("aim removed by hand")
            guide = old.without(at, (left + beside).map { it.at.p })
            ring = guide.glimpses
            unfinished = before.without(at, choice.eye)
            open = null
            reading.clear()
            card.progress = countOf(left, list?.size)
            card.part = .0
            card.say =
                Say(if (step == Step.FIND) R.string.find else R.string.other_more, R.string.aim_ring)
            while (visit.scope.isActive && !stopped(m)) {
                if (undo === item) {
                    undo = null
                    if (restore != null) visit.publishStep(world, restore) ?: return true
                    guide = old
                    ring = old.glimpses
                    unfinished = before
                    card.progress = saved
                    card.removal = null
                    Hub.note("aim undone")
                    return false
                }
                if (!item.canUndo(bootTime())) break
                show()
                delay(50)
            }
            card.removal = null
            if (stopped(m)) return true
            sight = before.without(at, choice.eye)
            unfinished = sight
            shown = left
            unlisted = beside
            more = MoreProgress()
            found = left.count { it.outlined }
            sounded.clear()
            filled.clear()
            advice = null
            aiming = Double.NaN
            standing = Double.NaN
            lastLean = null
            wish = null
            goal = null
            extraUntil = Double.NaN
            // FirstLens closed the cameras. The ordinary restart path checks Wake and
            // the tracking world again before a new session can open.
            if (ending != null) return true
            m.replace(sight)
            return false
        }

        private fun lookFor(goal: Int?) {
            if (goal == null) card.say = Say.again else reading.clear()
            extraUntil = bootTime() + if (goal == null) 4.0 else RoomResult.OFFER
        }

        // Apply the same veto as the late solver. A missing station alone is no disagreement.
        private fun conflicts(p: Progress): Boolean {
            val bad = sight.conflictingStation(guide.layout ?: return false) ?: return false
            return sight.misplaced(p) != bad
        }

        /** Finish cancels the guide. The closed survey can still improve this fit afterwards. */
        fun finishByHand(m: Measure) {
            val saved = guide.finish ?: return
            val listed = list ?: return
            if (
                listed !== visit.currentList || stopped(m) ||
                    !saved.progress.trackable || conflicts(saved.progress)
            )
                return
            val around = m.surroundings() ?: sight.backdrops
            val bodies = bodiesOf(saved.progress, saved.cue.targets)
            if (Hub.answer(world, listed, saved.progress, sight, around, bodies)) {
                visit.start.answered = true
                unfinished = null
                Hub.note("measurement accepted")
            }
        }

        /** The extra look goes on. False: it has ended, or the answer can be made anew. */
        private fun looksOn(cue: Cue, inWorld: Move, gaze: Gaze?): Boolean {
            val enough = goal
            if (enough == null) {
                result.showAnswer(result.confirmed(), unlisted, editable)
                return true
            }
            if (cue.step == Step.RETRY) return false
            val whole = cue.targets.count { it.outlined && it.part >= 1 }
            if (whole >= enough && sounded.add(whole)) Chime.MEASURED.play()
            val next = onward(cue, inWorld)
            if (next == null || cue.step == Step.DONE && whole >= enough) return false
            Play.follow(next)
            present(next, inWorld, gaze)
            card.part = next.targets.firstOrNull()?.part ?: .0
            card.progress = countOf(next.targets, list?.size)
            return true
        }

        private fun Cue.settled() =
            Cue(step, targets.sortedByDescending { it.part }, way, walk, hint)

        private fun updateList(current: List<Station>, m: Measure) {
            val next = current.takeIf { it.size >= 2 }
            if (list === next) return
            Hub.note("the PC has told ${current.size} stations")
            list = next
            more = MoreProgress()
            reading.clear()
            guide.layout = next?.let(::layoutOf)
            m.learn(next)
        }

        private fun stopped(m: Measure): Boolean {
            // Another world: everything that was measured belongs to the old one.
            if (Hub.room != world || !Hub.awake() || Hub.lost || m.ended) {
                end =
                    when {
                        !Hub.awake() -> "display off"
                        Hub.lost -> "lost"
                        Hub.room != world -> "world changed"
                        else -> "given up (worker stopped)"
                    }
                return true
            }

            return false
        }

        private fun readyPose(m: Measure, begun: Double): Move? {
            val ready = m.ready
            val track = Hub.track
            val pose = track.at(track.last - .013)
            // Tracking can stay live while the samples are too far apart to interpolate.
            if (ready && pose != null) readyAt = bootTime()
            else if (bootTime() - readyAt > 60) {
                if (ready) error("no usable head pose for 60 s")
                error("measurement not ready after 60 s")
            }
            if (pose == null) return null
            if (!ready) {
                // Leave the last cue in place during a quick reload. No picture was judged.
                if (started && bootTime() - readyAt < 2.0) return null
                reading.clear()
                // To ask for stations now would let the user think that shaking the head
                // helps.
                room.empty()
                card.say = Say.preparing
                return null
            }
            if (!started) Hub.note("ready after %.1f s".format(bootTime() - begun))
            started = true

            return Move(pose.r, pose.p)
        }

        private fun noteBars(parts: List<Pair<String, Double>>, begun: Double) {
            // Before matching the list the bars change order with progress.
            parts.forEachIndexed { i, bar ->
                if (bar.second >= 1 && filled.add(i))
                    Hub.note("guide: station ${i + 1} full after %.1f s".format(bootTime() - begun))
            }
        }

        private fun present(requested: Cue, inWorld: Move, gaze: Gaze?) {
            val view = room.drawing
            val stage = view.stage
            val h = room.head
            shown = requested.targets
            val safe = requested.forDisplay(inWorld)
            if (guide.aim.state == Aim.State.LET_GO) released = bootTime()
            val cue = guide.display(safe, inWorld).afterRelease(bootTime() - released)
            val ring =
                guide.aim.takeIf {
                    safe === requested &&
                        cue.step != Step.WALK &&
                        cue.step != Step.DONE &&
                        ending == null
                }
            val lean =
                cue.walk?.let { goal ->
                    lastLean?.takeIf { it.goal === goal }
                        ?: Lean(inWorld.p, goal).also { lastLean = it }
                }
            val prompt =
                guide.advice?.takeUnless {
                    safe !== requested ||
                        it.atWall && cue.step == Step.OTHER ||
                        ring?.state != Aim.State.ACCEPTED &&
                            (it.action == Advice.Action.CENTER || it.action == Advice.Action.LEAN)
                }
            if (
                ring?.state == Aim.State.READ ||
                    cue !== safe && (ring?.state == Aim.State.FREE || ring?.state == Aim.State.LET_GO)
            )
                reading.clear()
            val first = cue.targets.firstOrNull()
            val acquiring =
                first != null &&
                    first.part < 1 &&
                    cue.way == Way.AHEAD &&
                    (cue.step == Step.FIND || cue.step == Step.HOLD)
            if (h != null && view.world == world) {
                val frame = stage ?: if (resumed) cue.resumedFrame(h, inWorld) else null
                val marks =
                    when {
                        frame != null -> cue.targets.map { it.inStage(frame) }
                        acquiring ->
                            listOf(Target(h * inWorld.back() * first.at, .0, false))
                        else -> emptyList()
                    }
                view.picture =
                    Picture(
                        h,
                        marks,
                        displayWay(cue.way, prompt),
                        stage?.let { lean?.inStage(it) },
                        stage = frame,
                        search = searching(cue),
                        aim = ring?.inStage(frame ?: h * inWorld.back()),
                        removable =
                            if (stage != null && editable)
                                room.removable(
                                    bootTime(),
                                    inWorld,
                                    stage,
                                    if (ring?.state == Aim.State.READ) emptyList()
                                    else cue.targets + unlisted,
                                    gaze,
                                )
                            else null,
                        joined = cue.step == Step.DONE || cue.canFinish,
                        unlisted =
                            if (frame == null) emptyList() else unlisted.map { it.inStage(frame) },
                        come =
                            prompt?.action == Advice.Action.NEAR ||
                                prompt?.action == Advice.Action.MIDDLE,
                    )
            }
            val known = cue.targets.count { it.outlined }
            if (
                known > found &&
                    first?.outlined == true &&
                    cue.way == Way.AHEAD &&
                    (stage != null || room.stand == null)
            ) {
                found = known
                if (first.part < 1) Chime.FOUND.play()
            }
            val waiting = acquiring && (first?.outlined != true || stage == null && room.stand != null)
            if (!waiting) aiming = Double.NaN else if (aiming.isNaN()) aiming = bootTime()
            if (guide.advice?.action != advice) {
                advice = guide.advice?.action
                Hub.note("advice: ${advice ?: "none"}")
            }

            if (cue.step == Step.MORE) {
                reading.clear()
                card.say = lockedWords(Hub.locked, all = list?.size ?: 0).copy(waits = true)
            } else {
                val words =
                    cueWords(
                        cue,
                        lean?.left(inWorld),
                        list?.size,
                        prompt,
                        if (waiting && cue.hint != Hint.UNSURE) bootTime() - aiming else null,
                        showCount = resumed || cue !== requested,
                    )
                // Somebody who only turns the head has not understood what shall move.
                val stays = words.sweep && first?.reach?.let { it.width < .03 } == true
                if (!stays) standing = Double.NaN else if (standing.isNaN()) standing = bootTime()
                val next =
                    // Keep the reason for discarding the pictures visible with the advice.
                    if (apart(cue) && prompt != null)
                        words.copy(title = R.string.apart, more = words.title)
                    else if (room.stand != null && bootTime() - standing > 1.6)
                        words.copy(more = R.string.move_body)
                    else words
                card.say =
                    reading.caption(
                        bootTime(),
                        next,
                        cue.step,
                        room.stand != null,
                        guide.checkingDistance,
                        led = searching(cue) == Search.NONE,
                        ring = ring != null && room.stand != null,
                    )
                        .copy(enough = cue.canFinish)
                        .heard(ring?.state, card.say)
                if (Hub.ask != null) reading.clear()
            }
        }

        private fun savePair(cue: Cue, m: Measure) {
            val saved = guide.finish?.cue ?: cue
            val n = saved.targets.count { it.known && it.part >= 1 }
            if (!more.started || n > Hub.locked) {
                card.say = keptWords(card.caption)
                // This station is done: its words do not stay for the next one.
                reading.clear()
                Hub.keep(world, sight, saved, m.surroundings() ?: sight.backdrops)
                more.saved(bootTime())
                m.report().forEach { Hub.note("can finish: $it") }
            }
        }

        private fun report(m: Measure, cue: Cue, p: Progress, parts: List<Pair<String, Double>>) {
            m.report().forEachIndexed { i, s ->
                Hub.note(if (i == 0) "${cue.step}, hint ${cue.hint}: $s" else s)
            }
            // The guide wants more pictures than the solver, and an answer at rest.
            Hub.note(
                "guide: pictures %s of %d, bars %s, at rest %s"
                    .format(
                        p.stations.joinToString("/") { "${it.seen}" },
                        Guide.PICTURES,
                        parts.joinToString("/") { "%.2f".format(it.second) },
                        p.steady,
                    )
            )
        }
    }

    // The edge arrow asks for a head turn. Do not show it during a different action.
    private fun displayWay(way: Way, advice: Advice?) =
        when (advice?.action) {
            null,
            Advice.Action.FIND,
            Advice.Action.CENTER -> way
            else -> Way.AHEAD
        }

    /** Reading the last card must not use up the three minutes to resume. */
    fun leave() {
        val last =
            synchronized(outgoing) {
                Hub.progress("idle")
                retry.also { retry = null }
            }
        last?.sight?.let { Hub.leave(last.world, it) }
    }
}
