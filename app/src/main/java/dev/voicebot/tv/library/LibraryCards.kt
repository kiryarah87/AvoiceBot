package dev.voicebot.tv.library

import dev.voicebot.tv.player.PlayerClock
import dev.voicebot.tv.protocol.ResultCard
import dev.voicebot.tv.ui.AppSources

internal object LibraryCards {
    fun watchBoard(
        items: List<WatchItem>,
        expanded: Boolean,
        badges: Map<String, List<String>>,
    ): List<ResultCard> {
        val ordered = LibraryRules.orderedWatch(items)
        val fresh = ordered.filterNot { it.watched }
        val seen = ordered.filter { it.watched }
        val cards = mutableListOf<ResultCard>()
        fresh.forEach { cards += row(it, badges) }
        if (seen.isNotEmpty()) {
            cards += ResultCard(
                type = "section",
                title = "Просмотрено · ${seen.size}",
                openUrl = "library://toggle-watched",
            )
            if (expanded) seen.forEach { cards += row(it, badges) }
        }
        cards += ResultCard(type = "hint", title = LONG_PRESS_HINT)
        return cards
    }

    const val LONG_PRESS_HINT = "Долгое ОК — действия"

    fun suggestion(item: WatchItem): ResultCard {
        val year = yearText(item)
        val badge = if (item.freshEpisode != null) "Новая серия" else null
        val subtitle = listOfNotNull(badge, year).joinToString(" · ").ifBlank { null }
        return row(item, emptyMap()).copy(openUrl = "library://watch/${item.id}?open=1", subtitle = subtitle)
    }

    fun resumeRow(entries: List<HistoryEntry>): List<ResultCard> {
        return entries.map { entry ->
            val progress = progress(entry)
            val query = if (progress == null) "" else "?p=$progress"
            val badge = if (entry.freshEpisode != null) "Новая серия" else null
            ResultCard(
                type = entry.kind.ifBlank { KIND_FILM },
                title = entry.title,
                subtitle = listOfNotNull(badge, PlayerClock.clock(entry.positionMs)).joinToString(" · "),
                imageUrl = entry.poster,
                openUrl = "library://resume/${entry.id}$query",
                sourcePackage = entry.packageName,
            )
        }
    }

    fun historyBoard(entries: List<HistoryEntry>): List<ResultCard> {
        return entries.map { entry ->
            val progress = progress(entry)
            val mark = if (entry.finished) "Досмотрено" else PlayerClock.clock(entry.positionMs)
            ResultCard(
                type = entry.kind.ifBlank { KIND_FILM },
                title = entry.title,
                subtitle = mark,
                imageUrl = entry.poster,
                openUrl = "library://resume/${entry.id}" + (progress?.let { "?p=$it" } ?: ""),
                sourcePackage = entry.packageName,
            )
        }
    }

    fun freshBoard(items: List<WatchItem>, history: List<HistoryEntry>): List<ResultCard> {
        val cards = mutableListOf<ResultCard>()
        val seen = HashSet<String>()
        val listed = items.mapNotNull { item ->
            val mark = item.freshEpisode ?: return@mapNotNull null
            Triple(item.tmdbId ?: item.id, mark, item)
        }.sortedByDescending { it.second.airDate ?: "" }
        listed.forEach { (key, mark, item) ->
            if (!seen.add(key)) return@forEach
            cards += ResultCard(
                type = item.kind.ifBlank { KIND_SERIES },
                title = item.title,
                subtitle = freshSubtitle(mark),
                imageUrl = item.poster,
                openUrl = "library://watch/${item.id}",
                sourcePackage = item.packageName,
            )
        }
        history.mapNotNull { entry ->
            val mark = entry.freshEpisode ?: return@mapNotNull null
            Triple(entry.tmdbId ?: entry.id, mark, entry)
        }.sortedByDescending { it.second.airDate ?: "" }.forEach { (key, mark, entry) ->
            if (!seen.add(key)) return@forEach
            cards += ResultCard(
                type = entry.kind.ifBlank { KIND_SERIES },
                title = entry.title,
                subtitle = freshSubtitle(mark),
                imageUrl = entry.poster,
                openUrl = "library://resume/${entry.id}",
                sourcePackage = entry.packageName,
            )
        }
        return cards
    }

    private fun freshSubtitle(mark: EpisodeMark): String {
        return "Новая серия · ${mark.episode} серия ${mark.season} сезона"
    }

    fun confirm(yes: String, no: String): List<ResultCard> {
        return listOf(
            ResultCard(type = "action", title = "Да", openUrl = yes),
            ResultCard(type = "action", title = "Нет", openUrl = no),
        )
    }

    fun result(item: WatchItem): ResultCard {
        return ResultCard(
            type = item.kind.ifBlank { KIND_FILM },
            title = item.title,
            subtitle = item.year?.toString(),
            imageUrl = item.poster,
            openUrl = item.openUrl,
            sourcePackage = item.packageName,
        )
    }

    private fun row(item: WatchItem, badges: Map<String, List<String>>): ResultCard {
        val key = LibraryRules.normalizeTitle(item.title)
        val labels = badges[key].orEmpty().ifEmpty {
            listOfNotNull(item.packageName?.let { AppSources.shortName(item.kind, it) })
        }
        val year = yearText(item)
        val badge = if (item.freshEpisode != null) "Новая серия" else null
        val subtitle = listOfNotNull(badge, year, labels.take(2).joinToString(" · ").ifBlank { null })
            .joinToString(" · ")
            .ifBlank { null }
        return ResultCard(
            type = item.kind.ifBlank { KIND_FILM },
            title = item.title,
            subtitle = subtitle,
            imageUrl = item.poster,
            openUrl = "library://watch/${item.id}",
            sourcePackage = item.packageName ?: labels.firstOrNull(),
        )
    }

    private fun yearText(item: WatchItem): String? = item.year?.toString()

    private fun progress(entry: HistoryEntry): Int? {
        if (entry.durationMs <= 0L) return null
        return ((entry.positionMs * 100L) / entry.durationMs).toInt().coerceIn(0, 100)
    }
}
