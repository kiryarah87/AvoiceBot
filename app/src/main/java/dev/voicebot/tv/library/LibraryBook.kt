package dev.voicebot.tv.library

/** Pure edits of the watchlist and the history. */
internal object LibraryBook {
    fun recordOpen(
        history: List<HistoryEntry>,
        media: OpenedMedia,
        now: Long,
        id: () -> String,
    ): List<HistoryEntry> {
        if (media.title.isBlank()) return history
        val youtube = LibraryRules.isYoutube(media.kind, media.packageName)
        if (!LibraryRules.acceptDuration(0L, youtube)) return history
        val index = history.indexOfFirst { LibraryRules.sameWork(it, media.packageName, media.title) }
        val url = LibraryRules.playableUrl(media.openUrl)
        val next = if (index < 0) {
            history + HistoryEntry(
                id = id(),
                title = media.title,
                year = media.year,
                tmdbId = media.tmdbId,
                packageName = media.packageName,
                openUrl = url,
                kind = media.kind,
                startedAt = now,
                positionMs = 0L,
                durationMs = 0L,
                lastSeen = now,
                finished = false,
                poster = media.poster,
            )
        } else {
            val old = history[index]
            val title = LibraryRules.mergedTitle(old.title, media.title)
            val episodeChanged = !LibraryRules.exactTitle(old.title, title)
            history.toMutableList().apply {
                this[index] = old.copy(
                    title = title,
                    year = media.year ?: old.year,
                    tmdbId = media.tmdbId ?: old.tmdbId,
                    packageName = media.packageName ?: old.packageName,
                    openUrl = url ?: LibraryRules.playableUrl(old.openUrl),
                    kind = media.kind.ifBlank { old.kind },
                    startedAt = now,
                    lastSeen = now,
                    poster = media.poster ?: old.poster,
                    positionMs = if (episodeChanged) 0L else old.positionMs,
                    durationMs = if (episodeChanged) 0L else old.durationMs,
                    finished = if (episodeChanged) false else old.finished,
                )
            }
        }
        return cap(next)
    }

    fun notePlayback(
        history: List<HistoryEntry>,
        items: List<WatchItem>,
        sample: PlaySample,
        now: Long,
        id: () -> String,
    ): PlaybackUpdate {
        val raw = sample.title?.trim().orEmpty()
        val usable = LibraryRules.keepPlayTitle(raw)
        val sampleId = LibraryRules.videoIdOf(sample.openUrl)
        if (sampleId != null && LibraryRules.isSmartTube(sample.packageName)) {
            return noteSmartTube(history, items, sample, sampleId, raw, usable, now, id)
        }
        val named = if (usable) {
            raw
        } else {
            history.filter { entry ->
                !sample.packageName.isNullOrBlank() &&
                    entry.packageName.equals(sample.packageName, true) &&
                    LibraryRules.keepPlayTitle(entry.title)
            }.maxByOrNull { it.lastSeen }?.title.orEmpty()
        }
        if (named.isEmpty()) return PlaybackUpdate(history, items, false)
        val youtube = LibraryRules.isYoutube(null, sample.packageName)
        if (sample.durationMs > 0L && !LibraryRules.acceptDuration(sample.durationMs, youtube)) {
            if (!usable) return PlaybackUpdate(history, items, false)
            val kept = history.filterNot { LibraryRules.sameWork(it, sample.packageName, named) }
            return PlaybackUpdate(cap(kept), items, false)
        }
        val finished = LibraryRules.isFinished(sample.positionMs, sample.durationMs)
        val url = LibraryRules.playableUrl(sample.openUrl)
        val index = history.indexOfFirst { LibraryRules.sameWork(it, sample.packageName, named) }
        val nextHistory = if (index < 0) {
            history + HistoryEntry(
                id = id(),
                title = named,
                packageName = sample.packageName,
                openUrl = url,
                kind = if (youtube) KIND_YOUTUBE else KIND_FILM,
                startedAt = now,
                positionMs = sample.positionMs.coerceAtLeast(0L),
                durationMs = sample.durationMs.coerceAtLeast(0L),
                lastSeen = now,
                finished = finished,
            )
        } else {
            val old = history[index]
            val titleNow = LibraryRules.mergedTitle(old.title, named)
            val episodeChanged = titleNow != old.title
            history.toMutableList().apply {
                this[index] = old.copy(
                    title = titleNow,
                    packageName = sample.packageName ?: old.packageName,
                    openUrl = url ?: LibraryRules.playableUrl(old.openUrl),
                    positionMs = sample.positionMs.coerceAtLeast(0L),
                    durationMs = when {
                        sample.durationMs > 0L -> sample.durationMs
                        episodeChanged -> 0L
                        else -> old.durationMs
                    },
                    lastSeen = now,
                    finished = if (episodeChanged) finished else finished || old.finished,
                    kind = if (youtube) KIND_YOUTUBE else old.kind,
                )
            }
        }
        val watched = if (!finished) items else items.map { item ->
            if (LibraryRules.exactTitle(item.title, named) || LibraryRules.sameTitle(item.title, named)) {
                item.copy(watched = true)
            } else {
                item
            }
        }
        val marked = finished && watched != items
        return PlaybackUpdate(cap(nextHistory), watched, marked)
    }

    fun retitle(history: List<HistoryEntry>, id: String, title: String, openUrl: String?): List<HistoryEntry> {
        val real = LibraryRules.realTitle(title) ?: return history
        if (history.none { it.id == id }) return history
        return history.map { entry ->
            if (entry.id != id) entry
            else entry.copy(
                title = real,
                openUrl = LibraryRules.playableUrl(openUrl) ?: LibraryRules.playableUrl(entry.openUrl),
            )
        }
    }

    private fun noteSmartTube(
        history: List<HistoryEntry>,
        items: List<WatchItem>,
        sample: PlaySample,
        videoId: String,
        raw: String,
        usable: Boolean,
        now: Long,
        id: () -> String,
    ): PlaybackUpdate {
        val byId = history.indexOfFirst { entry ->
            LibraryRules.videoIdOf(entry.openUrl) == videoId &&
                packagesMatch(entry.packageName, sample.packageName)
        }
        val byTitle = if (!usable || byId >= 0) {
            -1
        } else {
            history.indexOfFirst { entry ->
                val storedId = LibraryRules.videoIdOf(entry.openUrl)
                (storedId == null || storedId == videoId) &&
                    LibraryRules.sameWork(entry, sample.packageName, raw)
            }
        }
        val index = if (byId >= 0) byId else byTitle
        val named = when {
            usable -> raw
            index >= 0 && LibraryRules.keepPlayTitle(history[index].title) -> history[index].title
            else -> ""
        }
        if (named.isEmpty()) return PlaybackUpdate(history, items, false)
        if (sample.durationMs > 0L && !LibraryRules.acceptDuration(sample.durationMs, youtube = true)) {
            if (!usable || index < 0) return PlaybackUpdate(history, items, false)
            return PlaybackUpdate(cap(history.filterIndexed { at, _ -> at != index }), items, false)
        }
        val finished = LibraryRules.isFinished(sample.positionMs, sample.durationMs)
        val url = LibraryRules.playableUrl(sample.openUrl) ?: LibraryRules.youtubeWatch(videoId)
        val nextHistory = if (index < 0) {
            history + HistoryEntry(
                id = id(),
                title = named,
                packageName = sample.packageName,
                openUrl = url,
                kind = KIND_YOUTUBE,
                startedAt = now,
                positionMs = sample.positionMs.coerceAtLeast(0L),
                durationMs = sample.durationMs.coerceAtLeast(0L),
                lastSeen = now,
                finished = finished,
            )
        } else {
            val old = history[index]
            history.toMutableList().apply {
                this[index] = old.copy(
                    title = if (usable) LibraryRules.mergedTitle(old.title, named) else old.title,
                    packageName = sample.packageName ?: old.packageName,
                    openUrl = url ?: LibraryRules.playableUrl(old.openUrl),
                    positionMs = sample.positionMs.coerceAtLeast(0L),
                    durationMs = if (sample.durationMs > 0L) sample.durationMs else old.durationMs,
                    lastSeen = now,
                    finished = finished || old.finished,
                    kind = KIND_YOUTUBE,
                )
            }
        }
        val watched = if (!finished) items else items.map { item ->
            if (LibraryRules.exactTitle(item.title, named) || LibraryRules.sameTitle(item.title, named)) {
                item.copy(watched = true)
            } else {
                item
            }
        }
        return PlaybackUpdate(cap(nextHistory), watched, finished && watched != items)
    }

    private fun packagesMatch(entryPackage: String?, samplePackage: String?): Boolean {
        if (samplePackage.isNullOrBlank() || entryPackage.isNullOrBlank()) return true
        return entryPackage.equals(samplePackage, ignoreCase = true)
    }

    private fun cap(history: List<HistoryEntry>): List<HistoryEntry> {
        return history.sortedByDescending { it.lastSeen }.take(LibraryRules.MAX_HISTORY)
    }
}

internal data class PlaybackUpdate(
    val history: List<HistoryEntry>,
    val items: List<WatchItem>,
    val markedWatched: Boolean,
)
