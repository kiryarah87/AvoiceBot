package dev.voicebot.tv.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.voicebot.tv.Actions
import dev.voicebot.tv.Logx
import dev.voicebot.tv.overlay.ChatOverlayService
import dev.voicebot.tv.speech.VoiceDiagnostics

/**
 * Hands every debug action to [ChatOverlayService]. Network and reply handling
 * happen in that foreground service, not in this receiver.
 */
class DebugBridgeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Actions.DIAG) {
            VoiceDiagnostics.log(context)
            return
        }
        val service = Intent(context, ChatOverlayService::class.java).setAction(action)
        intent.extras?.let { service.putExtras(it) }
        try {
            context.startForegroundService(service)
            Log.i(Logx.TAG, "Forwarded $action to ChatOverlayService")
        } catch (error: Exception) {
            Log.w(
                Logx.TAG,
                "Could not start ChatOverlayService for $action. Use: " +
                    "adb shell am start-foreground-service -n dev.voicebot.tv/.overlay.ChatOverlayService -a $action",
                error,
            )
        }
    }
}
