package dev.voicebot.tv.library

/** Local watchlist and resume phrases. A bare «играй» stays null so the player can unpause. */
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
        "играй", "играть", "дальше", "воспроизведи", "воспроизвести",
    )
    private val resumeNouns = setOf("просмотр", "смотреть", "видео", "фильм")
    private val resumeBare = Regex(
        """^(?:продолж(?:и|ить|ай)(?:\s+(?:просмотр|смотреть|видео|фильм))?|играть дальше|resume)$""",
    )
    private val shownPronouns = setOf("их", "его", "ее", "это", "эти")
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
    private val kindWords = setOf(
        "фильм", "фильма", "сериала", "сериал", "кино", "видео", "ролик",
        "мультфильм", "мультфильма", "мульт",
    )
    private val listVerbs = listOf(
        "хочу посмотреть",
        "что у меня",
        "что в",
        "добавь",
        "запомни",
        "отложи",
        "убери",
        "удали",
        "очисти",
        "очистить",
        "покажи",
        "открой",
        "какой",
        "какое",
        "какая",
        "какие",
    )
    private val showPattern = Regex(
        """^(?:(?:какой|какое|какая|какие|покажи|открой|что в|что)\s+)?""" +
            """(?:у меня\s+)?(?:сейчас\s+)?(?:(?:моем|мой|моя|мое)\s+)?(?:сейчас\s+)?""" +
            """(?:вишлист|список|посмотреть позже)$""",
    )
    private val endDestinations = listOf(
        "в список что посмотреть",
        "список что посмотреть",
        "в что посмотреть",
        "в мой вишлист",
        "в мой список",
        "во вишлист",
        "во список",
        "на вишлист",
        "на список",
        "в вишлист",
        "в список",
        "на потом",
        "мой вишлист",
        "мой список",
        "посмотреть позже",
        "что посмотреть",
        "вишлист",
        "список",
    ).sortedByDescending { it.length }
    private val leadDestinations = listOf(
        "в список что посмотреть ",
        "в мой вишлист ",
        "в мой список ",
        "в что посмотреть ",
        "в посмотреть позже ",
        "во вишлист ",
        "во список ",
        "на вишлист ",
        "на список ",
        "в вишлист ",
        "в список ",
    ).sortedByDescending { it.length }

    fun parse(raw: String, listed: Collection<String> = emptyList()): LibraryCommand? {
        val text = normalize(raw)
        if (text.isEmpty() || text in playerAlone) return null
        history(text)?.let { return it }
        if (text in pick) return LibraryCommand.Pick
        if (isShow(text)) return LibraryCommand.Show
        if (text in clear) return LibraryCommand.Clear
        if (text in addCurrent || shownPronoun(text)) return LibraryCommand.AddCurrent
        removeTitle(text, listed)?.let { return LibraryCommand.Remove(it) }
        watchedTitle(text)?.let { return LibraryCommand.Watched(it) }
        addTitle(text)?.let { return LibraryCommand.Add(it) }
        return null
    }

    /**
     * Add, remove, or show, plus a list word, that [parse] still did not understand.
     * The overlay keeps these on the device.
     */
    fun unparsedList(raw: String): Boolean {
        if (parse(raw) != null) return false
        val text = normalize(raw)
        if (text.isEmpty()) return false
        return hasListVerb(text) && hasListWord(text)
    }

    private fun isShow(text: String): Boolean {
        if (text in show) return true
        return showPattern.matches(text)
    }

    private fun hasListVerb(text: String): Boolean {
        return listVerbs.any { verb -> text == verb || text.startsWith("$verb ") }
    }

    private fun hasListWord(text: String): Boolean {
        if (text.contains("посмотреть позже")) return true
        val words = text.split(' ')
        return words.any { it == "вишлист" || it == "список" || it == "списка" || it == "списке" || it == "списку" }
    }

    private fun history(text: String): LibraryCommand? {
        historyRemove(text)?.let { return LibraryCommand.HistoryRemove(it) }
        if (text in clearHistory) return LibraryCommand.ClearHistory
        if (text in historyWeek) return LibraryCommand.HistoryWeek
        if (text in resumeLatest || resumeBare.matches(text)) return LibraryCommand.ResumeLatest
        val prefixed = listOf(
            "продолжи смотреть ",
            "продолжить смотреть ",
            "продолжай смотреть ",
            "продолжи фильм ",
            "продолжить фильм ",
            "продолжай фильм ",
            "продолжи сериал ",
            "продолжить сериал ",
            "продолжай сериал ",
            "продолжи видео ",
            "продолжить видео ",
            "продолжай видео ",
            "продолжи просмотр ",
            "продолжить просмотр ",
            "продолжай просмотр ",
        )
        for (prefix in prefixed) {
            if (!text.startsWith(prefix)) continue
            val title = cleanTitle(text.removePrefix(prefix))
            if (title.isEmpty() || title in resumeNouns) return LibraryCommand.ResumeLatest
            return LibraryCommand.ResumeTitle(title)
        }
        for (stem in listOf("продолжи ", "продолжить ", "продолжай ")) {
            if (!text.startsWith(stem)) continue
            val title = cleanTitle(text.removePrefix(stem))
            if (title.isEmpty() || title in resumeNouns) return LibraryCommand.ResumeLatest
            return LibraryCommand.ResumeTitle(title)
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

    private fun removeTitle(text: String, listed: Collection<String>): String? {
        val tail = Regex(
            """^(?:убери|удали)\s+(.+?)\s+из\s+(?:списка|список|вишлиста|вишлист)$""",
        ).matchEntire(text)
        if (tail != null) return cleanTitle(tail.groupValues[1]).ifEmpty { null }
        val head = Regex(
            """^(?:убери|удали)\s+из\s+(?:списка|вишлиста|вишлист)\s+(.+)$""",
        ).matchEntire(text)
        if (head != null) return cleanTitle(head.groupValues[1]).ifEmpty { null }
        val kind = Regex(
            """^(?:убери|удали)\s+(?:фильм|сериал|кино)\s+(.+)$""",
        ).matchEntire(text) ?: return null
        val title = cleanTitle(kind.groupValues[1])
        if (title.isEmpty()) return null
        val known = listed.any { LibraryRules.exactTitle(it, title) || LibraryRules.sameTitle(it, title) }
        return if (known) title else null
    }

    private fun shownPronoun(text: String): Boolean {
        val raw = when {
            text.startsWith("добавь ") -> {
                val rest = text.removePrefix("добавь ")
                stripDestination(rest) ?: rest
            }
            text.startsWith("запомни ") -> text.removePrefix("запомни ")
            text.startsWith("хочу посмотреть ") -> text.removePrefix("хочу посмотреть ")
            text.startsWith("отложи ") && text.endsWith(" на потом") ->
                text.removePrefix("отложи ").removeSuffix(" на потом")
            text == "отложи это" -> "это"
            else -> return false
        }
        return cleanTitle(raw) in shownPronouns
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
            if (title.isEmpty() || title in shownPronouns) return null
            return title
        }
        if (text.startsWith("запомни ")) {
            val title = cleanTitle(text.removePrefix("запомни "))
            if (title.isEmpty() || title in shownPronouns) return null
            return title
        }
        if (text.startsWith("хочу посмотреть ")) {
            val title = cleanTitle(text.removePrefix("хочу посмотреть "))
            if (title.isEmpty() || title in shownPronouns || title.startsWith("из ")) return null
            return title
        }
        if (text.startsWith("отложи ") && text.endsWith(" на потом")) {
            val title = cleanTitle(text.removePrefix("отложи ").removeSuffix(" на потом"))
            if (title.isEmpty() || title in shownPronouns) return null
            return title
        }
        return null
    }

    private fun stripDestination(text: String): String? {
        for (lead in leadDestinations) {
            if (text.startsWith(lead)) {
                return text.removePrefix(lead).trim().ifEmpty { null }
            }
        }
        for (dest in endDestinations) {
            if (text.endsWith(dest) && text.length > dest.length) {
                val title = text.removeSuffix(dest).trim().removeSuffix(" в").removeSuffix(" во").removeSuffix(" на").trim()
                if (title.isEmpty() || title == "в" || title == "во" || title == "на") return null
                return title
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
        return canonicalizeList(kept.trim().replace(Regex(" +"), " "))
    }

    /** Spoken and misheard names of the watchlist, after punctuation has become spaces. */
    private fun canonicalizeList(text: String): String {
        if (text.isEmpty()) return text
        var current = text
        for (alias in listAliases) {
            current = replacePhrase(current, alias, "вишлист")
        }
        return current
    }

    private fun replacePhrase(text: String, from: String, to: String): String {
        val padded = " $text "
        val needle = " $from "
        if (!padded.contains(needle)) return text
        return padded.replace(needle, " $to ").trim().replace(Regex(" +"), " ")
    }

    private val listAliases = listOf(
        "watch list",
        "wish list",
        "wishlist",
        "watchlist",
        "вотчлист",
        "вотч лист",
        "виш листе",
        "виш листа",
        "виш листу",
        "виш лист",
        "вишлисте",
        "вишлиста",
        "вишлисту",
        "вишнист",
        "вишлис",
    )
}
