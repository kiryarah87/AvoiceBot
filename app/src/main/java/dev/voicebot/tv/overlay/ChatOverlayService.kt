package dev.voicebot.tv.overlay

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import dev.voicebot.tv.Actions
import dev.voicebot.tv.apps.CommandCenter
import dev.voicebot.tv.Logx
import dev.voicebot.tv.R
import dev.voicebot.tv.SettingsActivity
import dev.voicebot.tv.VoiceBotApp
import dev.voicebot.tv.data.SettingsStore
import dev.voicebot.tv.data.StorageTrim
import dev.voicebot.tv.debug.DebugCommands
import dev.voicebot.tv.library.EpisodeCommands
import dev.voicebot.tv.library.EpisodeRules
import dev.voicebot.tv.library.EpisodeSync
import dev.voicebot.tv.library.EpisodeWorker
import dev.voicebot.tv.library.LibraryCenter
import dev.voicebot.tv.library.LibraryCommand
import dev.voicebot.tv.library.LibraryCommands
import dev.voicebot.tv.library.HistoryResolve
import dev.voicebot.tv.library.LibraryRules
import dev.voicebot.tv.library.MoodPhrases
import dev.voicebot.tv.library.PlaySample
import dev.voicebot.tv.power.PowerCommands
import dev.voicebot.tv.power.SleepClock
import dev.voicebot.tv.HelpActivity
import dev.voicebot.tv.player.ChatPhrases
import dev.voicebot.tv.player.PlayerCommand
import dev.voicebot.tv.player.PlayerCommands
import dev.voicebot.tv.player.PlayerControl
import dev.voicebot.tv.player.PlayerMessages
import dev.voicebot.tv.player.ScreenCommand
import dev.voicebot.tv.player.ScreenPhrases
import dev.voicebot.tv.protocol.ProtocolException
import dev.voicebot.tv.protocol.ResultCard
import dev.voicebot.tv.session.ChatSession
import dev.voicebot.tv.speech.SpeechInput
import dev.voicebot.tv.speech.SpeechRetry
import dev.voicebot.tv.speech.TriggerTrace
import dev.voicebot.tv.speech.VoiceRuntime
import dev.voicebot.tv.ui.ChatPanelController
import dev.voicebot.tv.ui.PanelTiming
import dev.voicebot.tv.voice.MicHandoff
import dev.voicebot.tv.voice.VoiceTriggerActivity
import java.util.concurrent.Executors

/**
 * Keeps the chat warm in the background and draws it on the right without a new activity.
 * A short mic press draws a non-focusable listening pill. The chat panel opens
 * for a long press, the launcher, or a reply that needs to be read.
 * The microphone foreground type is taken only while listening, or in the moment
 * before listening starts. An open panel does not ask for it.
 */
class ChatOverlayService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var prepared: View? = null
    private var panel: View? = null
    private var controller: ChatPanelController? = null
    private var speech: SpeechInput? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var watchingRequests = false
    private var refreshing = false
    private var memoryLogged = false
    private var pendingListen = false
    private var pendingPill = false
    private var waitingForTrigger = false
    private var showPosted = false
    private var pillPosted = false
    private var frameLogged = false
    private var hidePosted: Runnable? = null
    private var pillHoldTask: Runnable? = null
    private var pillGen = 0
    private var searchingWithPill = false
    private var suppressShow = false
    private var libraryCenter: LibraryCenter? = null
    private var pollTask: Runnable? = null
    private var playbackTries = 0
    private val pill = ListeningPill(this)
    private val playerJobs = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "voicebot-player").apply { isDaemon = true }
    }
    private val episodeJobs = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "voicebot-episodes").apply { isDaemon = true }
    }
    private val houseJobs = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "voicebot-housekeeping").apply { isDaemon = true }
    }
    @Volatile
    private var housekeepingQueued = false
    private val playerControl by lazy { PlayerControl(this) }
    private var sleepStarted = false
    private var episodesScheduled = false
    private var lastPlayState: String? = null
    private var episodeWatch: Runnable? = null
    private val sleep by lazy {
        SleepClock(
            context = this,
            main = main,
            player = playerControl,
            show = { text, hold -> showConfirmation(text, hold) },
            update = { text ->
                if (pill.isShown) pill.message(text) else showConfirmation(text, 0L)
            },
        )
    }
    private val pillSessionListener: () -> Unit = {
        val line = session.interim?.text
        if (searchingWithPill && pill.isShown && !line.isNullOrBlank()) pill.message(line)
    }
    private val commands by lazy {
        CommandCenter(
            context = this,
            session = session,
            catalog = (application as VoiceBotApp).appCatalog,
            onShowChoices = {
                searchingWithPill = false
                hidePill()
                if (panel == null && !(application as VoiceBotApp).mainIsResumed()) {
                    enqueueShow(listen = false, resetTrace = true)
                }
            },
            onOpened = {
                searchingWithPill = false
                if (panel != null) scheduleHide()
                else if (pill.isShown) pillHold(1_200L, pillGen)
            },
            onNarrate = { text, searching ->
                if (pill.isShown) {
                    if (searching) searchingWithPill = true
                    pill.message(text)
                }
            },
            onFailed = {
                searchingWithPill = false
                if (pill.isShown) {
                    val last = session.snapshot().lastOrNull { it.role == "bot" }?.text
                    if (!last.isNullOrBlank()) pill.message(last)
                    pillHold(2_000L, pillGen)
                }
            },
        )
    }

    private val session: ChatSession
        get() = (application as VoiceBotApp).session

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        VoiceRuntime.serviceRunning = true
        ensureChannel()
        watchRequests()
        val action = intent?.action
        val replay = ServiceStart.shouldReplay(
            hasIntent = intent != null,
            redelivery = (flags and START_FLAG_REDELIVERY) != 0,
        )
        val listen = replay && (
            action == Actions.VOICE || intent?.getBooleanExtra(Actions.EXTRA_LISTEN, false) == true
            )
        val openChat = intent?.getBooleanExtra(Actions.EXTRA_OPEN_CHAT, false) == true
        val wantMic = listen || microphoneArmed()
        val promoted = enterForeground(wantMic)
        Log.i(
            Logx.TAG,
            "ChatOverlayService command action=${action ?: "restart"} listen=$listen " +
                "microphone=${VoiceRuntime.microphoneType}",
        )
        if (listen) {
            TriggerTrace.mark("service started")
            if (promoted && VoiceRuntime.microphoneType) MicHandoff.markForeground()
            else {
                Log.w(
                    Logx.TAG,
                    "Microphone foreground type was not entered. " +
                        "Listening still starts while the voice activity is in front.",
                )
            }
            TriggerTrace.mark("foreground")
        }
        if (!replay) {
            Log.i(Logx.TAG, "Service restart does not replay a request")
            prepareWarm()
            if (!memoryLogged) logMemory(action ?: "restart")
            refreshDuty()
        } else when (action) {
            Actions.HIDE -> hideAndMaybeStop()
            Actions.INJECT_USER, Actions.SUBMIT -> submitText(intent?.getStringExtra(Actions.EXTRA_TEXT).orEmpty())
            Actions.INJECT_REPLY -> injectReply(intent ?: return START_STICKY)
            Actions.INJECT_SAMPLE -> injectSample()
            Actions.LIBRARY -> library().onUrl(intent?.getStringExtra(Actions.EXTRA_URL).orEmpty())
            Actions.SLEEP -> {
                prepareWarm()
                sleep.onAlarm()
                refreshDuty()
            }
            Actions.EPISODES -> {
                prepareWarm()
                presentEpisodes(fromPanel = false)
                refreshDuty()
            }
            Actions.WARM, Actions.APPLY_KEEP, null -> {
                prepareWarm()
                if (!memoryLogged) logMemory(action ?: "restart")
                refreshDuty()
            }
            else -> {
                prepareWarm()
                val board = intent?.getStringExtra(Actions.EXTRA_BOARD)
                when {
                    board == "watch" -> library().handle(LibraryCommand.Show, fromPill = false, spoken = "")
                    board == "history" -> library().handle(LibraryCommand.HistoryWeek, fromPill = false, spoken = "")
                    openChat -> {
                        hidePill()
                        enqueueShow(listen = false, resetTrace = false)
                    }
                    listen && sleep.cancelByMic() -> Unit
                    listen && offerEpisodeOnMic() -> Unit
                    listen && panel != null -> {
                        hidePill()
                        enqueueShow(listen = true, resetTrace = false)
                    }
                    listen && pill.isShown && speech?.isListening == true -> {
                        Log.i(Logx.TAG, "Second mic press cancelled listening")
                        hidePill()
                    }
                    listen -> enqueuePill()
                    else -> {
                        hidePill()
                        enqueueShow(listen = false, resetTrace = false)
                    }
                }
                refreshDuty()
            }
        }
        val app = application as VoiceBotApp
        if (app.isLibraryReady()) app.playbackKick = { pokePlayback(afterOpen = true) }
        pokePlayback(afterOpen = false)
        return START_STICKY
    }

    override fun onDestroy() {
        val app = application as VoiceBotApp
        if (app.isSessionReady()) {
            app.session.setPendingListener(null)
            app.session.removeListener(pillSessionListener)
        }
        watchingRequests = false
        releaseRequestLock()
        val appKick = application as VoiceBotApp
        if (appKick.isLibraryReady()) appKick.playbackKick = null
        stopPlaybackPoll()
        episodeWatch?.let { main.removeCallbacks(it) }
        episodeWatch = null
        if (sleepStarted) sleep.stop()
        libraryCenter?.shutdown()
        libraryCenter = null
        episodeJobs.shutdownNow()
        houseJobs.shutdownNow()
        playerJobs.shutdownNow()
        cancelPillHold()
        pill.hide()
        hidePanel()
        speech?.destroy()
        speech = null
        prepared = null
        controller = null
        VoiceRuntime.serviceRunning = false
        VoiceRuntime.foreground = false
        VoiceRuntime.microphoneType = false
        VoiceRuntime.types = "none"
        VoiceRuntime.listening = false
        super.onDestroy()
    }

    private fun prepareWarm() {
        val view = prepared ?: inflatePanel() ?: return
        prepared = view
        if (speech == null) {
            speech = SpeechInput(view.context).also { created ->
                created.setRunningListener { listening ->
                    VoiceRuntime.listening = listening
                    refreshDuty()
                }
            }
        }
        speech?.warm()
        ensureController(view)
        controller?.prewarm()
        (application as VoiceBotApp).appCatalog.warmInstalled()
        (application as VoiceBotApp).appCatalog.warmProviders()
        maybeHousekeep()
        pill.warm()
        pill.onBack = { hidePill() }
        ensureBackground()
    }

    private fun ensureBackground() {
        if (!sleepStarted) {
            sleepStarted = true
            sleep.start()
        }
        if (episodesScheduled) return
        episodesScheduled = true
        try {
            EpisodeWorker.ensure(this)
        } catch (error: Exception) {
            Log.w(Logx.TAG, "Episode schedule was not registered", error)
        }
        maybeCheckEpisodes()
    }

    private fun maybeCheckEpisodes() {
        val app = application as VoiceBotApp
        if (!app.isLibraryReady()) return
        if (getSystemService(UserManager::class.java)?.isUserUnlocked == false) return
        if (!SettingsStore.read(this).notifyEpisodes) return
        val last = SettingsStore.episodeCheckAt(this)
        val due = System.currentTimeMillis() - last > 20L * 60L * 60L * 1000L
        if (!due) {
            presentEpisodes(fromPanel = false)
            return
        }
        episodeJobs.execute {
            try {
                EpisodeSync.check(this, app.library)
            } catch (error: Exception) {
                Log.i(Logx.TAG, "Episode check skipped: ${error.javaClass.simpleName}")
            }
            main.post { presentEpisodes(fromPanel = false) }
        }
    }

    private fun offerEpisodeOnMic(): Boolean {
        if (lastPlayState != "none" || sleep.blocking()) return false
        return presentEpisodes(fromPanel = false)
    }

    private fun presentEpisodes(fromPanel: Boolean): Boolean {
        val app = application as VoiceBotApp
        if (!app.isLibraryReady() || !SettingsStore.read(this).notifyEpisodes) return false
        if (sleep.blocking()) return false
        val pending = EpisodeRules.nextPending(app.library.items(), app.library.history()) ?: return false
        val playing = lastPlayState == "playing" || lastPlayState == "paused"
        if (!fromPanel && (playing || lastPlayState != "none")) {
            watchForIdleNotice()
            return false
        }
        if (speech?.isListening == true && !fromPanel) return false
        val shown = showNote(EpisodeRules.text(pending.title, pending.mark, pending.where), 4_000L)
        if (!shown) return false
        app.library.markAnnounced(pending.id)
        if (EpisodeRules.nextPending(app.library.items(), app.library.history()) != null) watchForIdleNotice()
        return true
    }

    private fun watchForIdleNotice() {
        if (episodeWatch != null) return
        val task = Runnable {
            episodeWatch = null
            episodeJobs.execute {
                val body = try {
                    playerControl.readStatus()
                } catch (_: Exception) {
                    null
                }
                main.post {
                    if (body != null) lastPlayState = body.state ?: "none"
                    if (lastPlayState == "none") presentEpisodes(fromPanel = false)
                    else if (hasPendingEpisode()) watchForIdleNotice()
                }
            }
        }
        episodeWatch = task
        main.postDelayed(task, 15_000L)
    }

    private fun hasPendingEpisode(): Boolean {
        val app = application as VoiceBotApp
        if (!app.isLibraryReady()) return false
        return EpisodeRules.nextPending(app.library.items(), app.library.history()) != null
    }

    private fun showNote(text: String, holdMs: Long): Boolean {
        val gen = ++pillGen
        if (!pill.show()) return false
        pill.onBack = {
            hidePill()
            refreshDuty()
        }
        pill.message(text)
        if (holdMs > 0L) pillHold(holdMs, gen)
        refreshDuty()
        return true
    }

    private fun inflatePanel(): View? {
        return try {
            val themed = ContextThemeWrapper(this, R.style.Theme_VoiceBot)
            LayoutInflater.from(themed).inflate(R.layout.view_chat_panel, null)
        } catch (error: Exception) {
            Log.e(Logx.TAG, "Could not pre-inflate the chat panel", error)
            null
        }
    }

    private fun enqueueShow(listen: Boolean, resetTrace: Boolean) {
        if (resetTrace) TriggerTrace.begin("show requested") else TriggerTrace.mark("show requested")
        if (listen) pendingListen = true
        if (panel != null) {
            showPosted = false
            val startListening = pendingListen
            pendingListen = false
            showPanel(startListening)
            return
        }
        if (VoiceTriggerActivity.isResumed()) {
            if (!waitingForTrigger) {
                waitingForTrigger = true
                Log.i(Logx.TAG, "Deferring the overlay until the mic trampoline has finished")
                VoiceTriggerActivity.runWhenHidden {
                    waitingForTrigger = false
                    main.post { presentDeferred() }
                }
            }
            return
        }
        if (showPosted) return
        showPosted = true
        main.post { presentDeferred() }
    }

    private fun presentDeferred() {
        showPosted = false
        if (suppressShow) {
            suppressShow = false
            pendingListen = false
            refreshDuty()
            return
        }
        val listen = pendingListen
        pendingListen = false
        if (!showPanel(listen)) {
            Log.w(Logx.TAG, "Overlay was not attached")
        }
        refreshDuty()
    }

    private fun enqueuePill() {
        TriggerTrace.mark("show requested")
        pendingPill = true
        if (VoiceTriggerActivity.isResumed()) {
            if (!waitingForTrigger) {
                waitingForTrigger = true
                Log.i(Logx.TAG, "Deferring the pill until the mic trampoline has finished")
                VoiceTriggerActivity.runWhenHidden {
                    waitingForTrigger = false
                    main.post { presentPill() }
                }
            }
            return
        }
        if (pillPosted) return
        pillPosted = true
        main.post { presentPill() }
    }

    private fun presentPill() {
        pillPosted = false
        if (!pendingPill) {
            refreshDuty()
            return
        }
        beginPill()
        pendingPill = false
        refreshDuty()
    }

    private fun beginPill() {
        cancelHide()
        cancelPillHold()
        searchingWithPill = false
        val gen = ++pillGen
        if (!pill.show()) {
            pendingPill = false
            return
        }
        watchFirstFrame(pill.content())
        pill.onBack = {
            hidePill()
            refreshDuty()
        }
        pill.listening()
        val talker = speech
        if (talker == null) {
            pill.message(getString(R.string.speech_unavailable))
            pillHold(2_000L, gen)
            return
        }
        talker.start(
            onPartial = { text -> if (gen == pillGen) pill.partial(text) },
            onFinal = { text -> if (gen == pillGen) dispatch(text, fromPill = true) },
            reportError = { message ->
                if (gen != pillGen) return@start
                pill.message(message)
                val hold = if (message == getString(R.string.speech_missed)) {
                    SpeechRetry.SILENCE_HOLD_MS
                } else {
                    SpeechRetry.ERROR_HOLD_MS
                }
                pillHold(hold, gen)
            },
            onLevel = { level -> if (gen == pillGen) pill.level(level) },
            onReady = { MicHandoff.markSpeechReady() },
            onEnd = { if (gen == pillGen) pill.recognizing() },
        )
    }

    private fun hidePill() {
        pillGen++
        cancelPillHold()
        searchingWithPill = false
        pendingPill = false
        val stopSpeech = speech?.isListening == true && panel == null
        pill.hide()
        if (stopSpeech) speech?.stop()
    }

    private fun pillHold(delayMs: Long, gen: Int) {
        cancelPillHold()
        val run = Runnable {
            pillHoldTask = null
            if (gen != pillGen || !pill.isShown) return@Runnable
            hidePill()
            refreshDuty()
        }
        pillHoldTask = run
        main.postDelayed(run, delayMs)
    }

    private fun library(): LibraryCenter {
        libraryCenter?.let { return it }
        val app = application as VoiceBotApp
        val created = LibraryCenter(
            context = this,
            session = session,
            store = app.library,
            player = playerControl,
            jobs = playerJobs,
            main = main,
            host = object : LibraryCenter.Host {
                override fun confirm(text: String, holdMs: Long) = showConfirmation(text, holdMs)
                override fun hold(ms: Long) {
                    if (pill.isShown) pillHold(ms, pillGen)
                }
                override fun generation(): Int = pillGen
                override fun board(spoken: String, id: String, text: String, cards: List<ResultCard>) {
                    showLibraryBoard(spoken, id, text, cards)
                }
                override fun card(): ResultCard? = controller?.activeCard()
                override fun note(spoken: String, text: String) {
                    session.noteExchange(spoken, text, emptyList())
                }
                override fun beginSearch(text: String) {
                    if (pill.isShown) {
                        searchingWithPill = true
                        pill.message(text)
                    }
                }
                override fun panelOpen(): Boolean = panel != null
                override fun opened() = hideAndMaybeStop()

                override fun recommend(spoken: String) {
                    if (pill.isShown) {
                        searchingWithPill = true
                        pill.message(getString(R.string.pill_picking))
                    }
                    val started = session.submitUser(spoken)
                    if (!started) {
                        searchingWithPill = false
                        if (pill.isShown) {
                            val reason = session.snapshot().lastOrNull { it.role == "bot" }?.text
                                ?: getString(R.string.transport_stopped)
                            pill.message(reason)
                            pillHold(2_000L, pillGen)
                        }
                    }
                }
            },
        )
        libraryCenter = created
        return created
    }

    private fun showConfirmation(text: String, holdMs: Long) {
        searchingWithPill = false
        cancelHide()
        if (showPosted) suppressShow = true
        hidePanel()
        val gen = ++pillGen
        if (!pill.show()) {
            session.noteExchange("", text, emptyList())
            refreshDuty()
            return
        }
        pill.onBack = {
            hidePill()
            refreshDuty()
        }
        pill.message(text)
        if (holdMs > 0L) pillHold(holdMs, gen)
        refreshDuty()
    }

    private fun showLibraryBoard(spoken: String, id: String, text: String, cards: List<ResultCard>) {
        suppressShow = false
        searchingWithPill = false
        hidePill()
        session.showBoard(spoken, id, text, cards)
        if (panel == null) enqueueShow(listen = false, resetTrace = true)
        else controller?.focusFirstCard()
        refreshDuty()
    }

    private fun pokePlayback(afterOpen: Boolean) {
        val app = application as VoiceBotApp
        if (!app.isSessionReady() || !app.isLibraryReady()) return
        val remember = SettingsStore.read(this).rememberHistory
        if (!remember) {
            playbackTries = 0
            stopPlaybackPoll()
        }
        if (afterOpen && remember) playbackTries = maxOf(playbackTries, 8)
        playerJobs.execute {
            val body = try {
                playerControl.readStatus()
            } catch (error: Exception) {
                Log.w(Logx.TAG, "Player status failed", error)
                null
            }
            val active = body != null && body.ok && (body.state == "playing" || body.state == "paused")
            val smart = body != null && LibraryRules.isSmartTube(body.packageName)
            val watch = if (body == null) {
                null
            } else {
                LibraryRules.playableUrl(body.url)
                    ?: LibraryRules.youtubeWatch(body.videoId).takeIf { smart }
            }
            val videoId = LibraryRules.videoIdOf(watch) ?: LibraryRules.youtubeId(body?.videoId)
            val canRecord = body != null && (!body.title.isNullOrBlank() || (smart && videoId != null))
            if (remember && active && canRecord) {
                try {
                    val sameVideo = if (videoId == null) {
                        null
                    } else {
                        app.library.history().firstOrNull { entry ->
                            LibraryRules.videoIdOf(entry.openUrl) == videoId &&
                                LibraryRules.keepPlayTitle(entry.title)
                        }?.title
                    }
                    val resolved = if (
                        smart && videoId != null &&
                        LibraryRules.realTitle(body.title) == null &&
                        sameVideo == null
                    ) {
                        HistoryResolve.lookupVideo(videoId)?.title
                    } else {
                        null
                    }
                    val title = LibraryRules.playbackTitle(body.title, sameVideo, resolved)
                    app.library.notePlayback(
                        PlaySample(
                            packageName = body.packageName,
                            title = title,
                            positionMs = body.positionMs ?: 0L,
                            durationMs = body.durationMs ?: 0L,
                            openUrl = watch,
                        ),
                    )
                } catch (error: Exception) {
                    Log.w(Logx.TAG, "History update failed", error)
                }
            }
            main.post {
                if (body != null) lastPlayState = body.state ?: "none"
                if (!remember) {
                    if (lastPlayState == "none") presentEpisodes(fromPanel = false)
                    return@post
                }
                if (active) {
                    playbackTries = 0
                    schedulePlaybackPoll(LibraryRules.POLL_MS)
                } else if (playbackTries > 0) {
                    playbackTries -= 1
                    schedulePlaybackPoll(2_000L)
                } else {
                    stopPlaybackPoll()
                    if (lastPlayState == "none") presentEpisodes(fromPanel = false)
                    maybeHousekeep()
                }
            }
        }
    }

    private fun schedulePlaybackPoll(delayMs: Long) {
        pollTask?.let { main.removeCallbacks(it) }
        val task = Runnable {
            pollTask = null
            pokePlayback(afterOpen = false)
        }
        pollTask = task
        main.postDelayed(task, delayMs)
    }

    /**
     * At most once a day, and only while idle. Playback is checked again off the main thread
     * before any file is rewritten. Nothing is drawn.
     */
    private fun maybeHousekeep() {
        if (housekeepingQueued || panel != null) return
        if (StorageTrim.playing(lastPlayState)) return
        val now = System.currentTimeMillis()
        if (!StorageTrim.due(SettingsStore.housekeepingAt(this), now)) return
        housekeepingQueued = true
        houseJobs.execute {
            try {
                val app = application as VoiceBotApp
                if (!app.isSessionReady() || !app.isLibraryReady()) return@execute
                val body = try {
                    playerControl.readStatus()
                } catch (_: Exception) {
                    null
                }
                if (StorageTrim.playing(body?.state)) return@execute
                val started = System.currentTimeMillis()
                if (!StorageTrim.due(SettingsStore.housekeepingAt(this), started)) return@execute
                val freed = app.sweepStorage(started)
                SettingsStore.setHousekeepingAt(this, started)
                Log.i(Logx.TAG, "Housekeeping freed $freed bytes")
            } finally {
                housekeepingQueued = false
            }
        }
    }

    private fun stopPlaybackPoll() {
        pollTask?.let { main.removeCallbacks(it) }
        pollTask = null
    }

    private fun cancelPillHold() {
        pillHoldTask?.let { main.removeCallbacks(it) }
        pillHoldTask = null
    }

    private fun showPanel(listen: Boolean): Boolean {
        if (panel != null) {
            TriggerTrace.mark("addView")
            TriggerTrace.mark("window attached")
            controller?.focusMic()
            if (listen) {
                Log.i(Logx.TAG, "Overlay already open. Restarting speech recognition.")
                controller?.beginListening()
            }
            return true
        }
        if (!Settings.canDrawOverlays(this)) {
            Log.w(
                Logx.TAG,
                "SYSTEM_ALERT_WINDOW is not granted. Overlay was not shown, so the chat cannot " +
                    "be drawn over video. Opening MainActivity may pause playback. Grant with: " +
                    "adb shell appops set $packageName SYSTEM_ALERT_WINDOW allow",
            )
            return false
        }
        val view = prepared ?: return false
        try {
            if (view.parent != null) {
                windowManager?.removeView(view)
            }
            val wm = getSystemService(WindowManager::class.java)
            val metrics = resources.displayMetrics
            val screenW = metrics.widthPixels.coerceAtLeast(1)
            val screenH = metrics.heightPixels.coerceAtLeast(1)
            val width = OverlayDuty.panelWidthPx(screenW)
            val params = WindowManager.LayoutParams(
                width,
                screenH,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                OverlayWindow.flags(),
                PixelFormat.TRANSLUCENT,
            )
            params.gravity = Gravity.TOP or Gravity.END
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
            if (Build.VERSION.SDK_INT >= 28) {
                params.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= 30) {
                params.fitInsetsTypes = 0
                params.fitInsetsSides = 0
            }
            val started = SystemClock.elapsedRealtime()
            wm.addView(view, params)
            TriggerTrace.mark("addView")
            Log.i(Logx.TAG, "addView returned in ${SystemClock.elapsedRealtime() - started}ms")
            windowManager = wm
            panel = view
            watchFirstFrame(view, panelWindow = true)
            TriggerTrace.mark("window attached")
            ensureController(view)
            val boundAt = SystemClock.elapsedRealtime()
            controller?.attach()
            Log.i(Logx.TAG, "Panel content bound in ${SystemClock.elapsedRealtime() - boundAt}ms")
            if (listen) controller?.beginListening() else presentEpisodes(fromPanel = true)
            Log.i(
                Logx.TAG,
                "Overlay shown ${width}x$screenH on screen ${screenW}x$screenH. " +
                    "No activity was started, so this app does not pause the player. " +
                    (if (listen) "Speech recognition started. " else "") +
                    "The overlay takes D-pad focus until it is closed.",
            )
            return true
        } catch (error: Exception) {
            Log.e(Logx.TAG, "Failed to add the overlay window", error)
            panel = null
            return false
        }
    }

    private fun watchFirstFrame(view: View, panelWindow: Boolean = false) {
        frameLogged = false
        val mark = {
            if (!frameLogged) {
                frameLogged = true
                TriggerTrace.mark("first frame drawn")
                if (panelWindow) {
                    Log.i(Logx.TAG, PanelTiming.firstFrameLine(TriggerTrace.elapsed()))
                }
            }
        }
        view.viewTreeObserver.addOnDrawListener(object : ViewTreeObserver.OnDrawListener {
            override fun onDraw() {
                mark()
                view.post {
                    if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnDrawListener(this)
                }
            }
        })
        if (Build.VERSION.SDK_INT >= 29) {
            view.viewTreeObserver.registerFrameCommitCallback { mark() }
        }
    }

    private fun ensureController(view: View) {
        if (controller != null) return
        val talker = speech ?: return
        val app = application as VoiceBotApp
        controller = ChatPanelController(
            root = view,
            session = app.session,
            imageLoader = app.imageLoader,
            host = object : ChatPanelController.Host {
                override fun onClose() = hideAndMaybeStop()

                override fun onOpenSettings() {
                    Log.i(
                        Logx.TAG,
                        "Opening settings from the overlay starts an activity and may pause the player.",
                    )
                    hidePanel()
                    startActivity(
                        Intent(this@ChatOverlayService, SettingsActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                    refreshDuty()
                }

                override fun onContentOpened() = hideAndMaybeStop()

                override fun submitUser(text: String) {
                    dispatch(text, fromPill = false)
                }

                override fun prepareMicrophone() {
                    if (VoiceRuntime.microphoneType) {
                        MicHandoff.markForeground()
                        return
                    }
                    val ok = enterForeground(true)
                    if (ok && VoiceRuntime.microphoneType) MicHandoff.markForeground()
                }

                override fun onSpeechReady() {
                    MicHandoff.markSpeechReady()
                }

                override fun onWatchlist() {
                    library().handle(LibraryCommand.Show, fromPill = false, spoken = "")
                }

                override fun onLibrary(url: String): Boolean {
                    library().onUrl(url)
                    return true
                }

                override fun onSaveCard(card: ResultCard) {
                    library().saveCard(card)
                }
            },
            speech = talker,
        )
    }

    private fun submitText(text: String) {
        Log.i(Logx.TAG, "User message length=${text.length}")
        dispatch(text, fromPill = false)
    }

    private fun dispatch(text: String, fromPill: Boolean) {
        val spoken = text.trim()
        if (spoken.isEmpty()) {
            if (!fromPill) session.submitUser(text)
            else {
                pill.message(getString(R.string.speech_error_nomatch))
                pillHold(2_000L, pillGen)
            }
            return
        }
        if (ChatPhrases.isOpenChat(spoken)) {
            Log.i(Logx.TAG, "Open chat phrase")
            hidePill()
            enqueueShow(listen = false, resetTrace = true)
            refreshDuty()
            return
        }
        when (val screen = ScreenPhrases.parse(spoken)) {
            ScreenCommand.Settings -> {
                Log.i(Logx.TAG, "Open voiceBot settings")
                openOwnScreen(SettingsActivity::class.java)
                return
            }
            ScreenCommand.Help -> {
                Log.i(Logx.TAG, "Open command help")
                openOwnScreen(HelpActivity::class.java)
                return
            }
            null -> Unit
        }
        val power = PowerCommands.parse(spoken)
        if (power != null) {
            Log.i(Logx.TAG, "Power command ${power.javaClass.simpleName}")
            sleep.handle(power)
            refreshDuty()
            return
        }
        if (EpisodeCommands.parse(spoken)) {
            Log.i(Logx.TAG, "New episode question")
            library().showFresh(fromPill, spoken)
            refreshDuty()
            return
        }
        val listed = libraryTitles()
        val libraryCmd = LibraryCommands.parse(spoken, listed)
        if (libraryCmd != null) {
            Log.i(Logx.TAG, "Library command ${libraryCmd.javaClass.simpleName}")
            library().handle(libraryCmd, fromPill, spoken)
            refreshDuty()
            return
        }
        if (LibraryCommands.unparsedList(spoken)) {
            Log.i(Logx.TAG, "Library command unrecognized")
            showConfirmation(getString(R.string.list_unparsed), 4_500L)
            refreshDuty()
            return
        }
        val player = PlayerCommands.parse(spoken)
        if (player != null) {
            runPlayer(player, fromPill, spoken)
            return
        }
        if (StorageTrim.playing(lastPlayState) && PlayerCommands.blocksBridge(spoken)) {
            Log.i(Logx.TAG, "Player phrase stays off the bridge")
            showConfirmation(PlayerMessages.UNPARSED, 2_000L)
            refreshDuty()
            return
        }
        cancelHide()
        if (commands.handle(spoken) { forwardPhrase(spoken, fromPill) }) {
            refreshDuty()
            return
        }
        forwardPhrase(spoken, fromPill)
    }

    private fun openOwnScreen(activity: Class<*>) {
        hidePill()
        hidePanel()
        try {
            startActivity(
                Intent(this, activity).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (error: Exception) {
            Log.w(Logx.TAG, "Could not open ${activity.simpleName}", error)
        }
        refreshDuty()
    }

    private fun forwardPhrase(spoken: String, fromPill: Boolean) {
        if (fromPill && pill.isShown) {
            searchingWithPill = true
            val mood = MoodPhrases.isMood(spoken)
            pill.message(
                if (mood) getString(R.string.pill_picking) else "$spoken · ${getString(R.string.pill_searching)}",
            )
        }
        val started = session.submitUser(spoken)
        if (!started) {
            searchingWithPill = false
            if (fromPill && pill.isShown) {
                val reason = session.snapshot().lastOrNull { it.role == "bot" }?.text
                    ?: getString(R.string.transport_stopped)
                pill.message(reason)
                pillHold(2_000L, pillGen)
            }
            refreshDuty()
        }
    }

    private fun runPlayer(command: PlayerCommand, fromPill: Boolean, spoken: String) {
        searchingWithPill = false
        cancelHide()
        cancelPillHold()
        val preview = PlayerCommands.label(command)
        Log.i(Logx.TAG, "Player command ${command.javaClass.simpleName} label=$preview")
        val gen = pillGen
        if (fromPill) pill.message(preview) else session.noteExchange(spoken, preview, emptyList())
        playerJobs.execute {
            val message = try {
                playerControl.perform(command)
            } catch (error: Exception) {
                Log.w(Logx.TAG, "Player command failed", error)
                PlayerMessages.FAILED
            }
            Log.i(Logx.TAG, "Player result $message")
            main.post {
                val slow = PlayerMessages.slow(message)
                if (fromPill) {
                    if (gen != pillGen || !pill.isShown) return@post
                    pill.message(message)
                    pillHold(if (slow) 2_000L else 1_200L, gen)
                } else if (message != preview) {
                    session.noteExchange("", message, emptyList())
                }
                refreshDuty()
            }
        }
    }

    private fun cancelHide() {
        hidePosted?.let { main.removeCallbacks(it) }
        hidePosted = null
    }

    private fun scheduleHide() {
        cancelHide()
        val run = Runnable {
            hidePosted = null
            hidePanel()
            refreshDuty()
        }
        hidePosted = run
        main.postDelayed(run, 1_000)
    }

    private fun injectReply(intent: Intent) {
        try {
            val reply = DebugCommands.readReply(this, intent)
            if (reply == null) {
                Log.w(Logx.TAG, "INJECT_REPLY had no reply_json, reply_b64, file, or text")
                refreshDuty()
                return
            }
            Log.i(Logx.TAG, "INJECT_REPLY id=${reply.id} cards=${reply.cards.size}")
            session.deliver(reply)
        } catch (error: ProtocolException) {
            Log.w(Logx.TAG, "INJECT_REPLY rejected: ${error.message}")
            session.fail(error.message ?: "Не удалось прочитать ответ")
        }
        revealResult()
        refreshDuty()
    }

    private fun injectSample() {
        Log.i(Logx.TAG, "INJECT_SAMPLE")
        session.deliverSample(DebugCommands.readSample(this))
        revealResult()
        refreshDuty()
    }

    private fun watchRequests() {
        if (watchingRequests) return
        watchingRequests = true
        session.setPendingListener { active ->
            if (active) onPendingStarted() else onPendingFinished()
        }
        session.addListener(pillSessionListener)
    }

    private fun onPendingStarted() {
        acquireRequestLock()
        enterForeground(microphoneArmed())
        Log.i(Logx.TAG, "HTTP send-and-poll is running inside the foreground service")
    }

    private fun onPendingFinished() {
        releaseRequestLock()
        Log.i(Logx.TAG, "Request finished")
        val hide = session.consumeHide()
        if (hide) {
            searchingWithPill = false
            if (panel != null) scheduleHide()
            else if (pill.isShown) {
                val last = session.snapshot().lastOrNull { it.role == "bot" }?.text
                if (!last.isNullOrBlank()) pill.message(last)
                pillHold(1_200L, pillGen)
            }
        } else if (searchingWithPill && pill.isShown && panel == null) {
            searchingWithPill = false
            hidePill()
            revealResult()
        } else {
            searchingWithPill = false
            revealResult()
        }
        refreshDuty()
    }

    private fun revealResult() {
        if (pill.isShown) hidePill()
        val mainResumed = (application as VoiceBotApp).mainIsResumed()
        if (!OverlayDuty.showResult(panelVisible = panel != null, mainResumed = mainResumed)) return
        Log.i(Logx.TAG, "Showing the panel with the result")
        enqueueShow(listen = false, resetTrace = true)
    }

    private fun hideAndMaybeStop() {
        hidePill()
        hidePanel()
        refreshDuty()
    }

    private fun microphoneArmed(): Boolean {
        return OverlayDuty.holdMicrophone(
            VoiceRuntime.listening,
            pendingListen || pendingPill || waitingForTrigger,
        )
    }

    private fun libraryTitles(): List<String> {
        val app = application as VoiceBotApp
        if (!app.isLibraryReady()) return emptyList()
        return app.library.items().map { it.title }
    }

    private fun refreshDuty() {
        if (refreshing) return
        refreshing = true
        try {
            val warm = keepWarm()
            val visible = panel != null || pill.isShown || pendingListen || pendingPill || waitingForTrigger
            val pending = session.hasPendingRequest()
            if (!pending) releaseRequestLock()
            if (!OverlayDuty.keepAlive(visible, pending, warm)) {
                Log.i(Logx.TAG, "Chat service stopping. Panel hidden, nothing pending, keep-warm off.")
                releaseRequestLock()
                VoiceRuntime.foreground = false
                VoiceRuntime.microphoneType = false
                VoiceRuntime.types = "none"
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return
            }
            val mic = microphoneArmed()
            enterForeground(mic)
        } finally {
            refreshing = false
        }
    }

    private fun keepWarm(): Boolean {
        return try {
            SettingsStore.read(this).keepWarm
        } catch (error: Exception) {
            Log.w(Logx.TAG, "Keep-warm setting unreadable. Staying up.", error)
            true
        }
    }

    private fun notificationText(): String {
        return when {
            session.hasPendingRequest() -> getString(R.string.waiting)
            panel != null || pill.isShown -> getString(R.string.notification_showing)
            else -> getString(R.string.notification_warm)
        }
    }

    private fun acquireRequestLock() {
        try {
            val lock = wakeLock ?: getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "voicebot:request")
                .also {
                    it.setReferenceCounted(false)
                    wakeLock = it
                }
            lock.acquire(OverlayDuty.REQUEST_WAKE_MS)
            Log.i(Logx.TAG, "Partial wake lock held for ${OverlayDuty.REQUEST_WAKE_MS}ms")
        } catch (error: Exception) {
            Log.w(Logx.TAG, "Could not acquire the partial wake lock", error)
        }
    }

    private fun releaseRequestLock() {
        val lock = wakeLock ?: return
        try {
            if (lock.isHeld) {
                lock.release()
                Log.i(Logx.TAG, "Partial wake lock released")
            }
        } catch (error: Exception) {
            Log.w(Logx.TAG, "Could not release the partial wake lock", error)
        }
    }

    private fun hidePanel() {
        val view = panel
        panel = null
        controller?.detach()
        val app = application as VoiceBotApp
        if (app.isSessionReady()) {
            app.imageLoader.clear(recycle = !app.mainIsStarted())
        }
        if (view != null) {
            try {
                windowManager?.removeView(view)
            } catch (error: Exception) {
                Log.w(Logx.TAG, "removeView failed", error)
            }
        }
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) != null) return
        val channel = NotificationChannel(
            CHANNEL,
            getString(R.string.notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        channel.setSound(null, null)
        channel.setShowBadge(false)
        manager.createNotificationChannel(channel)
    }

    private fun enterForeground(microphone: Boolean): Boolean {
        return try {
            promote(microphone && Build.VERSION.SDK_INT >= 30)
            true
        } catch (error: Exception) {
            if (microphone) {
                Log.w(Logx.TAG, "Microphone foreground type was rejected. Staying on specialUse.", error)
                if (VoiceRuntime.microphoneType) return true
                try {
                    promote(false)
                } catch (again: Exception) {
                    Log.e(Logx.TAG, "startForeground failed", again)
                }
                false
            } else {
                Log.e(Logx.TAG, "startForeground failed", error)
                false
            }
        }
    }

    private fun promote(microphone: Boolean) {
        val notification = buildNotification(notificationText())
        if (Build.VERSION.SDK_INT >= 29) {
            val types = if (microphone) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            startForeground(NOTIFICATION_ID, notification, types)
            VoiceRuntime.types = if (microphone) "specialUse|microphone" else "specialUse"
            VoiceRuntime.microphoneType = microphone
        } else {
            startForeground(NOTIFICATION_ID, notification)
            VoiceRuntime.types = "untyped"
            VoiceRuntime.microphoneType = false
        }
        VoiceRuntime.foreground = true
        VoiceRuntime.serviceRunning = true
    }

    private fun buildNotification(text: String): Notification {
        val show = PendingIntent.getService(
            this,
            1,
            Intent(this, ChatOverlayService::class.java).setAction(Actions.SHOW),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val hide = PendingIntent.getService(
            this,
            2,
            Intent(this, ChatOverlayService::class.java).setAction(Actions.HIDE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(show)
            .addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_stat),
                    getString(R.string.hide_panel),
                    hide,
                ).build(),
            )
            .build()
    }

    private fun logMemory(reason: String) {
        memoryLogged = true
        try {
            val info = getSystemService(ActivityManager::class.java)
                .getProcessMemoryInfo(intArrayOf(Process.myPid()))
            val pssKb = info.firstOrNull()?.totalPss ?: return
            Log.i(Logx.TAG, "Memory $reason totalPss=${pssKb}KB")
        } catch (error: Exception) {
            Log.w(Logx.TAG, "Memory read failed", error)
        }
    }

    companion object {
        private const val CHANNEL = "voicebot"
        private const val NOTIFICATION_ID = 42
    }
}
