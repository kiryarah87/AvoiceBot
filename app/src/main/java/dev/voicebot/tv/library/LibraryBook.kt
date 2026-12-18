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
        val next = if (index < 0) {
            history + HistoryEntry(
                id = id(),
                title = media.title,
                year = media.year,
                tmdbId = media.tmdbId,
                packageName = media.packageName,
                openUrl = media.openUrl,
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
                    openUrl = media.openUrl ?: old.openUrl,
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
        val index = history.indexOfFirst { LibraryRules.sameWork(it, sample.packageName, named) }
        val nextHistory = if (index < 0) {
            history + HistoryEntry(
                id = id(),
                title = named,
                packageName = sample.packageName,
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

    private fun cap(history: List<HistoryEntry>): List<HistoryEntry> {
        return history.sortedByDescending { it.lastSeen }.take(LibraryRules.MAX_HISTORY)
    }
}

internal data class PlaybackUpdate(
    val history: List<HistoryEntry>,
    val items: List<WatchItem>,
    val markedWatched: Boolean,
)
