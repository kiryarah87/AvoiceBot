package dev.voicebot.tv.library

/** Which series to ask about, and when a last episode is new enough to mention. */
internal object EpisodeRules {
    const val RECENT_MS = 60L * 24L * 60L * 60L * 1000L

    fun ids(items: List<WatchItem>, history: List<HistoryEntry>, now: Long): List<String> {
        val cutoff = now - RECENT_MS
        val fromList = items.mapNotNull { item ->
            item.tmdbId?.takeIf { item.kind == KIND_SERIES && it.toLongOrNull() != null }
        }
        val fromHistory = history.mapNotNull { entry ->
            val id = entry.tmdbId?.takeIf { entry.kind == KIND_SERIES && it.toLongOrNull() != null }
                ?: return@mapNotNull null
            if (!entry.finished || entry.lastSeen >= cutoff) id else null
        }
        return (fromList + fromHistory).distinct()
    }

    fun merge(
        items: List<WatchItem>,
        history: List<HistoryEntry>,
        remote: List<TvStatusItem>,
        today: String,
    ): EpisodeMerge {
        val byId = remote.associateBy { it.tmdbId }
        val notices = mutableListOf<FreshNotice>()
        val noted = HashSet<String>()
        val nextItems = items.map { item ->
            val remoteItem = item.tmdbId?.let { byId[it] } ?: return@map item
            val (updated, notice) = applyItem(item, remoteItem, today)
            if (notice != null && noted.add(item.tmdbId!!)) notices += notice
            updated
        }
        val nextHistory = history.map { entry ->
            val remoteItem = entry.tmdbId?.let { byId[it] } ?: return@map entry
            val (updated, notice) = applyEntry(entry, remoteItem, today)
            if (notice != null && noted.add(entry.tmdbId!!)) notices += notice
            updated
        }
        return EpisodeMerge(nextItems, nextHistory, notices)
    }

    fun nextPending(items: List<WatchItem>, history: List<HistoryEntry>): PendingEpisode? {
        val pending = mutableListOf<PendingEpisode>()
        items.forEach { item ->
            val mark = item.freshEpisode ?: return@forEach
            if (item.freshAnnounced) return@forEach
            pending += PendingEpisode(item.id, item.title, mark, item.freshWhere)
        }
        history.forEach { entry ->
            val mark = entry.freshEpisode ?: return@forEach
            if (entry.freshAnnounced) return@forEach
            if (pending.any { it.id == entry.id }) return@forEach
            pending += PendingEpisode(entry.id, entry.title, mark, entry.freshWhere)
        }
        return pending.maxWithOrNull(
            compareBy<PendingEpisode> { it.mark.airDate ?: "" }
                .thenBy { it.mark.season }
                .thenBy { it.mark.episode },
        )
    }

    fun text(title: String, mark: EpisodeMark, where: String?): String {
        val place = where?.takeIf { it.isNotBlank() }?.let { " · есть в $it" }.orEmpty()
        return "🆕 «$title» — вышла ${mark.episode} серия ${mark.season} сезона$place"
    }

    fun aired(airDate: String?, today: String): Boolean {
        val day = airDate?.take(10)?.takeIf { it.length == 10 && it[4] == '-' && it[7] == '-' } ?: return false
        return day <= today
    }

    fun newer(stored: EpisodeMark, incoming: EpisodeMark): Boolean {
        if (incoming.season != stored.season) return incoming.season > stored.season
        return incoming.episode > stored.episode
    }

    private fun applyItem(item: WatchItem, remote: TvStatusItem, today: String): Pair<WatchItem, FreshNotice?> {
        val last = remote.lastEpisode ?: return item to null
        if (!aired(last.airDate, today)) return item to null
        val known = item.lastKnown
        if (known == null) return item.copy(lastKnown = last) to null
        if (!newer(known, last)) return item to null
        val notice = FreshNotice(item.id, remote.name?.ifBlank { null } ?: item.title, last)
        return item.copy(lastKnown = last, freshEpisode = last, freshAnnounced = false) to notice
    }

    private fun applyEntry(entry: HistoryEntry, remote: TvStatusItem, today: String): Pair<HistoryEntry, FreshNotice?> {
        val last = remote.lastEpisode ?: return entry to null
        if (!aired(last.airDate, today)) return entry to null
        val known = entry.lastKnown
        if (known == null) return entry.copy(lastKnown = last) to null
        if (!newer(known, last)) return entry to null
        val notice = FreshNotice(entry.id, remote.name?.ifBlank { null } ?: entry.title, last)
        return entry.copy(lastKnown = last, freshEpisode = last, freshAnnounced = false) to notice
    }
}
