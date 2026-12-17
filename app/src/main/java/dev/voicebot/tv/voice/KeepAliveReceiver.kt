package dev.voicebot.tv.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.util.Log
import dev.voicebot.tv.Logx
import dev.voicebot.tv.VoiceBotApp

/** Boot and package-replaced entry. Does not touch credential-encrypted storage while locked. */
class KeepAliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val unlocked = context.getSystemService(UserManager::class.java)?.isUserUnlocked == true
        if (!unlocked) {
            Log.i(Logx.TAG, "Keep-alive $action while the user is locked. Waiting for BOOT_COMPLETED.")
            return
        }
        (context.applicationContext as? VoiceBotApp)?.ensureStarted()
        KeepAlive.start(context, action)
    }
}
