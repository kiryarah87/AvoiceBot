package dev.voicebot.tv.library

import dev.voicebot.tv.protocol.ClientContext
import dev.voicebot.tv.protocol.ContextItem

/** The optional `context` object on POST /v1/messages, built from library.json. */
internal object LibraryContext {
    const val WATCHED_CAP = 100
    const val RECENT_CAP = 10

    fun build(items: List<WatchItem>, history: List<HistoryEntry>): ClientContext {
        val watched = mutableListOf<ContextItem>()
        val seen = HashSet<String>()
        fun add(title: String, kind: String, tmdbId: String?) {
            if (watched.size >= WATCHED_CAP) return
            val key = (tmdbId ?: "") + "|" + LibraryRules.normalizeTitle(title)
            if (!seen.add(key)) return
            watched += ContextItem(tmdbId = tmdbId?.toLongOrNull(), kind = wireKind(kind), title = title)
        }
        history.filter { it.finished }
            .sortedByDescending { it.lastSeen }
            .forEach { add(it.title, it.kind, it.tmdbId) }
        items.filter { it.watched }
            .sortedByDescending { it.addedAt }
            .forEach { add(it.title, it.kind, it.tmdbId) }
        val list = items.map { item ->
            ContextItem(tmdbId = item.tmdbId?.toLongOrNull(), kind = wireKind(item.kind), title = item.title)
        }
        val recent = history.sortedByDescending { it.lastSeen }
            .map { it.title }
            .distinct()
            .take(RECENT_CAP)
        return ClientContext(watched = watched, watchlist = list, recentTitles = recent)
    }

    fun wireKind(kind: String): String = if (kind == KIND_SERIES) "tv" else "movie"
}
