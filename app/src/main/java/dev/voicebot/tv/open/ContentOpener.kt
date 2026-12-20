package dev.voicebot.tv.open

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import dev.voicebot.tv.Logx
import dev.voicebot.tv.apps.AppLauncher
import dev.voicebot.tv.library.KIND_FILM
import dev.voicebot.tv.library.KIND_SERIES
import dev.voicebot.tv.library.KIND_YOUTUBE
import dev.voicebot.tv.library.LibraryRules
import dev.voicebot.tv.library.OpenLog
import dev.voicebot.tv.library.OpenedMedia
import dev.voicebot.tv.protocol.ResultCard
import dev.voicebot.tv.ui.AppSources
import java.net.URISyntaxException

object ContentOpener {
    fun open(context: Context, card: ResultCard): Boolean {
        appPackage(card)?.let { pkg ->
            val via = AppLauncher(context).openPackage(pkg)
            Log.i(Logx.TAG, "App card package=$pkg via=$via")
            return via != "failed"
        }
        return when (val launch = OpenPlanner.launch(card)) {
            null -> {
                Log.w(Logx.TAG, "No open target for card type=${card.type} title=${card.title}")
                false
            }
            is CardLaunch.IntentUri -> {
                val pkg = card.sourcePackage?.trim()?.takeIf { it.isNotEmpty() }
                    ?: zonaIntentPackage(launch.uri)
                    ?: AppSources.packageName(card)
                    ?: AppSources.packageFromIntent(launch.uri)
                val opened = openIntentUri(context, launch.uri, pkg)
                if (opened) remember(card, launch.uri, pkg)
                opened
            }
            is CardLaunch.Views -> openViews(context, card, launch.plan)
        }
    }

    private fun openIntentUri(context: Context, uri: String, packageName: String?): Boolean {
        val intent = try {
            Intent.parseUri(uri, Intent.URI_INTENT_SCHEME)
        } catch (error: URISyntaxException) {
            Log.w(Logx.TAG, "intent: URI could not be parsed", error)
            return false
        }
        if (intent.component == null && intent.`package`.isNullOrBlank()) {
            packageName?.takeIf { it.isNotBlank() }?.let { intent.setPackage(it) }
        }
        intent.action = intent.action ?: Intent.ACTION_VIEW
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val via = AppLauncher(context).start(intent)
        if (via != null) {
            Log.i(Logx.TAG, "Opened intent: URI via=$via")
            return true
        }
        Log.w(Logx.TAG, "intent: URI was not started")
        return false
    }

    private fun openViews(context: Context, card: ResultCard, plan: OpenPlan): Boolean {
        for (attempt in plan.attempts) {
            val pkg = attempt.packageName
            if (pkg != null && !isInstalled(context, pkg)) {
                Log.i(Logx.TAG, "Package $pkg is not installed, skipping ${attempt.uri}")
                continue
            }
            val intent = Intent(attempt.action, Uri.parse(attempt.uri)).apply {
                if (pkg != null) setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val via = AppLauncher(context).start(intent)
            if (via != null) {
                Log.i(Logx.TAG, "Opened ${attempt.uri} package=${pkg ?: "default"} via=$via")
                remember(card, attempt.uri, pkg ?: AppSources.packageName(card))
                return true
            }
            Log.w(Logx.TAG, "No activity for ${attempt.uri} package=$pkg")
        }
        Log.w(Logx.TAG, "Failed to open card type=${card.type} title=${card.title}")
        return false
    }

    private fun remember(card: ResultCard, url: String?, pkg: String?) {
        if (card.title.isBlank() || card.type.equals("app", ignoreCase = true)) return
        val kind = when {
            card.type.equals(KIND_YOUTUBE, true) || !card.videoId.isNullOrBlank() -> KIND_YOUTUBE
            card.type.equals(KIND_SERIES, true) || card.type.equals("tv", true) -> KIND_SERIES
            LibraryRules.isYoutube(null, pkg) -> KIND_YOUTUBE
            else -> KIND_FILM
        }
        OpenLog.record(
            OpenedMedia(
                title = card.title,
                year = LibraryRules.yearOf(card.subtitle, card.title),
                tmdbId = LibraryRules.tmdbId(card.openUrl, card.imageUrl, card.subtitle),
                packageName = pkg,
                openUrl = LibraryRules.playableUrl(url),
                kind = kind,
                poster = card.imageUrl,
            ),
        )
    }

    private fun zonaIntentPackage(uri: String): String? {
        return OpenPlanner.ZONA_PACKAGE.takeIf { uri.contains("mobi.zona/movie/", ignoreCase = true) }
    }

    private fun appPackage(card: ResultCard): String? {
        val url = card.openUrl?.trim().orEmpty()
        if (url.startsWith("app://")) return url.removePrefix("app://").substringBefore('?').takeIf { it.isNotBlank() }
        if (card.type.equals("app", ignoreCase = true)) return card.sourcePackage?.takeIf { it.isNotBlank() }
        return null
    }

    private fun isInstalled(context: Context, packageName: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 33) {
                context.packageManager.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(packageName, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }
}
