package dev.voicebot.tv.library

/** Local watchlist and resume phrases. Anything else, including bare «продолжи», is null. */
internal sealed class LibraryCommand {
    data class Add(val title: String) : LibraryCommand()
    data object AddCurrent : LibraryCommand()
    data object Show : LibraryCommand()
    data object Pick : LibraryCommand()
    data class Remove(val title: String) : LibraryCommand()
    data object Clear : LibraryCommand()
    data class Watched(val title: String) : LibraryCommand()
    data object ResumeLatest : LibraryCommand()
    data class ResumeTitle(val title: String) : LibraryCommand()
    data object HistoryWeek : LibraryCommand()
    data class HistoryRemove(val title: String) : LibraryCommand()
    data object ClearHistory : LibraryCommand()
}

internal object LibraryCommands {
    private val playerAlone = setOf(
        "продолжи", "продолжить", "продолжай", "играй", "играть", "дальше", "воспроизведи",
    )
    private val resumeLatest = setOf(
        "продолжи смотреть",
        "что я смотрел",
        "что я смотрела",
        "продолжи фильм",
        "продолжи сериал",
        "включи то что смотрел вчера",
        "включи то что я смотрел вчера",
        "включи то что смотрела вчера",
        "включи то что я смотрел",
        "включи то что смотрел",
        "продолжи смотреть фильм",
        "продолжи смотреть сериал",
        "играй фильм",
        "играть фильм",
    )
    private val historyWeek = setOf(
        "что я смотрел на этой неделе",
        "что я смотрела на этой неделе",
        "что я смотрел на неделе",
        "что я смотрел за неделю",
        "покажи историю",
        "покажи историю просмотров",
        "история просмотров",
    )
    private val clearHistory = setOf(
        "очисти историю",
        "очистить историю",
        "удали историю",
        "очисти историю просмотров",
    )
    private val show = setOf(
        "что посмотреть",
        "покажи список",
        "покажи мой список",
        "покажи вишлист",
        "покажи мой вишлист",
        "что у меня в списке",
        "что в списке",
        "мой список",
        "мой вишлист",
        "открой список",
        "открой вишлист",
        "покажи что посмотреть",
        "покажи список фильмов",
        "покажи список что посмотреть",
    )
    private val pick = setOf(
        "что посмотреть из списка сегодня",
        "что посмотреть сегодня",
        "что посмотреть из списка",
        "выбери что нибудь из списка",
        "выбери что нибудь",
        "выбери что посмотреть",
        "посоветуй что посмотреть",
        "выбери из списка",
        "хочу посмотреть из списка",
    )
    private val clear = setOf(
        "очисти список",
        "очистить список",
        "очисти вишлист",
        "очистить вишлист",
        "удали весь список",
        "очисти мой список",
    )
    private val addCurrent = setOf(
        "добавь это",
        "добавь это в список",
        "добавь это в вишлист",
        "добавь это в что посмотреть",
        "запомни это",
        "отложи это",
        "отложи это на потом",
        "отложи это в список",
        "хочу посмотреть это",
    )
    private val destinations = listOf(
        "в список что посмотреть",
        "в что посмотреть",
        "в мой вишлист",
        "в мой список",
        "в вишлист",
        "в список",
        "на потом",
    )
    private val kindWords = setOf("фильм", "сериала", "сериал", "кино", "видео", "ролик")

    fun parse(raw: String): LibraryCommand? {
        val text = normalize(raw)
        if (text.isEmpty() || text in playerAlone) return null
        history(text)?.let { return it }
        if (text in pick) return LibraryCommand.Pick
        if (text in show) return LibraryCommand.Show
        if (text in clear) return LibraryCommand.Clear
        if (text in addCurrent) return LibraryCommand.AddCurrent
        removeTitle(text)?.let { return LibraryCommand.Remove(it) }
        watchedTitle(text)?.let { return LibraryCommand.Watched(it) }
        addTitle(text)?.let { return LibraryCommand.Add(it) }
        return null
    }

    private fun history(text: String): LibraryCommand? {
        historyRemove(text)?.let { return LibraryCommand.HistoryRemove(it) }
        if (text in clearHistory) return LibraryCommand.ClearHistory
        if (text in historyWeek) return LibraryCommand.HistoryWeek
        if (text in resumeLatest) return LibraryCommand.ResumeLatest
        val prefixed = listOf("продолжи смотреть ", "продолжи фильм ", "продолжи сериал ")
        for (prefix in prefixed) {
            if (!text.startsWith(prefix)) continue
            val title = cleanTitle(text.removePrefix(prefix))
            if (title.isNotEmpty()) return LibraryCommand.ResumeTitle(title)
        }
        if (text.startsWith("продолжи ")) {
            val title = cleanTitle(text.removePrefix("продолжи "))
            if (title.isNotEmpty()) return LibraryCommand.ResumeTitle(title)
        }
        return null
    }

    private fun historyRemove(text: String): String? {
        val tail = Regex("""^(?:убери|удали)\s+(.+?)\s+из истории$""").matchEntire(text)
        if (tail != null) return cleanTitle(tail.groupValues[1]).ifEmpty { null }
        val head = Regex("""^(?:убери|удали)\s+из истории\s+(.+)$""").matchEntire(text)
        if (head != null) return cleanTitle(head.groupValues[1]).ifEmpty { null }
        return null
    }

    private fun removeTitle(text: String): String? {
        val match = Regex("""^(?:убери|удали)\s+(.+?)\s+из\s+(?:списка|вишлиста)$""").matchEntire(text)
            ?: return null
        return cleanTitle(match.groupValues[1]).ifEmpty { null }
    }

    private fun watchedTitle(text: String): String? {
        val marked = Regex("""^отметь\s+(.+?)\s+просмотренн(?:ой|ым|ая)$""").matchEntire(text)
        if (marked != null) return cleanTitle(marked.groupValues[1]).ifEmpty { null }
        val seen = Regex("""^я посмотрел(?:а)?\s+(.+)$""").matchEntire(text) ?: return null
        return cleanTitle(seen.groupValues[1]).ifEmpty { null }
    }

    private fun addTitle(text: String): String? {
        if (text.startsWith("добавь ")) {
            val rest = text.removePrefix("добавь ")
            val title = cleanTitle(stripDestination(rest) ?: return null)
            if (title.isEmpty() || title == "это") return null
            return title
        }
        if (text.startsWith("запомни ")) {
            val title = cleanTitle(text.removePrefix("запомни "))
            if (title.isEmpty() || title == "это") return null
            return title
        }
        if (text.startsWith("хочу посмотреть ")) {
            val title = cleanTitle(text.removePrefix("хочу посмотреть "))
            if (title.isEmpty() || title == "это" || title.startsWith("из ")) return null
            return title
        }
        if (text.startsWith("отложи ") && text.endsWith(" на потом")) {
            val title = cleanTitle(text.removePrefix("отложи ").removeSuffix(" на потом"))
            if (title.isEmpty() || title == "это") return null
            return title
        }
        return null
    }

    private fun stripDestination(text: String): String? {
        for (dest in destinations) {
            if (text.endsWith(dest) && text.length > dest.length) {
                return text.removeSuffix(dest).trim()
            }
        }
        return null
    }

    private fun cleanTitle(raw: String): String {
        var parts = raw.trim().split(' ').filter { it.isNotEmpty() }
        if (parts.firstOrNull() in kindWords) parts = parts.drop(1)
        if (parts.lastOrNull() in kindWords) parts = parts.dropLast(1)
        return parts.joinToString(" ")
    }

    fun normalize(raw: String): String {
        val lower = raw.lowercase().replace('ё', 'е')
        val kept = buildString(lower.length) {
            for (char in lower) {
                if (char.isLetterOrDigit()) append(char) else append(' ')
            }
        }
        return kept.trim().replace(Regex(" +"), " ")
    }
}
