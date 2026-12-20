package dev.voicebot.tv.library

import android.content.Context
import dev.voicebot.tv.apps.AppLauncher
import dev.voicebot.tv.open.ContentOpener
import dev.voicebot.tv.open.OpenPlanner
import dev.voicebot.tv.protocol.ResultCard

internal data class OpenOutcome(
    val opened: Boolean,
    val title: String,
    val openUrl: String? = null,
)

/** Relaunch a saved title. A real deep link is tried before a package search. */
internal object LibraryLaunch {
    /**
     * Players that ignore ACTION_SEARCH and would otherwise open an empty shell
     * when the history row has no URL.
     */
    private val standalonePlayers = setOf(
        "net.gtvbox.videoplayer",
        "com.uapplication.uplayer",
        "org.videolan.vlc",
        "com.mxtech.videoplayer.ad",
        "com.mxtech.videoplayer.pro",
        "is.xyz.mpv",
        "com.brouken.player",
        "com.nova.videoplayer",
    )

    fun needsLookup(entry: HistoryEntry): Boolean = needsLookup(entry.openUrl, entry.packageName)

    fun needsLookup(openUrl: String?, packageName: String?): Boolean {
        if (LibraryRules.playableUrl(openUrl) != null) return false
        return isStandalone(packageName)
    }

    fun isStandalone(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        return pkg in standalonePlayers
    }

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
        ).opened
    }

    fun open(context: Context, entry: HistoryEntry): Boolean = openEntry(context, entry).opened

    fun openEntry(context: Context, entry: HistoryEntry): OpenOutcome {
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
    ): OpenOutcome {
        val playable = LibraryRules.playableUrl(openUrl)
        val directWatch = watchUrl(playable)
        if (LibraryRules.isSmartTube(packageName)) {
            val existingId = LibraryRules.videoIdOf(directWatch)
            val resolved = if (existingId != null) {
                HistoryResolve.lookupVideo(existingId)
            } else {
                HistoryResolve.lookup(title)
            }
            val resolvedWatch = resolved?.videoId?.let(LibraryRules::youtubeWatch)
            val shown = LibraryRules.realTitle(resolved?.title) ?: title
            val urlToOpen = directWatch ?: resolvedWatch ?: playable
            if (urlToOpen == null) return OpenOutcome(false, title, null)
            if (!launch(context, title, year, tmdbId, packageName, urlToOpen, kind, poster)) {
                return OpenOutcome(false, title, null)
            }
            return OpenOutcome(true, shown, urlToOpen)
        }
        val url = directWatch ?: playable
        val zonaMovie = OpenPlanner.zonaMovie(url)
        if (zonaMovie != null) {
            val opened = launch(
                context, title, year, tmdbId, OpenPlanner.ZONA_PACKAGE, zonaMovie, kind, poster,
            )
            return OpenOutcome(opened, title, zonaMovie)
        }
        if (url != null && launch(context, title, year, tmdbId, packageName, url, kind, poster)) {
            return OpenOutcome(true, title, url)
        }
        val pkg = packageName?.takeIf { it.isNotBlank() } ?: return OpenOutcome(false, title, null)
        if (url == null && LibraryRules.isZona(pkg)) {
            val movie = ZonaResolve.lookup(title)
            if (movie != null) {
                val opened = launch(
                    context, title, year, tmdbId, OpenPlanner.ZONA_PACKAGE, movie, kind, poster,
                )
                return OpenOutcome(opened, title, movie)
            }
        }
        // A file player has nothing to search. The caller looks the title up in a catalog.
        if (url == null && isStandalone(pkg)) return OpenOutcome(false, title, null)
        if (AppLauncher(context).searchInApp(pkg, title) == "failed") return OpenOutcome(false, title, null)
        enrich(title, year, tmdbId, pkg, kind, poster, openUrl = null)
        return OpenOutcome(true, title, null)
    }

    private fun launch(
        context: Context,
        title: String,
        year: Int?,
        tmdbId: String?,
        packageName: String?,
        url: String,
        kind: String,
        poster: String?,
    ): Boolean {
        val type = when {
            LibraryRules.isYoutube(kind, packageName) || LibraryRules.isSmartTube(packageName) -> KIND_YOUTUBE
            else -> kind.ifBlank { KIND_FILM }
        }
        val videoId = if (type == KIND_YOUTUBE) {
            watchUrl(url)?.substringAfter("v=")?.substringBefore('&')
        } else {
            null
        }
        val card = ResultCard(
            type = type,
            title = title,
            subtitle = year?.toString(),
            imageUrl = poster,
            videoId = videoId,
            openUrl = url,
            sourcePackage = packageName,
        )
        if (!ContentOpener.open(context, card)) return false
        enrich(title, year, tmdbId, packageName, kind, poster, url)
        return true
    }

    /** Canonical watch URL when [raw] is already a YouTube video link. */
    fun watchUrl(raw: String?): String? {
        val id = raw?.let(OpenPlanner::extractYoutubeId) ?: return null
        return LibraryRules.youtubeWatch(id)
    }

    private fun enrich(
        title: String,
        year: Int?,
        tmdbId: String?,
        packageName: String?,
        kind: String,
        poster: String?,
        openUrl: String?,
    ) {
        OpenLog.record(
            OpenedMedia(
                title = title,
                year = year,
                tmdbId = tmdbId,
                packageName = packageName,
                kind = kind.ifBlank { KIND_FILM },
                poster = poster,
                openUrl = LibraryRules.playableUrl(openUrl),
            ),
        )
    }
}
