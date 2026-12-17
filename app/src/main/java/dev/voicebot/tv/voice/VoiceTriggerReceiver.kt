package dev.voicebot.tv.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.voicebot.tv.Actions
import dev.voicebot.tv.Logx
import dev.voicebot.tv.speech.TriggerTrace

/** Exported entry for `dev.voicebot.tv.action.VOICE`. Does not start an activity. */
class VoiceTriggerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Actions.VOICE) return
        Log.i(Logx.TAG, "Voice trigger broadcast")
        TriggerTrace.begin("trigger received")
        VoiceTriggers.startOverlayListening(context)
    }
}
