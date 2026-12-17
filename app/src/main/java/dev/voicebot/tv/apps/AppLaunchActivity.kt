package dev.voicebot.tv.apps

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import dev.voicebot.tv.Logx

/**
 * Foreground trampoline. A foreground service on Android 14 may not be allowed
 * to open another app directly; this activity can, once it is resumed.
 */
class AppLaunchActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
        val target = readTarget()
        if (target != null) {
            target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                startActivity(target)
                Log.i(
                    Logx.TAG,
                    "App launched via=trampoline-activity target=${target.`package` ?: target.component?.packageName ?: target.action}",
                )
            } catch (error: Exception) {
                Log.e(Logx.TAG, "Trampoline could not start the target", error)
            }
        } else {
            Log.w(Logx.TAG, "Trampoline had no target")
        }
        finish()
        overridePendingTransition(0, 0)
    }

    private fun readTarget(): Intent? {
        val uri = intent.getStringExtra(EXTRA_INTENT)
        if (!uri.isNullOrBlank()) {
            return try {
                Intent.parseUri(uri, Intent.URI_INTENT_SCHEME)
            } catch (error: Exception) {
                Log.w(Logx.TAG, "Trampoline intent URI was not parsed", error)
                null
            }
        }
        val pkg = intent.getStringExtra(EXTRA_PACKAGE) ?: return null
        return AppLauncher.launchIntent(packageManager, pkg)
    }

    companion object {
        const val EXTRA_INTENT = "launch_intent"
        const val EXTRA_PACKAGE = "launch_package"
    }
}
