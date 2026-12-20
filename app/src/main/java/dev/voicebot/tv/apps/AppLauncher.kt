package dev.voicebot.tv.apps

import android.app.Activity
import android.app.ActivityOptions
import android.app.PendingIntent
import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import dev.voicebot.tv.Logx
import dev.voicebot.tv.library.KIND_FILM
import dev.voicebot.tv.library.KIND_YOUTUBE
import dev.voicebot.tv.library.LibraryRules
import dev.voicebot.tv.library.OpenLog
import dev.voicebot.tv.library.OpenedMedia

/**
 * Opens an installed app from a foreground service. On Android 14 a plain
 * [Context.startActivity] from the service is often blocked, so the launch
 * goes through a [PendingIntent] that opts into background starts and, if
 * that is rejected, through [AppLaunchActivity].
 */
class AppLauncher(private val context: Context) {
    fun openPackage(packageName: String): String {
        val intent = launchIntent(context.packageManager, packageName)
        if (intent == null) {
            Log.w(Logx.TAG, "No launch intent for $packageName")
            return "failed"
        }
        return start(intent) ?: "failed"
    }

    /** ACTION_SEARCH, then a VIEW deep link the package actually handles, then just open it. */
    fun searchInApp(packageName: String, title: String): String {
        val search = Intent(Intent.ACTION_SEARCH).apply {
            setPackage(packageName)
            putExtra(SearchManager.QUERY, title)
        }
        findActivity(search)?.let { component ->
            search.component = component
            start(search)?.let {
                rememberSearch(packageName, title, search)
                return "action-search:$it"
            }
        }
        for (candidate in viewCandidates(packageName, title)) {
            val component = findActivity(candidate) ?: continue
            candidate.component = component
            start(candidate)?.let {
                rememberSearch(packageName, title, candidate)
                return "view:$it"
            }
        }
        val opened = openPackage(packageName)
        if (opened == "failed") return "failed"
        rememberSearch(packageName, title, null)
        return "app:$opened"
    }

    fun start(intent: Intent): String? {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        if (context is Activity) {
            try {
                context.startActivity(intent)
                return "activity"
            } catch (error: Exception) {
                Log.w(Logx.TAG, "Activity context could not start ${describe(intent)}", error)
            }
        }
        val trampoline = Intent(context, AppLaunchActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(AppLaunchActivity.EXTRA_INTENT, intent.toUri(Intent.URI_INTENT_SCHEME))
        sendPending(trampoline)?.let { return "trampoline-$it" }
        sendPending(intent)?.let { return "pending-intent" }
        try {
            context.startActivity(intent)
            return "direct"
        } catch (error: Exception) {
            Log.w(Logx.TAG, "Direct start failed for ${describe(intent)}", error)
        }
        return null
    }

    private fun sendPending(intent: Intent): String? {
        return try {
            val code = intent.filterEqualsHash()
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val creator = creatorOptions()
            val pending = if (creator != null) {
                PendingIntent.getActivity(context, code, intent, flags, creator)
            } else {
                PendingIntent.getActivity(context, code, intent, flags)
            }
            val sent = sendOptions()
            if (sent != null) pending.send(sent) else pending.send()
            "pending"
        } catch (error: Exception) {
            Log.w(Logx.TAG, "PendingIntent was rejected for ${describe(intent)}", error)
            null
        }
    }

    /** An activity whose filter matches [intent], including filters without CATEGORY_DEFAULT. */
    private fun findActivity(intent: Intent): ComponentName? {
        return try {
            val infos = if (Build.VERSION.SDK_INT >= 33) {
                context.packageManager.queryIntentActivities(
                    intent,
                    PackageManager.ResolveInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.queryIntentActivities(intent, 0)
            }
            val activity = infos.firstOrNull()?.activityInfo ?: return null
            ComponentName(activity.packageName, activity.name)
        } catch (error: Exception) {
            Log.w(Logx.TAG, "Activity lookup failed for ${describe(intent)}", error)
            null
        }
    }

    private fun rememberSearch(packageName: String, title: String, intent: Intent?) {
        OpenLog.record(
            OpenedMedia(
                title = title,
                packageName = packageName,
                openUrl = LibraryRules.playableUrl(intent?.toUri(Intent.URI_INTENT_SCHEME)),
                kind = if (LibraryRules.isYoutube(null, packageName)) KIND_YOUTUBE else KIND_FILM,
            ),
        )
    }

    private fun viewCandidates(packageName: String, title: String): List<Intent> {
        val query = Uri.encode(title)
        val slug = packageName.substringAfterLast('.').substringBefore('-').ifBlank { packageName }
        val uris = listOf(
            "$slug://search?q=$query",
            "$slug://search?query=$query",
            "$slug://find?q=$query",
            "app://$slug/search?q=$query",
        )
        return uris.map { raw ->
            Intent(Intent.ACTION_VIEW, Uri.parse(raw))
                .setPackage(packageName)
                .addCategory(Intent.CATEGORY_BROWSABLE)
        }
    }

    private fun creatorOptions(): android.os.Bundle? {
        if (Build.VERSION.SDK_INT < 34) return null
        return ActivityOptions.makeBasic()
            .setPendingIntentCreatorBackgroundActivityStartMode(
                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
            )
            .toBundle()
    }

    private fun sendOptions(): android.os.Bundle? {
        if (Build.VERSION.SDK_INT < 34) return null
        return ActivityOptions.makeBasic()
            .setPendingIntentBackgroundActivityStartMode(
                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
            )
            .toBundle()
    }

    private fun describe(intent: Intent): String {
        return intent.component?.flattenToShortString()
            ?: intent.`package`
            ?: intent.action
            ?: "intent"
    }

    private fun Intent.filterEqualsHash(): Int {
        return (component?.flattenToShortString() ?: `package` ?: action ?: "launch").hashCode() and 0xffff
    }

    companion object {
        fun launchIntent(manager: PackageManager, packageName: String): Intent? {
            val leanback = try {
                manager.getLeanbackLaunchIntentForPackage(packageName)
            } catch (_: Exception) {
                null
            }
            if (leanback != null) return leanback
            return try {
                manager.getLaunchIntentForPackage(packageName)
            } catch (_: Exception) {
                null
            }
        }
    }
}
