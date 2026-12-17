package dev.voicebot.tv.apps

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import dev.voicebot.tv.Logx

/** Launchable apps from the leanback and phone launchers. Refreshed on demand. */
class AppCatalog(private val context: Context) {
    @Volatile
    private var cached: List<KnownApp> = emptyList()

    fun refresh(): List<KnownApp> {
        val found = linkedMapOf<String, KnownApp>()
        collect(Intent.CATEGORY_LEANBACK_LAUNCHER, leanback = true, found)
        collect(Intent.CATEGORY_LAUNCHER, leanback = false, found)
        val list = found.values.sortedBy { it.label.lowercase() }
        cached = list
        Log.i(Logx.TAG, "App catalog size=${list.size}")
        return list
    }

    fun current(): List<KnownApp> = cached.ifEmpty { refresh() }

    private fun collect(category: String, leanback: Boolean, found: LinkedHashMap<String, KnownApp>) {
        val probe = Intent(Intent.ACTION_MAIN).addCategory(category)
        val infos = try {
            if (Build.VERSION.SDK_INT >= 33) {
                context.packageManager.queryIntentActivities(
                    probe,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.queryIntentActivities(probe, PackageManager.MATCH_DEFAULT_ONLY)
            }
        } catch (error: Exception) {
            Log.w(Logx.TAG, "App catalog query failed for $category", error)
            emptyList()
        }
        for (info in infos) {
            val pkg = info.activityInfo?.packageName ?: continue
            val label = info.loadLabel(context.packageManager)?.toString()?.trim().orEmpty().ifBlank { pkg }
            val previous = found[pkg]
            if (previous == null) {
                found[pkg] = KnownApp(pkg, label, leanback)
            } else if (leanback && !previous.leanback) {
                found[pkg] = previous.copy(leanback = true)
            }
        }
    }
}
