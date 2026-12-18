package dev.voicebot.tv.apps

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import dev.voicebot.tv.Logx
import dev.voicebot.tv.transport.HttpTransport
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** Launchable apps from the leanback and phone launchers. Refreshed on demand. */
class AppCatalog(private val context: Context) {
    @Volatile
    private var cached: List<KnownApp> = emptyList()

    @Volatile
    private var providers: List<KnownApp> = emptyList()

    @Volatile
    private var providersAt = 0L

    @Volatile
    private var providersOk = false

    private val providerJobs = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "voicebot-apps").apply { isDaemon = true }
    }

    /** Starts a background fetch of VbSearch `/apps`. Safe to call more than once. */
    fun warmProviders() {
        providerJobs.execute { loadProviders() }
    }

    /**
     * Runs [done] after the cached `/apps` list is current. The callback is on
     * the provider thread. Never opens a socket on the caller.
     */
    fun fetchProviders(done: () -> Unit) {
        providerJobs.execute {
            loadProviders()
            done()
        }
    }

    fun providersFresh(now: Long = SystemClock.elapsedRealtime()): Boolean {
        return ProviderCache.fresh(providersAt, now, providersOk)
    }

    /** Package scan for the phrase path. A filled cache does not touch the package manager. */
    fun installed(): List<KnownApp> {
        val list = cached
        if (list.isNotEmpty()) return list
        return refresh()
    }

    /** Fills [installed] off the caller so the next phrase does not scan packages. */
    fun warmInstalled() {
        providerJobs.execute {
            if (cached.isEmpty()) refresh()
        }
    }

    fun refresh(): List<KnownApp> {
        val found = linkedMapOf<String, KnownApp>()
        collect(Intent.CATEGORY_LEANBACK_LAUNCHER, leanback = true, found)
        collect(Intent.CATEGORY_LAUNCHER, leanback = false, found)
        val list = found.values.sortedBy { it.label.lowercase() }
        cached = list
        val detail = if (list.size <= 24) {
            list.joinToString(" ") { "${it.label}=${it.packageName}" }
        } else {
            ""
        }
        Log.i(Logx.TAG, "App catalog size=${list.size} $detail".trim())
        return list
    }

    /**
     * Adds searchable apps from the cached `GET http://127.0.0.1:8788/apps`
     * list. The cache is filled by [warmProviders] or [fetchProviders]. This
     * method does not use the network.
     */
    fun mergeProviders(local: List<KnownApp>): List<KnownApp> {
        val extra = providers
        if (extra.isEmpty()) return local
        val found = linkedMapOf<String, KnownApp>()
        for (app in local) found[app.packageName] = app
        for (app in extra) if (found[app.packageName] == null) found[app.packageName] = app
        return found.values.toList()
    }

    fun current(): List<KnownApp> = cached.ifEmpty { refresh() }

    private fun collect(category: String, leanback: Boolean, found: LinkedHashMap<String, KnownApp>) {
        val probe = Intent(Intent.ACTION_MAIN).addCategory(category)
        val infos = try {
            // MATCH_DEFAULT_ONLY hides leanback activities that do not also
            // declare CATEGORY_DEFAULT. Zona and Lampa are in that set.
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                context.packageManager.queryIntentActivities(
                    probe,
                    PackageManager.ResolveInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.queryIntentActivities(probe, 0)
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

    private fun loadProviders() {
        val now = SystemClock.elapsedRealtime()
        if (ProviderCache.fresh(providersAt, now, providersOk)) return
        val loaded = readProviders()
        providers = loaded
        providersOk = loaded.isNotEmpty()
        providersAt = SystemClock.elapsedRealtime()
        if (loaded.isNotEmpty()) {
            Log.i(Logx.TAG, "VbSearch apps=${loaded.size} ${loaded.joinToString(" ") { it.packageName }}")
        }
    }

    private fun readProviders(): List<KnownApp> {
        val connection = (URL("http://127.0.0.1:8788/apps").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = PROVIDER_TIMEOUT_MS
            readTimeout = PROVIDER_TIMEOUT_MS
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", HttpTransport.USER_AGENT)
        }
        return try {
            val code = connection.responseCode
            if (code !in 200..299) return emptyList()
            val text = connection.inputStream.bufferedReader().use { it.readText() }
            SearchApps.parse(text)
        } catch (error: Exception) {
            Log.i(Logx.TAG, "VbSearch /apps unavailable: ${error.javaClass.simpleName}")
            emptyList()
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val PROVIDER_TIMEOUT_MS = 400
    }
}
