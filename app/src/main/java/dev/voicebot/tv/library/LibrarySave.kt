package dev.voicebot.tv.library

import dev.voicebot.tv.protocol.ResultCard
import dev.voicebot.tv.ui.AppSources
import java.util.UUID

/** «В список» from a reply card, and the same save used by «добавь это». */
internal object LibrarySave {
    fun add(store: LibraryStore, card: ResultCard, fallback: String = ""): String {
        val item = from(card, fallback)
        if (item.title.isBlank()) return "Не понял, что добавить"
        val saved = store.add(item)
        return if (saved == null) "Уже в списке" else LibraryRules.added(saved.title, saved.year)
    }

    fun from(card: ResultCard, fallback: String = ""): WatchItem {
        val url = card.openUrl?.takeIf { it.isNotBlank() && !it.startsWith("library://") }
        val pkg = AppSources.packageName(card)
        val type = card.type.lowercase()
        val kind = when {
            card.type.equals(KIND_YOUTUBE, true) || !card.videoId.isNullOrBlank() -> KIND_YOUTUBE
            type == KIND_SERIES || type == "tv" || type == "show" -> KIND_SERIES
            LibraryRules.isYoutube(null, pkg) -> KIND_YOUTUBE
            else -> KIND_FILM
        }
        return WatchItem(
            id = UUID.randomUUID().toString(),
            title = card.title.ifBlank { fallback },
            year = LibraryRules.yearOf(card.subtitle, card.title),
            kind = kind,
            tmdbId = LibraryRules.tmdbId(url, card.imageUrl, card.subtitle),
            poster = card.imageUrl,
            packageName = pkg,
            openUrl = url,
            addedAt = System.currentTimeMillis(),
        )
    }
}
