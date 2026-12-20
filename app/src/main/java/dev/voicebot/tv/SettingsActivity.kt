package dev.voicebot.tv

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.ImageView
import dev.voicebot.tv.data.AppSettings
import dev.voicebot.tv.data.SettingsStore
import dev.voicebot.tv.data.TransportMode
import dev.voicebot.tv.databinding.ActivitySettingsBinding
import dev.voicebot.tv.library.LibraryLaunch
import dev.voicebot.tv.library.WatchItem
import dev.voicebot.tv.overlay.ChatOverlayService
import dev.voicebot.tv.apps.AliasTable
import dev.voicebot.tv.speech.RecognizerRoute

class SettingsActivity : Activity() {
    private lateinit var binding: ActivitySettingsBinding
    private var selected = TransportMode.DEBUG
    private var recognizerId = ""
    private var keepWarm = true
    private var rememberHistory = true
    private var notifyEpisodes = true
    private var sleepFade = true
    private var standbyKeycode = 223
    private val recognizerChecks = mutableListOf<Pair<String, ImageView>>()

    override fun onResume() {
        super.onResume()
        if (::binding.isInitialized) paintWatchList()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        fitColumn()
        val current = SettingsStore.read(this)
        binding.urlField.setText(current.httpBaseUrl)
        binding.tokenField.setText(current.httpToken)
        select(current.transport)
        bindRecognizer(current.recognizerId)
        keepWarm = current.keepWarm
        paintKeepWarm()
        rememberHistory = current.rememberHistory
        notifyEpisodes = current.notifyEpisodes
        sleepFade = current.sleepFade
        standbyKeycode = current.standbyKeycode
        paintHistory()
        paintSleep()
        paintWatchList()
        binding.aliasField.setText(
            current.appAliases.trim().ifBlank { AliasTable.defaultText() },
        )
        binding.keepWarm.setOnClickListener {
            keepWarm = !keepWarm
            paintKeepWarm()
        }
        binding.rememberHistory.setOnClickListener {
            rememberHistory = !rememberHistory
            paintHistory()
        }
        binding.notifyEpisodes.setOnClickListener {
            notifyEpisodes = !notifyEpisodes
            paintSleep()
        }
        binding.sleepFade.setOnClickListener {
            sleepFade = !sleepFade
            paintSleep()
        }
        binding.standbySleep.setOnClickListener {
            standbyKeycode = 223
            paintSleep()
        }
        binding.standbyPower.setOnClickListener {
            standbyKeycode = 26
            paintSleep()
        }
        binding.watchOpen.setOnClickListener { openBoard("watch") }
        binding.clearHistory.setOnClickListener {
            binding.historyConfirm.visibility = View.VISIBLE
            binding.historyYes.requestFocus()
        }
        binding.historyYes.setOnClickListener {
            val app = application as VoiceBotApp
            if (app.isLibraryReady()) app.library.clearHistory()
            binding.historyConfirm.visibility = View.GONE
            binding.settingsStatus.text = "История очищена"
        }
        binding.historyNo.setOnClickListener {
            binding.historyConfirm.visibility = View.GONE
        }
        binding.modeDebug.setOnClickListener { select(TransportMode.DEBUG) }
        binding.modeHttp.setOnClickListener { select(TransportMode.HTTP) }
        binding.urlField.setOnFocusChangeListener { _, hasFocus ->
            binding.urlRow.isActivated = hasFocus
            binding.urlField.isActivated = hasFocus
        }
        binding.tokenField.setOnFocusChangeListener { _, hasFocus ->
            binding.tokenRow.isActivated = hasFocus
            binding.tokenField.isActivated = hasFocus
        }
        binding.helpButton.setOnClickListener {
            startActivity(Intent(this, HelpActivity::class.java))
        }
        binding.saveButton.setOnClickListener { save() }
        binding.sampleButton.setOnClickListener { showSample() }
        binding.closeButton.setOnClickListener { finish() }
        val app = application as VoiceBotApp
        binding.pathsText.text = getString(R.string.paths_help) + "\n" + app.session.debugPaths()
        binding.modeDebug.requestFocus()
    }

    private fun fitColumn() {
        val dm = resources.displayMetrics
        val marginEnd = (64 * dm.density).toInt()
        val minStart = (32 * dm.density).toInt()
        val max = (520 * dm.density).toInt()
        val width = (dm.widthPixels - marginEnd - minStart).coerceAtMost(max).coerceAtLeast((280 * dm.density).toInt())
        binding.settingsColumn.layoutParams.width = width
    }

    private fun select(mode: String) {
        selected = mode
        val debug = mode == TransportMode.DEBUG
        binding.debugCheck.visibility = if (debug) View.VISIBLE else View.GONE
        binding.httpCheck.visibility = if (debug) View.GONE else View.VISIBLE
    }

    private fun save() {
        val aliases = binding.aliasField.text?.toString()?.trim().orEmpty()
        val storedAliases = if (aliases.isBlank() || aliases == AliasTable.defaultText().trim()) "" else aliases
        val url = binding.urlField.text?.toString()?.trim().orEmpty()
        val token = binding.tokenField.text?.toString()?.trim().orEmpty()
        if (selected == TransportMode.HTTP &&
            !url.startsWith("http://") &&
            !url.startsWith("https://")
        ) {
            binding.settingsStatus.text = getString(R.string.url_invalid)
            return
        }
        SettingsStore.write(
            this,
            AppSettings(
                transport = selected,
                httpBaseUrl = url,
                httpToken = token,
                recognizerId = recognizerId,
                keepWarm = keepWarm,
                appAliases = storedAliases,
                rememberHistory = rememberHistory,
                notifyEpisodes = notifyEpisodes,
                sleepFade = sleepFade,
                standbyKeycode = standbyKeycode,
            ),
        )
        (application as VoiceBotApp).session.reloadTransport()
        try {
            startForegroundService(
                Intent(this, ChatOverlayService::class.java).setAction(Actions.APPLY_KEEP),
            )
        } catch (error: Exception) {
            Log.w(Logx.TAG, "Could not apply the keep-warm setting", error)
        }
        binding.settingsStatus.text = getString(R.string.saved)
        Log.i(
            Logx.TAG,
            "Settings saved transport=$selected urlSet=${url.isNotBlank()} tokenSet=${token.isNotBlank()} " +
                "recognizer=${recognizerId.ifEmpty { "default" }} keepWarm=$keepWarm",
        )
    }

    private fun bindRecognizer(savedId: String) {
        val normalized = RecognizerRoute.normalizeSetting(savedId)
        recognizerId = when (normalized) {
            RecognizerRoute.KATNISS, RecognizerRoute.GOOGLE, RecognizerRoute.ON_DEVICE -> normalized
            else -> ""
        }
        binding.recognizerList.removeAllViews()
        recognizerChecks.clear()
        val rows = listOf(
            "" to getString(R.string.recognizer_auto),
            RecognizerRoute.KATNISS to getString(R.string.recognizer_katniss),
            RecognizerRoute.GOOGLE to getString(R.string.recognizer_google),
            RecognizerRoute.ON_DEVICE to getString(R.string.recognizer_on_device),
        )
        rows.forEach { (id, label) ->
            val row = layoutInflater.inflate(R.layout.item_recognizer_option, binding.recognizerList, false)
            row.findViewById<android.widget.TextView>(R.id.option_label).text = label
            val check = row.findViewById<ImageView>(R.id.option_check)
            row.setOnClickListener {
                recognizerId = id
                paintRecognizers()
            }
            binding.recognizerList.addView(row)
            recognizerChecks += id to check
        }
        paintRecognizers()
    }

    private fun paintRecognizers() {
        recognizerChecks.forEach { (id, check) ->
            check.visibility = if (id == recognizerId) View.VISIBLE else View.GONE
        }
    }

    private fun paintKeepWarm() {
        binding.keepWarmCheck.visibility = if (keepWarm) View.VISIBLE else View.GONE
    }

    private fun paintHistory() {
        binding.rememberHistoryCheck.visibility = if (rememberHistory) View.VISIBLE else View.GONE
    }

    private fun paintSleep() {
        binding.notifyEpisodesCheck.visibility = if (notifyEpisodes) View.VISIBLE else View.GONE
        binding.sleepFadeCheck.visibility = if (sleepFade) View.VISIBLE else View.GONE
        binding.standbySleepCheck.visibility = if (standbyKeycode != 26) View.VISIBLE else View.GONE
        binding.standbyPowerCheck.visibility = if (standbyKeycode == 26) View.VISIBLE else View.GONE
    }

    private fun paintWatchList() {
        val app = application as VoiceBotApp
        binding.watchList.removeAllViews()
        if (!app.isLibraryReady()) return
        val items = app.library.items().sortedWith(
            compareBy<WatchItem> { it.watched }.thenByDescending { it.addedAt },
        )
        if (items.isEmpty()) {
            val empty = android.widget.TextView(this).apply {
                text = "Список пуст"
                setTextColor(getColor(R.color.text_muted))
                textSize = 15f
                setPadding(0, (8 * resources.displayMetrics.density).toInt(), 0, 0)
            }
            binding.watchList.addView(empty)
            return
        }
        items.sortedBy { it.watched }.take(40).forEach { item ->
            val row = layoutInflater.inflate(R.layout.item_recognizer_option, binding.watchList, false)
            val label = item.title + (item.year?.let { " ($it)" } ?: "")
            row.findViewById<android.widget.TextView>(R.id.option_label).text = label
            row.findViewById<ImageView>(R.id.option_check).visibility = View.GONE
            row.setOnClickListener {
                row.isEnabled = false
                Thread {
                    val opened = try {
                        LibraryLaunch.open(this, item)
                    } catch (_: Exception) {
                        false
                    }
                    runOnUiThread {
                        if (isFinishing) return@runOnUiThread
                        if (opened) finish()
                        else {
                            row.isEnabled = true
                            binding.settingsStatus.text = "Не удалось открыть «${item.title}»"
                        }
                    }
                }.start()
            }
            binding.watchList.addView(row)
        }
    }

    private fun openBoard(which: String) {
        try {
            startForegroundService(
                Intent(this, ChatOverlayService::class.java)
                    .setAction(Actions.SHOW)
                    .putExtra(Actions.EXTRA_BOARD, which),
            )
        } catch (error: Exception) {
            Log.w(Logx.TAG, "Could not open the list", error)
            return
        }
        finish()
    }

    private fun showSample() {
        val json = assets.open("sample-reply.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        (application as VoiceBotApp).session.deliverSample(json)
        binding.settingsStatus.text = getString(R.string.sample_loaded)
    }
}
