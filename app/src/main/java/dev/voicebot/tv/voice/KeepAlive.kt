package dev.voicebot.tv.voice

import android.content.Context
import android.content.Intent
import android.util.Log
import dev.voicebot.tv.Actions
import dev.voicebot.tv.Logx
import dev.voicebot.tv.data.SettingsStore
import dev.voicebot.tv.overlay.ChatOverlayService

/** Starts the already-warm chat service. Never starts the microphone type from here. */
internal object KeepAlive {
    fun start(context: Context, reason: String) {
        val warm = try {
            SettingsStore.read(context).keepWarm
        } catch (error: Exception) {
            Log.w(Logx.TAG, "Keep-warm setting unreadable ($reason). Assuming on.", error)
            true
        }
        if (!warm) {
            Log.i(Logx.TAG, "Keep-warm is off ($reason). Chat service was not started.")
            return
        }
        try {
            context.startForegroundService(
                Intent(context, ChatOverlayService::class.java).setAction(Actions.WARM),
            )
            Log.i(Logx.TAG, "Keep-warm starting the chat service ($reason)")
        } catch (error: Exception) {
            Log.w(Logx.TAG, "Keep-warm could not start the chat service ($reason)", error)
        }
    }
}
