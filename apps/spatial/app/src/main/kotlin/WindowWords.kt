package io.github.haor.overlap

import io.github.haor.overlap.AppUpdate.Failure
import io.github.haor.overlap.AppUpdate.Stage
import io.github.haor.overlap.R.string as S
import io.github.haor.overlap.WindowAction.*

/** [urgent]: nothing goes on before the user presses it. Only such a button is blue. */
internal enum class WindowAction(val label: Int, val urgent: Boolean = false) {
    START(S.start, true),
    AGAIN(S.again, true),
    RESUME(S.window_continue, true),
    ALLOW_CAMERA(S.allow, true),
    SETTINGS(S.open_settings, true),
    PAIR(S.allow, true),
    DENY(S.deny),
    CHECK(S.check),
    RETRY(S.retry, true),
    CANCEL_CHECK(S.back_to_page),
    FINISH(S.finish, true),
    CANCEL(S.cancel),
    BACKGROUND(S.background_allow),
    ALLOW_BACKGROUND(S.background_allow, true),
    LATER(S.background_later),
    PREFERENCES(S.settings),
    UPDATE(S.update_do),
    START_UPDATE(S.update_do, true),
    RETRY_UPDATE(S.retry, true),
    ALLOW_UPDATE(S.open_settings, true),
    LATER_UPDATE(S.background_later),
    HIDE_UPDATE(S.update_hide),
    STOP_UPDATE(S.update_stop),
}

internal data class WindowPage(
    val title: Int,
    val text: Int? = null,
    val main: WindowAction? = null,
    val more: WindowAction? = null,
    val number: Int? = null,
    val all: Int = 0,
    /** Stands before the text: what the user can leave out. */
    val lead: Int? = null,
)

internal enum class Mark {
    Waiting,
    Busy,
    Ready,
    Attention,
}

/** One mark for each station: what is done, the one at work unless all [rest], and those to come. */
internal fun Count.marks(rest: Boolean) =
    List(all) {
        when {
            it < done -> Mark.Ready
            it == done && !rest -> Mark.Busy
            else -> Mark.Waiting
        }
    }

/** Those of [shown] that the window draws. Without a list from SteamVR, only a look tells that one is there. */
internal val Found.drawn
    get() = if (Link.session.guide.isEmpty()) shown.filter { it.seen > 0 } else shown

/** A null status means no PC. A connected PC can send an empty status. */
internal data class WindowState(
    val status: String? = null,
    val found: Boolean = false,
    val byMap: Boolean = false,
    val locked: Int = 0,
    val lost: Boolean = false,
    val poseFailure: PoseFailure? = null,
    val stations: Int = 0,
    val interrupted: Boolean = false,
    /** The headset was taken off before the guide had a pair to save. */
    val unfinished: Boolean = false,
    /** The headset knows the room from an earlier measurement: a look at one station can be enough. */
    val remembered: Boolean = false,
    /** It would, but an update of the system has changed what the cameras give. */
    val systemUpdated: Boolean = false,
    /** That look has just brought the known place back. */
    val restored: Boolean = false,
    /** The places came back by themselves, and nothing has used them since. */
    val recovered: Boolean = false,
    /** The surroundings can still be enough: nobody has to look for a station yet. */
    val around: Boolean = false,
    /** What the cameras see meanwhile, as in [recallStation]. */
    val sight: String = "",
    val disconnected: Boolean = false,
    val hasRoom: Boolean = true,
    val staysAwake: Boolean = true,
    val background: Boolean = false,
    val later: Boolean = false,
    val refused: Boolean = false,
    val canAsk: Boolean = false,
    /** The system will ask for the cameras: tell before that where the pictures go. */
    val newCamera: Boolean = false,
    val asking: Boolean = false,
    val opening: Boolean = false,
    val checkFailed: Boolean = false,
    /** What is measured outlasts a sleep and the end of this app. Null: it is being written. */
    val saved: Boolean? = true,
    val usingPrevious: Boolean = false,
    /** Result of the PC check, including insufficient accuracy of a late answer. */
    val compare: String = "",
    val slow: Boolean = false,
    /** The PC wakes the base stations. */
    val waking: Boolean = false,
    val guide: Say? = null,
    /** The guide has just begun in this window: nothing will show on the stations. */
    val inWindow: Boolean = false,
) {
    val measured
        get() = found || locked > 0

    /** The app looks for the known room. Without the cameras it cannot. */
    val recalls
        get() = remembered && !measured && !interrupted && !refused && !newCamera

    val aligned
        get() = !lost && found && status == "aligned"

    val settings
        get() = !opening && !asking && guide == null

    private val stream
        get() = status == "no_steamvr" || status == "no_head"

    /** The next step can wait. First the user has to see that no measurement is needed. */
    private val tells
        get() = recovered && measured && (stream || status == null && !disconnected)

    private val compared = compareWords(status, compare, slow, locked) { stations }

    private val recallText
        get() =
            when {
                sight == "seen" -> S.window_recall_seen
                around -> S.window_around
                sight == "none" -> S.window_recall_none
                else -> S.window_recall
            }

    private val savedLead
        get() =
            when (saved) {
                null -> null
                true -> S.saved_lead
                false -> S.unsaved_lead
            }

    private val working
        get() =
            when (status) {
                "joining",
                "early",
                "second",
                "glance",
                "relook",
                "looking",
                "turn" -> true
                else -> needsWalk(status)
            }

    fun page(): WindowPage =
        when {
            asking -> WindowPage(S.ask_title, S.ask_text, PAIR, DENY)
            opening -> WindowPage(S.wait)
            checkFailed && aligned ->
                WindowPage(S.check_failed, S.check_failed_more, RETRY, CANCEL_CHECK)
            guide != null ->
                if (guide.end) WindowPage(
                        guide.title,
                        guide.more,
                        FINISH,
                        number = guide.number,
                        all = guide.all,
                    )
                else
                    WindowPage(
                        guide.title,
                        guide.more,
                        more = if (guide.enough) FINISH else CANCEL,
                        number = guide.number,
                        lead = S.window_guide.takeIf { inWindow },
                    )
            // Where the next page tells it too, that one comes at once and stays. It has the same parts
            // as the page of the search before it, so that nothing moves.
            restored && (!tells || !staysAwake && !later) ->
                WindowPage(S.restored, S.restored_more, more = AGAIN)
            background || measured && !lost && !staysAwake && !later ->
                WindowPage(S.background_title, S.background_text, ALLOW_BACKGROUND, LATER)
            refused ->
                if (canAsk) WindowPage(S.window_camera, S.camera_images, ALLOW_CAMERA)
                else WindowPage(S.window_camera, S.camera_text, SETTINGS)
            // Another measurement does not repair an old version. The first one can be done now.
            status == "update_pc" ->
                WindowPage(S.old_pc, S.update_pc, more = if (measured) null else START)
            status == "update_headset" ->
                WindowPage(S.old_app, S.update_headset, more = if (measured) null else START)
            // Nothing can be measured now, and it goes on by itself.
            lost -> trackingWords(poseFailure).let { WindowPage(it.title, it.more) }
            // Only the user knows if a station was moved. The present places can stay in use.
            status == "moved" -> WindowPage(S.moved_title, S.moved_text, more = AGAIN)
            status == "remeasure" ->
                WindowPage(S.remeasure_title, S.remeasure_text, more = AGAIN)
            status == "no_stations" && waking -> WindowPage(S.waking, S.compare_more)
            // A measurement cannot begin before the second one is back.
            stations == 1 && measured && (status == "no_stations" || status == "second") ->
                WindowPage(
                    S.one_station_title,
                    S.one_station_text,
                    if (staysAwake) null else BACKGROUND,
                )
            !measured && interrupted ->
                WindowPage(S.window_resume, S.window_interrupted, RESUME, AGAIN)
            // The cameras do not need SteamVR.
            status == "no_stations" && stations == 1 ->
                WindowPage(
                    S.window_measure,
                    S.camera_images.takeIf { newCamera },
                    START,
                    lead = S.one_station_lead,
                )
            status == "no_stations" && measured ->
                WindowPage(S.window_device, S.no_stations_text, more = AGAIN)
            recalls ->
                WindowPage(S.window_restore, recallText, more = AGAIN)
            !measured && unfinished -> WindowPage(S.window_resume, S.again_text, AGAIN)
            !measured ->
                WindowPage(
                    S.window_measure,
                    S.camera_images.takeIf { newCamera },
                    if (status == "slept") AGAIN else START,
                    lead = S.system_updated.takeIf { systemUpdated },
                )
            (usingPrevious || unfinished) && (stream || status == null) ->
                WindowPage(
                    S.unsaved_now,
                    if (stream) S.window_steps else S.window_connect_more,
                    more = AGAIN,
                    lead = S.previous_open,
                )
            tells ->
                WindowPage(
                    S.restored,
                    // The stations have the names of SteamVR already, so the sync needs no look at them.
                    if (stream) S.window_stream_only else S.window_connect_more,
                    more = AGAIN,
                    lead = S.restored_more,
                )
            status == null ->
                if (disconnected)
                    WindowPage(
                        S.window_reconnect,
                        S.window_reconnect_more,
                        more = AGAIN,
                        lead = savedLead,
                    )
                else
                    WindowPage(
                        S.window_connect,
                        S.window_connect_more,
                        more = AGAIN,
                        lead = savedLead,
                    )
            aligned ->
                WindowPage(
                    S.aligned_title,
                    // The system ends the app with its window, and the sync with it.
                    S.keep_open,
                    when {
                        hasRoom -> CHECK
                        !staysAwake -> BACKGROUND
                        else -> null
                    },
                    AGAIN,
                )
            // The steps are all in the text: there is nothing to press in this app.
            stream ->
                WindowPage(S.window_stream, S.stream_look, more = AGAIN, lead = savedLead)
            byMap && (status == "relook" || status == "slept" || status == "asleep") ->
                // The devices stand where they stood before the sleep.
                WindowPage(S.window_hold, S.hold_checks, more = AGAIN)
            compared != null ->
                if (compare == "failed") WindowPage(S.apart, S.again_text, AGAIN)
                else if (compare == "accuracy") WindowPage(S.imprecise, S.imprecise_text, AGAIN)
                else
                    WindowPage(
                        compared.title,
                        compared.more,
                        more = AGAIN,
                        number = stations.takeIf { compared.title == S.some_stations },
                    )
            status == "station_wait" ->
                WindowPage(S.wait_stations, S.wait_stations_more, more = AGAIN)
            status == "slept" || status == "asleep" ->
                WindowPage(S.window_restoring, recallText, more = AGAIN)
            status == "holding" -> WindowPage(S.window_hold, S.holding, more = AGAIN)
            status == "rough" -> WindowPage(S.wrong_headset, S.different)
            working -> syncing()
            else ->
                WindowPage(
                    when (status) {
                        "old_driver" -> S.check_driver
                        // Another program is in the way.
                        "other",
                        "conflict" -> S.sync_paused
                        else -> S.window_check_pc
                    },
                    S.see_pc,
                    if (staysAwake) null else BACKGROUND,
                )
        }

    fun offerPower(page: WindowPage) =
        !staysAwake &&
            (page.main == CHECK ||
                page.text in setOf(S.window_steps, S.window_stream_only, S.stream_look))

    private fun syncing() =
        WindowPage(
            when {
                status == "turn" -> S.window_turn
                needsWalk(status) -> S.which
                status == "relook" -> S.window_restoring
                status == "glance" -> S.approximate
                status == "second" -> S.one_station_title
                status == "early" -> S.wait_stations
                else -> S.window_syncing
            },
            when (status) {
                "joining",
                "looking",
                "turn" -> null
                "second" -> S.one_station_text
                else -> waitingFor(status)
            },
            if (staysAwake) null else BACKGROUND,
            AGAIN,
        )

    fun stationMark(count: Int, places: Int) =
        when {
            guide != null && !guide.end -> Mark.Busy to S.window_measuring
            count > 0 && status == "moved" -> Mark.Attention to S.window_moved
            count > 0 -> Mark.Ready to S.window_measured
            interrupted && places > 0 -> Mark.Busy to S.window_partial
            recalls -> Mark.Busy to S.window_unrestored
            else -> (if (refused) Mark.Attention else Mark.Waiting) to S.window_unmeasured
        }

    fun linkMark() =
        when {
            asking -> Mark.Busy to S.window_ask
            status != null -> Mark.Ready to S.window_connected
            disconnected -> Mark.Attention to S.window_disconnected
            else -> Mark.Waiting to S.window_offline
        }

    fun steamMark() =
        when {
            status == null -> Mark.Waiting to S.window_wait_pc
            aligned -> Mark.Ready to S.window_synced
            status == "no_steamvr" -> Mark.Waiting to S.window_offline
            status == "no_head" -> Mark.Waiting to S.window_no_head
            status == "no_stations" -> Mark.Attention to S.window_no_stations
            status == "holding" -> Mark.Attention to S.window_hold
            working -> Mark.Busy to S.window_running_sync
            compared != null || status == "station_wait" || status == "look" || status == "slept" ->
                Mark.Waiting to S.window_on
            status == "update_pc" ||
                status == "update_headset" ||
                status == "moved" ||
                status == "remeasure" ||
                status == "rough" ||
                status == "aligned" -> Mark.Attention to S.window_unsynced
            else -> Mark.Waiting to S.window_unsynced
        }
}

/** What stands in the sheet, over the buttons of [actions]. */
internal data class UpdateWords(val title: Int, val more: Int? = null)

internal fun AppUpdate.words() =
    when (stage) {
        Stage.READY -> UpdateWords(S.update_ready)
        Stage.DOWNLOADING -> UpdateWords(S.update_loading, S.update_reopen)
        Stage.CHECKING -> UpdateWords(S.update_checking, S.update_reopen)
        Stage.PERMISSION -> UpdateWords(S.update_allow, S.update_allow_more)
        Stage.CONFIRMING -> UpdateWords(S.update_confirm, S.update_reopen)
        Stage.FAILED ->
            when (failure) {
                Failure.NETWORK -> UpdateWords(S.update_offline, S.update_offline_more)
                Failure.SPACE -> UpdateWords(S.update_space, S.update_space_more)
                Failure.DAMAGED,
                Failure.WRONG_APP ->
                    UpdateWords(S.update_damaged, S.update_damaged_more)
                Failure.REFUSED,
                Failure.OTHER,
                null -> UpdateWords(S.update_refused, S.update_refused_more)
            }
    }

/** What the user can press in the sheet. A press beside it closes it too, and a download goes on. */
internal fun AppUpdate.actions() =
    when (stage) {
        Stage.READY -> listOf(START_UPDATE, LATER_UPDATE)
        Stage.DOWNLOADING -> listOf(STOP_UPDATE)
        Stage.CHECKING,
        Stage.CONFIRMING -> listOf(HIDE_UPDATE)
        Stage.PERMISSION -> listOf(ALLOW_UPDATE, LATER_UPDATE)
        Stage.FAILED -> listOf(RETRY_UPDATE, LATER_UPDATE)
    }

/** Null while its size is not known: then the bar has no end to show. */
internal val AppUpdate.part
    get() =
        when (stage) {
            Stage.DOWNLOADING -> if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
            Stage.CHECKING -> 1f
            else -> null
        }
