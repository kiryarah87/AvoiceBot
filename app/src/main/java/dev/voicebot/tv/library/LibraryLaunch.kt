package dev.voicebot.tv.library

import android.content.Context
import dev.voicebot.tv.apps.AppLauncher
import dev.voicebot.tv.open.ContentOpener
import dev.voicebot.tv.protocol.ResultCard

/** Relaunch a saved title. A real deep link is tried before a package search. */
internal object LibraryLaunch {
    fun open(context: Context, item: WatchItem): Boolean {
        return open(
            context = context,
            title = item.title,
            year = item.year,
            tmdbId = item.tmdbId,
            packageName = item.packageName,
            openUrl = item.openUrl,
            kind = item.kind,
            poster = item.poster,
        )
    }

    fun open(context: Context, entry: HistoryEntry): Boolean {
        return open(
            context = context,
            title = entry.title,
            year = entry.year,
            tmdbId = entry.tmdbId,
            packageName = entry.packageName,
            openUrl = entry.openUrl,
            kind = entry.kind,
            poster = entry.poster,
        )
    }

    private fun open(
        context: Context,
        title: String,
        year: Int?,
        tmdbId: String?,
        packageName: String?,
        openUrl: String?,
        kind: String,
        poster: String?,
    ): Boolean {
        val url = openUrl?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("library://") }
        if (url != null) {
            val card = ResultCard(
                type = kind.ifBlank { KIND_FILM },
                title = title,
                subtitle = year?.toString(),
                imageUrl = poster,
                openUrl = url,
                sourcePackage = packageName,
            )
            if (ContentOpener.open(context, card)) {
                enrich(title, year, tmdbId, packageName, kind, poster)
                return true
            }
        }
        val pkg = packageName?.takeIf { it.isNotBlank() } ?: return false
        if (AppLauncher(context).searchInApp(pkg, title) == "failed") return false
        enrich(title, year, tmdbId, pkg, kind, poster)
        return true
    }

    private fun enrich(
        title: String,
        year: Int?,
        tmdbId: String?,
        packageName: String?,
        kind: String,
        poster: String?,
    ) {
        OpenLog.record(
            OpenedMedia(
                title = title,
                year = year,
                tmdbId = tmdbId,
                packageName = packageName,
                kind = kind.ifBlank { KIND_FILM },
                poster = poster,
            ),
        )
    }
}
