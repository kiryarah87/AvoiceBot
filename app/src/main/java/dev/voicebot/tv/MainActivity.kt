package dev.voicebot.tv

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.util.Log
import dev.voicebot.tv.databinding.ActivityMainBinding
import dev.voicebot.tv.library.LibrarySave
import dev.voicebot.tv.protocol.ResultCard
import dev.voicebot.tv.overlay.ChatOverlayService
import dev.voicebot.tv.ui.ChatPanelController

class MainActivity : Activity() {
    private lateinit var binding: ActivityMainBinding
    private var panel: ChatPanelController? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.panel.root.setBackgroundColor(getColor(R.color.bg_solid))
        val app = application as VoiceBotApp
        panel = ChatPanelController(
            root = binding.panel.root,
            session = app.session,
            imageLoader = app.imageLoader,
            host = object : ChatPanelController.Host {
                override fun onClose() = finish()
                override fun onOpenSettings() {
                    startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
                }
                override fun onContentOpened() = Unit
                override fun onWatchlist() {
                    startForegroundService(
                        Intent(this@MainActivity, ChatOverlayService::class.java)
                            .setAction(Actions.SHOW)
                            .putExtra(Actions.EXTRA_BOARD, "watch"),
                    )
                    moveTaskToBack(true)
                }

                override fun onSaveCard(card: ResultCard) {
                    val app = application as VoiceBotApp
                    if (!app.isLibraryReady()) return
                    val text = LibrarySave.add(app.library, card)
                    app.session.noteExchange("", text, emptyList())
                }

                override fun onLibrary(url: String): Boolean {
                    startForegroundService(
                        Intent(this@MainActivity, ChatOverlayService::class.java)
                            .setAction(Actions.LIBRARY)
                            .putExtra(Actions.EXTRA_URL, url),
                    )
                    moveTaskToBack(true)
                    return true
                }

                override fun submitUser(text: String) {
                    if (text.trim().isEmpty()) {
                        (application as VoiceBotApp).session.submitUser(text)
                        return
                    }
                    startForegroundService(
                        Intent(this@MainActivity, ChatOverlayService::class.java)
                            .setAction(Actions.SUBMIT)
                            .putExtra(Actions.EXTRA_TEXT, text),
                    )
                }
            },
        )
        binding.openOverlay.setOnClickListener { openOverlay() }
        binding.grantOverlay.setOnClickListener { requestOverlayPermission() }
        binding.grantMic.setOnClickListener { requestMic() }
        binding.openSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.openOverlay.nextFocusRightId = R.id.mic_button
        binding.grantOverlay.nextFocusRightId = R.id.mic_button
        binding.grantMic.nextFocusRightId = R.id.mic_button
        binding.openSettings.nextFocusRightId = R.id.mic_button
        binding.panel.micButton.nextFocusLeftId = R.id.open_overlay
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
        }
    }

    override fun onStart() {
        super.onStart()
        panel?.attach()
        refreshHelp()
    }

    override fun onStop() {
        panel?.release()
        super.onStop()
    }

    @Suppress("DEPRECATION")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) refreshHelp()
    }

    private fun openOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            requestOverlayPermission()
            return
        }
        startForegroundService(Intent(this, ChatOverlayService::class.java).setAction(Actions.SHOW))
        moveTaskToBack(true)
    }

    private fun requestOverlayPermission() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName"),
        )
        try {
            startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            binding.helpStatus.text = getString(R.string.overlay_settings_missing)
            Log.w(
                Logx.TAG,
                "ACTION_MANAGE_OVERLAY_PERMISSION is not available. Grant with: " +
                    "adb shell appops set $packageName SYSTEM_ALERT_WINDOW allow",
            )
        }
    }

    private fun requestMic() {
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
    }

    private fun refreshHelp() {
        val lines = ArrayList<String>(2)
        if (!Settings.canDrawOverlays(this)) lines += getString(R.string.overlay_missing)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            lines += getString(R.string.mic_missing)
        }
        binding.helpStatus.text = lines.joinToString("\n")
        binding.helpStatus.visibility = if (lines.isEmpty()) View.GONE else View.VISIBLE
    }

    companion object {
        private const val REQ_MIC = 21
    }
}
