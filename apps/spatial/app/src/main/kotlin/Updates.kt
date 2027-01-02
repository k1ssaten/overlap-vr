package io.github.haor.overlap

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.system.ErrnoException
import android.system.OsConstants
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.lifecycleScope
import io.github.haor.overlap.AppUpdate.Stage
import io.github.haor.overlap.core.HeadsetUpdate
import io.github.haor.overlap.core.UpdateFailure
import io.github.haor.overlap.core.UpdateHttp
import io.github.haor.overlap.core.UpdateProblem
import io.github.haor.overlap.core.UpdateSchedule
import io.github.haor.overlap.core.appLanguage
import io.github.haor.overlap.core.newsLines
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

private fun manifest(text: String): HeadsetUpdate? {
    val data = JSONObject(text)
    data.integer("formatVersion", 1..1)
    val file = data.text("file", 160)
    require(file.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]*")))
    val urls = mutableListOf(BuildConfig.UPDATE_URL + file)
    if (data.has("urls")) {
        val extra = data.getJSONArray("urls")
        require(extra.length() <= 5)
        for (i in 0 until extra.length()) urls += extra.get(i) as String
    }
    val translations = data.optJSONObject("news")
    val news = buildMap {
        for (language in listOf("zh", "zh-Hant", "en", "ja", "ko")) {
            val lines = translations?.optJSONArray(language) ?: continue
            newsLines(lines.length(), lines::opt)?.let { put(language, it) }
        }
    }
    return HeadsetUpdate(
            data.text("versionName", 17),
            data.integer("versionCode", 1..2100000000).toLong(),
            data.integer("size", 1..Int.MAX_VALUE).toLong(),
            data.text("sha256", 64),
            urls,
            news,
        )
        .takeIf { it.versionCode > BuildConfig.VERSION_CODE }
}

/**
 * One offer per process, even when Full Space replaces the window. Actions run on the main thread.
 */
object Updates {
    val offered = BuildConfig.UPDATE_URL.isNotEmpty()
    private val preferences by lazy {
        Hub.context.getSharedPreferences("updates", Context.MODE_PRIVATE)
    }
    private var enabled by mutableStateOf(false)
    var checkFailure by mutableStateOf<AppUpdate.Failure?>(null)
        private set

    private var displayed by mutableStateOf<AppUpdate?>(null)
    private var current: AppUpdate?
        get() = displayed
        set(value) {
            if (
                value != null &&
                    (value.stage != displayed?.stage || value.version != displayed?.version)
            ) {
                Hub.note(
                    "update hs.${value.stage.name.lowercase()} from=${BuildConfig.VERSION_NAME} to=${value.version}"
                )
            }
            open = sheetOpen(open, value)
            displayed = value
        }

    /** The sheet lies over the page: the user reads the news there, or follows the update. */
    var open by mutableStateOf(false)
        private set

    val state: AppUpdate?
        get() {
            val update = current?.takeUnless { guiding } ?: return null
            val item = release ?: return update
            val language = appLanguage(Hub.context.resources.configuration.locales[0])
            return update.copy(news = item.newsFor(language))
        }

    private val guiding
        get() = Hub.inRoom || window?.guiding?.invoke() == true

    var automatic: Boolean
        get() = enabled
        set(value) {
            if (!offered || enabled == value || session >= 0) return
            Hub.note("press hs.automatic_update enabled=$value")
            enabled = value
            preferences.edit().putBoolean("check", value).apply()
            if (value) schedule.windowOpened(SystemClock.elapsedRealtime(), switchedOn = true)
            else {
                if (action != Action.CHECK) action = Action.AUTO
                release = null
                current = null
                checkFailure = null
            }
        }

    internal enum class Action {
        AUTO,
        CHECK,
        DOWNLOAD,
        ALLOW,
        SETTINGS,
        INSTALL;

        /**
         * Only while the user answers a question in the window on the display. A check and a
         * download can wait for a slow network, and the search has nothing to do with them. Only
         * the installer needs the cameras closed, see [CameraOwner.INSTALL].
         */
        fun pausesRecall(open: Boolean, window: Boolean = true) =
            window && (open || this == ALLOW || this == SETTINGS || this == INSTALL)
    }

    /** A look must leave the key of collectLatest unchanged, including during a transfer. */
    internal data class Request(val job: Action, val prompt: Intent?, val automatic: Boolean) {
        fun allowed(
            schedule: UpdateSchedule,
            front: Boolean,
            guiding: Boolean,
            owner: CameraOwner,
        ) = takeIf {
            schedule.allowed(
                enabled = true,
                foreground = front,
                guiding = guiding,
                measuring = owner == CameraOwner.MEASUREMENT,
                downloading = job == Action.DOWNLOAD,
            )
        }
    }

    internal val pauseRecall
        get() = action.pausesRecall(open, Foreground.window)

    private var action by mutableStateOf(Action.AUTO)
    private var release by mutableStateOf<HeadsetUpdate?>(null)
    internal var confirmation by mutableStateOf<Intent?>(null)
    internal var session = -1
    private val schedule = UpdateSchedule()
    private val files = Mutex()
    private var restart = false
    private var waiting: InstallWait? = null
    private var monitor: Job? = null
    private var window by mutableStateOf<Window?>(null)

    internal fun prepare() {
        enabled = offered && preferences.getBoolean("check", true)
        val old = preferences.getInt("lastVersion", 0)
        if (old != BuildConfig.VERSION_CODE) {
            Hub.note(
                "first start of version from=$old to=${BuildConfig.VERSION_CODE} app=${BuildConfig.VERSION_NAME}"
            )
            preferences.edit().putInt("lastVersion", BuildConfig.VERSION_CODE).apply()
        }
    }

    val checking
        get() = action == Action.CHECK

    internal val manualDelay
        get() = schedule.delayMillis(SystemClock.elapsedRealtime(), manual = true)

    fun checkNow() {
        Hub.note("press hs.check_update")
        // A press asks also when the app may not look by itself, as on the PC.
        if (offered && action == Action.AUTO) {
            checkFailure = null
            action = Action.CHECK
        }
    }

    fun start() {
        val item = release
        when {
            item == null -> checkNow()
            action != Action.AUTO || session >= 0 -> ask() // A second press follows the same work.
            else -> {
                current = AppUpdate(item.versionName, Stage.DOWNLOADING, total = item.size)
                action = Action.DOWNLOAD
            }
        }
    }

    /** Reuse the verified file or the saved prefix. Always verify again before a new session. */
    fun resume() = start()

    fun install() = start()

    fun ask() {
        if (current != null) open = true
    }

    /** Closes the sheet. A download goes on. */
    fun hide() {
        // Nothing goes on without the permission, so this means later.
        if (current?.stage == Stage.PERMISSION || action == Action.ALLOW) cancel()
        open = false
    }

    fun cancel() {
        Hub.note("update hs.cancelled")
        if (session >= 0) recover(measure = true)
        else {
            open = false
            current = release?.let { AppUpdate(it.versionName, Stage.READY) }
            action = Action.AUTO
        }
    }

    fun allow() {
        val prompt = current
        if (prompt?.stage == Stage.PERMISSION && action == Action.AUTO) {
            current = prompt.copy(stage = Stage.CHECKING)
            action = Action.ALLOW
        } else ask()
    }

    /** The install can outlive the Activity. Do not put its deadline in the window lifecycle. */
    private fun committed() {
        action = Action.INSTALL
        waiting = InstallWait(SystemClock.elapsedRealtime())
        val id = session
        monitor =
            MainScope().launch {
                while (session == id) {
                    delay(1000)
                    if (session == id) recover()
                }
            }
    }

    private fun focusChanged() {
        val now = SystemClock.elapsedRealtime()
        val front = window?.run { top && focused } == true
        if (front && enabled) schedule.windowOpened(now)
        waiting?.focus(now, front)
    }

    private fun recover(measure: Boolean = false) {
        val wait = waiting ?: return
        val installer = Hub.context.packageManager.packageInstaller
        val decision =
            wait.decide(SystemClock.elapsedRealtime(), measure) {
                try {
                    installer.getSessionInfo(session)?.isActive
                } catch (_: SecurityException) {
                    // A finished session is no longer ours to inspect.
                    null
                }
            }
        when (decision) {
            InstallWait.Decision.WAIT -> return
            InstallWait.Decision.ABANDON -> abandonInstall(Hub.context, UpdateProblem.CANCELLED)
            InstallWait.Decision.RELEASE -> finish(UpdateProblem.CANCELLED)
        }
    }

    /** Called for a user's measurement request, never for an automatic camera look. */
    fun beforeMeasurement(activity: Activity): Boolean {
        if (session >= 0) recover(measure = true)
        if (session >= 0) return false
        if (restart) {
            restart = false
            Runner.start(activity)
        }
        return true
    }

    internal fun finish(reason: UpdateProblem?) {
        when (reason) {
            null -> Hub.note("update hs.installed")
            UpdateProblem.CANCELLED -> Hub.note("update hs.cancelled")
            else -> Hub.note("fault hs.update.${reason.name.lowercase()}")
        }
        if (session >= 0) {
            monitor?.cancel()
            monitor = null
            waiting = null
            session = -1
            confirmation = null
            cameraOwner.value = CameraOwner.IDLE
            restart = true
        }
        if (reason == null) release = null
        if (action == Action.CHECK) checkFailure = AppUpdate.Failure.NETWORK
        else current = release?.let { updateResult(it.versionName, reason) }
        action = Action.AUTO
    }

    fun top(window: Activity, visible: Boolean) {
        this.window?.takeIf { it.activity === window }?.top = visible
        focusChanged()
    }

    fun attach(window: ComponentActivity, guiding: () -> Boolean, available: () -> Boolean) {
        if (!offered) return
        val here = Window(window, guiding, available)
        this.window = here
        window.lifecycleScope.launch {
            val decor = window.window.decorView
            val listener =
                ViewTreeObserver.OnWindowFocusChangeListener {
                    here.focused = it
                    focusChanged()
                }
            decor.viewTreeObserver.addOnWindowFocusChangeListener(listener)
            try {
                here.watch()
            } finally {
                decor.viewTreeObserver.removeOnWindowFocusChangeListener(listener)
                if (this@Updates.window === here) {
                    this@Updates.window = null
                    focusChanged()
                }
            }
        }
    }

    private class Window(
        val activity: ComponentActivity,
        val guiding: () -> Boolean,
        val free: () -> Boolean,
    ) {
        var top by mutableStateOf(false)
        var focused by mutableStateOf(activity.hasWindowFocus())
        val settings =
            activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                if (action == Action.SETTINGS && window === this) {
                    val next =
                        checkNotNull(current)
                            .afterSettings(activity.packageManager.canRequestPackageInstalls())
                    current = next
                    action = if (next.stage == Stage.CHECKING) Action.DOWNLOAD else Action.AUTO
                }
            }

        private fun inFront() = top && focused && free()

        private fun available() = window === this && inFront() && !Updates.guiding

        private fun askPermission() {
            action = Action.SETTINGS
            try {
                settings.launch(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.fromParts("package", activity.packageName, null),
                    )
                )
            } catch (_: RuntimeException) {
                finish(UpdateProblem.PERMISSION)
            }
        }

        /** Focus gates system windows and feed checks. A transfer can continue behind them. */
        suspend fun watch() {
            snapshotFlow {
                    val request =
                        Request(action, confirmation, action == Action.AUTO && enabled && !open)
                    if (window === this) Triple(request, inFront(), Updates.guiding) else null
                }
                .combine(cameraOwner) { frame, owner ->
                    frame?.let { (request, front, guiding) ->
                        request.allowed(schedule, front, guiding, owner)
                    }
                }
                .distinctUntilChanged()
                .collectLatest { request ->
                    if (request == null || window !== this || request.job != action) return@collectLatest
                    if (restart && available()) {
                        restart = false
                        Runner.start(activity)
                    }
                    val (job, prompt, automatic) = request
                    when (job) {
                        Action.AUTO ->
                            if (automatic)
                                while (enabled && !open && action == job) {
                                    val wait = schedule.delayMillis(SystemClock.elapsedRealtime())
                                    if (wait > 0) {
                                        // A coroutine timer can have time left after a long sleep.
                                        delay(minOf(wait, 60_000L))
                                        continue
                                    }
                                    work(job)
                                }
                        Action.CHECK -> {
                            delay(manualDelay)
                            work(job)
                        }
                        Action.DOWNLOAD -> work(job)
                        Action.INSTALL ->
                            if (
                                prompt != null &&
                                    prompt === confirmation &&
                                    session >= 0 &&
                                    available()
                            ) {
                                confirmation = null
                                try {
                                    waiting?.presented(SystemClock.elapsedRealtime())
                                    activity.startActivity(prompt)
                                    current = current?.copy(stage = Stage.CONFIRMING)
                                } catch (_: RuntimeException) {
                                    abandonInstall(activity, UpdateProblem.REFUSED)
                                }
                            }
                        Action.ALLOW -> if (action == job && available()) askPermission()
                        Action.SETTINGS -> Unit
                    }
                }
        }

        private suspend fun work(job: Action) =
            files.withLock {
                var success = false
                try {
                    withTimeout(if (job == Action.DOWNLOAD) 900000L else 35000L) {
                        val active = {
                            ensureActive()
                            if (
                                window !== this@Window ||
                                    job != action ||
                                    job == Action.AUTO && (!enabled || open)
                            )
                                throw CancellationException()
                        }
                        val http = UpdateHttp(active)
                        val closer =
                            launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                                try {
                                    awaitCancellation()
                                } finally {
                                    http.disconnect()
                                }
                            }
                        try {
                            val folder = File(activity.cacheDir, "updates")
                            if (job == Action.DOWNLOAD) download(http, folder, active)
                            else {
                                active()
                                schedule.started(
                                    SystemClock.elapsedRealtime(),
                                    manual = job == Action.CHECK,
                                )
                                Hub.note("update hs.check from=${BuildConfig.VERSION_NAME}")
                                val next = withContext(Dispatchers.IO) { checkFeed(http, folder) }
                                if (next == null) Hub.note("update hs.current")
                                active()
                                checkFailure = null
                                if (next != release || job == Action.CHECK) {
                                    release = next
                                    current = next?.let { AppUpdate(it.versionName, Stage.READY) }
                                }
                            }
                        } finally {
                            closer.cancel()
                        }
                    }
                    success = true
                } catch (_: TimeoutCancellationException) {
                    if (job == Action.AUTO) Hub.note("fault hs.check.timeout")
                    if (job != Action.AUTO && job == action) finish(UpdateProblem.DOWNLOAD)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (job == Action.AUTO) Hub.note("fault hs.check.failed")
                    // The type alone: a message can hold an address or a path.
                    Hub.note("update hs.cause type=${e.javaClass.simpleName}")
                    // Automatic checks have no error UI. A manual action can show a local reason.
                    if (job != Action.AUTO && job == action)
                        finish(
                            when {
                                e is UpdateFailure -> e.problem
                                generateSequence<Throwable>(e) { it.cause }
                                    .any {
                                        it is ErrnoException && it.errno == OsConstants.ENOSPC
                                    } -> UpdateProblem.SPACE
                                job == Action.CHECK -> UpdateProblem.DOWNLOAD
                                else -> UpdateProblem.REFUSED
                            }
                        )
                }
                if (job == Action.AUTO || job == Action.CHECK)
                    schedule.completed(SystemClock.elapsedRealtime(), success)
                if (job == Action.CHECK && action == job) action = Action.AUTO
            }

        private suspend fun download(http: UpdateHttp, folder: File, active: () -> Unit) {
            val item = checkNotNull(release)
            Install(activity.applicationContext).use { install ->
                val prepared =
                    withContext(Dispatchers.IO) {
                        if (!folder.isDirectory && !folder.mkdirs()) throw IOException()
                        var next = 0L
                        val file =
                            http.download(item, folder) { done ->
                                val now = SystemClock.elapsedRealtime()
                                if (now >= next) {
                                    next = now + 250
                                    launch(Dispatchers.Main) {
                                        if (action == Action.DOWNLOAD)
                                            current =
                                                AppUpdate(
                                                    item.versionName,
                                                    Stage.DOWNLOADING,
                                                    done,
                                                    item.size,
                                                )
                                    }
                                }
                            }
                        withContext(Dispatchers.Main) {
                            active()
                            current = AppUpdate(item.versionName, Stage.CHECKING)
                        }
                        item.useApk(file, active) { install.prepare(item, it, active) }
                    }
                active()
                if (!prepared) {
                    current = AppUpdate(item.versionName, Stage.PERMISSION)
                    action = Action.AUTO
                } else {
                    // A look can win the race after the idle signal. Keep the prepared session
                    // and wait for the next release instead of starting the transfer again.
                    do {
                        snapshotFlow { available() }
                            .combine(cameraOwner) { ready, owner ->
                                ready && owner == CameraOwner.IDLE
                            }
                            .first { it }
                        active()
                    } while (!available() || !install.commit())
                    committed()
                }
            }
        }
    }

    private fun checkFeed(http: UpdateHttp, folder: File): HeadsetUpdate? {
        val offer = manifest(http.manifest(BuildConfig.UPDATE_URL + "headset.json"))
        for (file in folder.listFiles().orEmpty()) {
            if (file.nameWithoutExtension != offer?.sha256 && !file.delete()) throw IOException()
        }
        return offer
    }
}
