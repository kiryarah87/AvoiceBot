package dev.voicebot.tv.voice

import android.content.Context
import android.content.Intent
import android.util.Log
import dev.voicebot.tv.Actions
import dev.voicebot.tv.Logx
import dev.voicebot.tv.overlay.ChatOverlayService

/**
 * Opens the existing right-hand overlay and starts the same recognition the mic button uses.
 * Does not start an activity of its own and does not request audio focus.
 */
object VoiceTriggers {
    fun openChat(context: Context) {
        val intent = Intent(context, ChatOverlayService::class.java)
            .setAction(Actions.SHOW)
            .putExtra(Actions.EXTRA_OPEN_CHAT, true)
        try {
            context.startForegroundService(intent)
            Log.i(Logx.TAG, "Voice trigger opened the chat panel without listening")
        } catch (error: Exception) {
            Log.w(Logx.TAG, "Voice trigger could not open the chat panel", error)
        }
    }

    fun startOverlayListening(context: Context) {
        val intent = Intent(context, ChatOverlayService::class.java)
            .setAction(Actions.SHOW)
            .putExtra(Actions.EXTRA_LISTEN, true)
        try {
            context.startForegroundService(intent)
            Log.i(Logx.TAG, "Voice trigger started the overlay service with listening")
        } catch (error: Exception) {
            Log.w(
                Logx.TAG,
                "Voice trigger could not start the overlay service. " +
                    "The panel was not shown and no activity was left on screen.",
                error,
            )
        }
    }
}
