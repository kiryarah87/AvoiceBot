package dev.voicebot.tv

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.util.Log
import dev.voicebot.tv.apps.AppCatalog
import dev.voicebot.tv.data.SettingsStore
import dev.voicebot.tv.data.TranscriptStore
import dev.voicebot.tv.library.LibraryContext
import dev.voicebot.tv.library.LibraryStore
import dev.voicebot.tv.library.OpenLog
import dev.voicebot.tv.session.ChatSession
import dev.voicebot.tv.speech.SpeechInput
import dev.voicebot.tv.transport.DebugMailbox
import dev.voicebot.tv.ui.ImageLoader
import dev.voicebot.tv.voice.KeepAlive
import java.io.File

class VoiceBotApp : Application() {
    lateinit var session: ChatSession
        private set

    lateinit var imageLoader: ImageLoader
        private set

    lateinit var appCatalog: AppCatalog
        private set

    internal lateinit var library: LibraryStore
        private set

    var playbackKick: (() -> Unit)? = null

    private val packageWatcher = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!::appCatalog.isInitialized) return
            Log.i(Logx.TAG, "App catalog refresh after ${intent?.action}")
            appCatalog.refresh()
        }
    }

    @Volatile
    var resumedActivity: String? = null
        private set

    @Volatile
    private var started = false

    @Volatile
    private var mainStarted = false

    fun mainIsResumed(): Boolean = resumedActivity == MainActivity::class.java.name

    fun mainIsStarted(): Boolean = mainStarted

    fun isSessionReady(): Boolean = started

    fun isLibraryReady(): Boolean = ::library.isInitialized

    /** Chat transcript, watch history past 180 days, and the poster disk cache. No UI. */
    fun sweepStorage(now: Long): Long {
        if (!::imageLoader.isInitialized) return 0L
        var freed = 0L
        if (isSessionReady()) freed += session.trimStored(now)
        if (isLibraryReady()) freed += library.dropOldHistory(now)
        freed += imageLoader.sweepDisk(cacheDir, now)
        return freed
    }

    override fun onCreate() {
        super.onCreate()
        appCatalog = AppCatalog(this)
        val packages = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(packageWatcher, packages, RECEIVER_EXPORTED)
        } else {
            registerReceiver(packageWatcher, packages)
        }
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                resumedActivity = activity.javaClass.name
            }

            override fun onActivityPaused(activity: Activity) {
                if (resumedActivity == activity.javaClass.name) resumedActivity = null
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) {
                if (activity is MainActivity) mainStarted = true
            }

            override fun onActivityStopped(activity: Activity) {
                if (activity is MainActivity) mainStarted = false
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        ensureStarted()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!started) return
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) imageLoader.onTrimMemory(level)
    }

    fun ensureStarted() {
        if (started) return
        synchronized(this) {
            if (started) return
            if (getSystemService(UserManager::class.java)?.isUserUnlocked != true) {
                Log.i(Logx.TAG, "User is locked. Chat storage stays closed until unlock.")
                return
            }
            startSession()
            started = true
            KeepAlive.start(this, "application")
        }
    }

    private fun startSession() {
        val log: (String) -> Unit = { line -> Log.i(Logx.TAG, line) }
        val internal = File(filesDir, "voicebot")
        val external = getExternalFilesDir(null)?.let { File(it, "voicebot") }
        val transcript = TranscriptStore(File(internal, DebugMailbox.TRANSCRIPT), log)
        val mailbox = DebugMailbox(internal, external, log)
        imageLoader = ImageLoader(cacheDir)
        session = ChatSession(
            context = this,
            transcript = transcript,
            mailbox = mailbox,
            externalTranscript = external?.let { File(it, DebugMailbox.TRANSCRIPT) },
            main = Handler(Looper.getMainLooper()),
            log = log,
        )
        library = LibraryStore(this)
        session.contextSource = { LibraryContext.build(library.items(), library.history()) }
        OpenLog.sink = sink@{ media ->
            if (!SettingsStore.read(this).rememberHistory) return@sink
            library.recordOpen(media)
            playbackKick?.invoke()
        }
        session.start()
        appCatalog.warmInstalled()
        appCatalog.warmProviders()
        SpeechInput.probe(this)
        Log.i(Logx.TAG, "voiceBot started. ${mailbox.describe()}")
    }
}
