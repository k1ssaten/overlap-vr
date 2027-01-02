package io.github.haor.overlap

import android.Manifest
import android.annotation.SuppressLint
import android.app.LocaleManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.LocaleList
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.neverEqualPolicy
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.lifecycleScope
import io.github.haor.overlap.core.RoomRequests.Opening
import io.github.haor.overlap.core.appLanguage
import io.github.haor.overlap.WindowAction.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The window shows the next step and the three independent states. All looking around happens in
 * the room.
 */
class MainActivity : ComponentActivity() {
    // A second denial is still a denial, but the only action can now be Settings.
    private var refused by mutableStateOf(false, neverEqualPolicy())
    private var resumed by mutableStateOf(false)
    private var redraw by mutableStateOf<WindowRedraw?>(null)
    /**
     * A window of the system stands on this one: a permission, an installation. The system puts a
     * dark layer below it, at the depth of our glass. Which of the two is in front then changes
     * with each movement of the head, so the page goes until that window has closed.
     */
    private var covered by mutableStateOf(false)
    private var mayLead by mutableStateOf(false)
    private var pendingGuide = false
    private var unfinished by mutableStateOf(false)
    private var guideAction = START

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        // The system can open a second window, although the manifest asks for one task.
        val older = shown?.takeIf { it !== this && !it.isFinishing }
        if (older != null && older.busy()) {
            older.goOnHere(intent)
            finish()
            return
        }
        // A late return must not replace a window or a room that the user has opened since then.
        // The list of recent apps repeats the Intent of an old return: it opens a normal window.
        val back = state == null && intent.hasExtra(RETURN_FROM) && goOnHere(intent)
        if (state == null && !back) {
            if (intent.hasExtra(RETURN_FROM) && (older?.resumed == true || Visit.inFront)) {
                finish()
                return
            }
            mayLead = manual(intent)
            if (mayLead) wake.openedByHand()
        }
        // The newest one is where the user looks.
        older?.finish()
        shown = this
        refused = state?.getBoolean("refused") == true
        later = state?.getBoolean("later") == true
        background = state?.getBoolean("background") == true
        pendingGuide = state?.getBoolean("pendingGuide") == true
        if (state?.getBoolean("continueGuide") == true) guideAction = RESUME
        choosing = state?.getBoolean("choosing") == true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // The settings are open during a check that the user has asked for.
        Updates.attach(this, guiding = { plain != null || opening != null && !leading }) {
            resumed && opening == null && !background && (Hub.ask == null || Updates.open)
        }
        setContent {
            val pass = redraw
            if (pass != null) LaunchedEffect(pass) {
                pass.run()
                if (redraw === pass) endRedraw()
            }
            CompositionLocalProvider(LocalRedraw provides pass) { Page() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        goOnHere(intent)
        if (intent.hasExtra(RETURN_FROM)) mayLead = false
        else if (manual(intent) && !busy() && !Hub.inRoom) mayLead = true
    }

    private fun manual(intent: Intent) =
        intent.action == Intent.ACTION_MAIN &&
            intent.hasCategory(Intent.CATEGORY_LAUNCHER) &&
            !intent.hasExtra(RETURN_FROM) &&
            intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        Updates.top(this, isTopResumedActivity)
        if (!isTopResumedActivity) mayLead = false
    }

    override fun onUserLeaveHint() {
        mayLead = false
        super.onUserLeaveHint()
    }

    private fun busy() = plain != null || opening?.active(Hub.inRoom, Visit.inFront) == true

    /** The system keeps the room covered: the guide goes on in this window at once. */
    private fun goOnHere(intent: Intent): Boolean {
        val id = intent.getStringExtra(RETURN_FROM)
        if (id == null || !Visit.arrived(id)) {
            if (!busy()) opening = null
            return id == null
        }
        unfinished =
            Visit.reason == Visit.Reason.MEASURE && Visit.start.paused && !Visit.start.complete
        opening = if (intent.getBooleanExtra(IN_WINDOW, false)) Opening(null) else null
        return true
    }

    override fun onRestart() {
        super.onRestart()
        redraw = WindowRedraw()
    }

    private fun endRedraw() {
        redraw?.report()
        redraw = null
    }

    override fun onStart() {
        super.onStart()
        Foreground.show()
        Foreground.window = true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("refused", refused)
        outState.putBoolean("later", later)
        outState.putBoolean("background", background)
        outState.putBoolean("pendingGuide", pendingGuide)
        outState.putBoolean("continueGuide", guideAction == RESUME)
        outState.putBoolean("choosing", choosing)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        covered = false
        Hub.lookAtPower()
        if (hasCamera()) refused = false
        Runner.start(this)
        resumeGuide()
    }

    override fun onPause() {
        resumed = false
        // The windows of other apps only take the focus. A window that closes keeps its page.
        covered = !isFinishing
        super.onPause()
    }

    private fun resumeGuide() {
        if (!resumed || !pendingGuide) return
        pendingGuide = false
        if (hasCamera()) begin(guideAction) else refused = true
    }

    private fun hasCamera() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onDestroy() {
        if (shown === this) shown = null
        super.onDestroy()
    }

    override fun onStop() {
        endRedraw()
        noPointer()
        covered = false
        mayLead = false
        endPlain()
        Foreground.hide()
        if (shown === this || shown == null) Foreground.window = false
        super.onStop()
    }

    /**
     * A finger near the window points at a button. The system can take the window away without telling that
     * the finger has gone. The word would then stay raised when the window comes back.
     */
    private fun noPointer() {
        val now = SystemClock.uptimeMillis()
        val gone = MotionEvent.obtain(now, now, MotionEvent.ACTION_HOVER_EXIT, -1f, -1f, 0)
        gone.source = InputDevice.SOURCE_TOUCHSCREEN
        window.decorView.dispatchGenericMotionEvent(gone)
        gone.recycle()
    }

    private fun begin(action: WindowAction) {
        if (!Updates.beforeMeasurement(this)) {
            // The sheet says what the installation waits for.
            Updates.ask()
            return
        }
        val permissions = buildList {
            if (!hasCamera()) {
                add(Manifest.permission.CAMERA)
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (
                App.hasRoom &&
                    Hub.memory.firstEyeRequest() &&
                    checkSelfPermission(EYE_PERMISSION) != PackageManager.PERMISSION_GRANTED
            )
                add(EYE_PERMISSION)
        }
        if (permissions.isEmpty()) open(Visit.Reason.MEASURE, action)
        else {
            guideAction = action
            ask.launch(permissions.toTypedArray())
        }
    }

    /** The user is asked to let the app go on in the background. */
    private var background by mutableStateOf(false)
    private var later by mutableStateOf(false)

    private val askPower =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            Hub.lookAtPower()
            Hub.note(if (Hub.staysAwake) "may stay awake now" else "the user did not allow it")
            goOn()
        }

    private fun goOn() {
        later = true
        background = false
    }

    @SuppressLint("BatteryLife") // the PC needs the head poses while the user plays
    private fun allowBackground() {
        val app = Uri.fromParts("package", packageName, null)
        for (i in
            listOf(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, app),
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            )) try {
            askPower.launch(i)
            return
        } catch (e: ActivityNotFoundException) {
            Hub.note("no such window: $e")
        }
        goOn()
    }

    private val ask =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refused = !hasCamera()
            if (!refused) {
                pendingGuide = true
                if (resumed) Runner.start(this)
                resumeGuide()
            }
        }

    /**
     * The search needs no room: it brings the known place back from the walls or from a station that
     * comes into view. When it has not, the room shows where to look. To open and close it takes
     * longer than most searches, so they get [LEAD] first. The time begins with the cameras, which
     * stay closed for a moment after a start or a sleep.
     */
    private suspend fun leadToStation() {
        var since = Double.NaN
        val epoch = Hub.epoch
        while (mayLead && resumed && Hub.epoch == epoch) {
            val ready = withContext(Dispatchers.Default) { Hub.camerasMayOpen() }
            val now = bootTime()
            if (ready && since.isNaN()) since = now
            if (ready && !Hub.brain.held && now - since >= LEAD) {
                if (
                    resumed &&
                        mayLead &&
                        hasWindowFocus() &&
                        !isFinishing &&
                        Hub.epoch == epoch &&
                        displaySince.isFinite() &&
                        hasCamera() &&
                        Hub.remembersRoom &&
                        Hub.found == null &&
                        (Hub.locked == 0 || Hub.placingSweep) &&
                        Hub.ask == null &&
                        !choosing &&
                        !busy() &&
                        !Hub.inRoom
                ) {
                    open(Visit.Reason.RECALL)
                    return
                }
                mayLead = false
                return
            }
            delay(75)
        }
    }

    private fun open(reason: Visit.Reason, action: WindowAction = START) {
        // The user does not wait for the known place.
        if (leading && !Hub.inRoom) {
            Visit.timeout(opening?.visit)
            opening = null
        }
        if (busy() || Hub.inRoom && Visit.inFront) return
        if (reason == Visit.Reason.MEASURE) measures = true
        if (Hub.inRoom) Visit.abandon()
        checkFailed = false
        mayLead = false
        unfinished = false
        val id = Visit.ask(reason, action)
        opening = Opening(id)
        if (!App.hasRoom) return
        try {
            startActivity(RoomDoor.intent(this, 0, id))
        } catch (e: ActivityNotFoundException) {
            if (reason != Visit.Reason.RECALL) throw e
            Hub.note("no room for recall: $e")
            Visit.timeout(id)
            opening = null
        }
    }

    /** The guide in this window, when the room does not open. */
    private var plain by mutableStateOf<RoomModel?>(null)
    private var opening by mutableStateOf<Opening?>(null)
    private val leading
        get() = opening != null && Visit.reason == Visit.Reason.RECALL

    private var checkFailed by mutableStateOf(false)

    private fun endPlain() {
        opening = null
        plain?.close()
        plain = null
    }

    private fun settings() =
        startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null),
            )
        )

    private var choosing by mutableStateOf(false)
    private var selectedPC by mutableStateOf<String?>(null)
    private var removing by mutableStateOf(false)
    private var failed by mutableStateOf(false)

    private fun forget(id: String) {
        if (removing || selectedPC != id) return
        Hub.note("press hs.forget")
        removing = true
        failed = false
        lifecycleScope.launch {
            failed = !Hub.forgetPC(id)
            if (!failed) selectedPC = null
            removing = false
        }
    }

    /** The button in the corner opens the sheet, whatever the update does now. */
    private fun update() {
        // The user has something else to do than to look for the known place.
        mayLead = false
        Updates.ask()
    }

    /** What the buttons in the sheet of the update do. */
    private fun update(action: WindowAction) {
        Hub.note("press hs.${action.name.lowercase()}")
        when (action) {
            START_UPDATE,
            RETRY_UPDATE -> Updates.start()
            STOP_UPDATE -> Updates.cancel()
            ALLOW_UPDATE -> Updates.allow()
            LATER_UPDATE,
            HIDE_UPDATE -> Updates.hide()
            else -> Unit
        }
    }

    /** The system keeps the choice and opens this window again in the new language. */
    private fun speak(tag: String) {
        Hub.note("press hs.language")
        getSystemService(LocaleManager::class.java).applicationLocales =
            LocaleList.forLanguageTags(tag)
    }

    @Composable
    private fun Page() {
        // The room has the user now. It opens this window again when it closes.
        // Until then the window tells that the room opens. The system can cover the room for a
        // while.
        val request = opening
        BackHandler(request != null && !Hub.inRoom) {
            Hub.note("press hs.back")
            Visit.timeout(request?.visit)
            opening = null
        }
        LaunchedEffect(Visit.seen, request) {
            if (Visit.mayHideWindow(request?.visit)) {
                Hub.note("window closing for room")
                finish()
            }
        }
        LaunchedEffect(request) {
            if (request == null) return@LaunchedEffect
            if (App.hasRoom && !request.inWindow) {
                val room = snapshotFlow { Hub.inRoom }
                if (withTimeoutOrNull(ROOM_OPENS) { room.first { it } } != null) {
                    room.first { !it }
                    if (opening === request) opening = null
                    return@LaunchedEffect
                }
            }
            if (opening !== request) return@LaunchedEffect
            opening = null
            val goOn = request.inWindow
            if (!goOn && !Visit.timeout(request.visit)) return@LaunchedEffect
            if (!goOn) Hub.note(if (App.hasRoom) "fault hs.room_timeout" else "fault hs.room_unavailable")
            when (Visit.reason) {
                Visit.Reason.RECALL -> Hub.note("the room did not open for the known place")
                Visit.Reason.CHECK -> {
                    checkFailed = true
                    Hub.note("the room did not open for the position check")
                }
                Visit.Reason.MEASURE -> {
                    Hub.note("the room does not open: the guide goes on in the window")
                    plain =
                        RoomModel(
                                applicationContext,
                                lifecycleScope,
                                Visit.Reason.MEASURE,
                                Visit.start,
                            )
                            .also { it.alone(goOn) }
                }
            }
        }
        val guide = plain
        val failure = Hub.poseFailure
        val lost =
            if (failure == PoseFailure.REPEATED) true
            else if (guide != null || Hub.found != null) {
                val missing by
                    produceState(Hub.lost) {
                        while (true) {
                            delay(500)
                            value = Hub.lost
                        }
                    }
                missing
            } else false
        val say = guide?.let { guideWords(it.say, lost) }
        // The first direction already helps, so this stands beside it for a while.
        val inWindow by
            produceState(false, guide) {
                value = guide != null
                delay(GUIDE_IN_WINDOW)
                value = false
            }
        val asked = Hub.ask
        val pc = Hub.pc
        val status = pc?.let { Hub.say }
        // What the page says of a fit must come from the same view as the fit.
        val answer = answerView
        val found = answer.measurement.fit?.forWindow(Link.marks)
        val until = Hub.resumeUntil
        val interrupted by
            produceState(bootTime() < until, until) {
                value = bootTime() < until
                if (value) {
                    delay(((until - bootTime()) * 1000).toLong())
                    value = false
                }
            }
        val placing = Hub.placingSweep
        val state =
            WindowState(
                status = status,
                found = found != null,
                byMap = answer.reliesOnMap(Hub.room),
                locked = if (placing) 0 else maxOf(Hub.locked, found?.count?.done ?: 0),
                lost = lost,
                poseFailure = failure,
                stations = Link.session.guide.size,
                interrupted = !placing && interrupted,
                unfinished = unfinished,
                remembered = Hub.remembersRoom,
                sight = Hub.recallStation,
                systemUpdated = Hub.systemUpdated,
                disconnected = Hub.disconnected,
                hasRoom = App.hasRoom,
                staysAwake = Hub.staysAwake,
                background = background,
                later = later,
                refused = refused,
                canAsk =
                    refused && shouldShowRequestPermissionRationale(Manifest.permission.CAMERA),
                newCamera = !hasCamera(),
                asking = asked != null,
                opening = request != null && !leading,
                checkFailed = checkFailed,
                saved = Hub.saved,
                usingPrevious = Hub.sweepStorage == SweepStorage.PREVIOUS,
                compare = Hub.check,
                slow = Hub.slow,
                waking = Hub.waking,
                guide = say,
                inWindow = inWindow,
            )
        LaunchedEffect(state.aligned) { if (!state.aligned) checkFailed = false }
        val waiting = state.page().title == R.string.window_restore && !choosing
        var recalled by remember { mutableStateOf(false) }
        val restored =
            recalled &&
                state.found &&
                !state.byMap &&
                resumed &&
                !Hub.inRoom &&
                !choosing &&
                asked == null &&
                request == null &&
                guide == null
        LaunchedEffect(waiting, restored, resumed) {
            if (restored) {
                launch(Dispatchers.Default) { Chime.FOUND.play() }
                delay((NEWS * 1000).toLong())
                recalled = false
            } else recalled = waiting && resumed
        }
        var around by remember(waiting) { mutableStateOf(waiting) }
        LaunchedEffect(waiting, resumed) {
            if (waiting && resumed) {
                delay(20_000)
                around = false
            }
        }
        val lead = waiting && mayLead && resumed && request == null && App.hasRoom && !Updates.pauseRecall
        LaunchedEffect(lead) { if (lead) leadToStation() }
        // A place that is there without a measurement of the user came back from an earlier one.
        if (state.recalls || state.aligned) measures = state.aligned
        val page =
            state
                .copy(
                    restored = restored && !answer.approximate,
                    recovered = found != null && !measures && !answer.approximate,
                    around = leading || mayLead && around,
                )
                .page()
                .withResume(state.measured && state.interrupted && !state.lost && Hub.resumeGuide)
        val places =
            when {
                guide != null && say?.end != true -> Hub.places
                found != null -> found.drawn
                state.measured || interrupted || guide != null -> Hub.windowPlaces
                else -> emptyList()
            }
        val chain: @Composable RowScope.() -> Unit = {
            Chain(pc, state, found, places, guide?.part)
        }
        val update = Updates.state
        // The digits to compare stand on the page.
        val sheet = update?.takeIf { Updates.open }?.let { UpdateSheet(it, ::update) }
        val preferences = choosing && (asked == null || sheet != null)
        LaunchedEffect(page.title, page.text, preferences, resumed) {
            if (resumed) {
                if (preferences) Hub.note("page hs.preferences")
                else
                    Hub.note(
                        "page hs.${resources.getResourceEntryName(page.title)} detail=${page.text?.let { resources.getResourceEntryName(it) } ?: "none"}"
                    )
            }
        }
        val choices = if (preferences) choices() else null
        if (!covered) Window(page, state, asked, places, chain, update, sheet, choices) { action ->
            Hub.note("press hs.${action.name.lowercase()}")
            // The good news gives way to whatever the user wants next.
            if (restored) recalled = false
            when (action) {
                START,
                AGAIN,
                RESUME,
                ALLOW_CAMERA -> begin(action)
                SETTINGS -> settings()
                PAIR,
                DENY -> checkNotNull(asked).answer(action == PAIR)
                CHECK,
                RETRY -> open(Visit.Reason.CHECK)
                CANCEL_CHECK -> checkFailed = false
                FINISH -> {
                    plain?.finishedByUser = true
                    endPlain()
                }
                CANCEL -> endPlain()
                BACKGROUND -> background = true
                ALLOW_BACKGROUND -> allowBackground()
                LATER -> goOn()
                PREFERENCES -> choosing = true
                UPDATE -> update()
                else -> Unit
            }
        }
    }

    private fun choices(): Choices {
        val now = getSystemService(LocaleManager::class.java).applicationLocales
        return Choices(
            selectedPC,
            removing,
            failed,
            if (now.isEmpty) "" else appLanguage(now[0]),
            {
                if (it != null) Hub.note("press hs.select_pc")
                selectedPC = it
                failed = false
            },
            ::forget,
            ::speak,
            {
                Hub.note("press hs.back")
                choosing = false
            },
            if (Updates.offered)
                Upgrade(Updates.state?.version, Updates.checking, Updates.checkFailure != null) {
                    mayLead = false
                    Updates.ask()
                }
            else null,
        )
    }

    companion object {
        /** The room is open after this time, or it does not open at all, ms. */
        private const val ROOM_OPENS = 8000L
        private const val GUIDE_IN_WINDOW = 12_000L
        /** What a search gets with open cameras before the room opens for it, s. */
        private const val LEAD = 4.0
        private var shown: MainActivity? = null
        /** The user has measured, or has used the places, since the app last looked for a known room. */
        private var measures = false
        const val RETURN_FROM = "return from visit"
        const val IN_WINDOW = "in window"
    }
}
