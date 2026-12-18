package dev.voicebot.tv.library

import dev.voicebot.tv.protocol.ResultCard

/** What the utterance asked to put on the list. */
internal enum class AddWant {
    FILM,
    SERIES,
    VIDEO,
    ANY,
}

internal sealed class AddChoice {
    data class One(val card: ResultCard) : AddChoice()
    data class Several(val cards: List<ResultCard>) : AddChoice()
    data object None : AddChoice()
}

/**
 * Picks the work to store for «добавь … в список».
 * A film already on screen wins. YouTube is stored only when the user asked for a video.
 */
internal object LibraryAdd {
    fun want(raw: String): AddWant {
        val words = LibraryCommands.normalize(raw).split(' ').filter { it.isNotEmpty() }
        if (words.any { it in videoWords }) return AddWant.VIDEO
        val seriesAt = words.indexOfFirst { it in seriesWords }
        val filmAt = words.indexOfFirst { it in filmWords }
        return when {
            seriesAt >= 0 && (filmAt < 0 || seriesAt < filmAt) -> AddWant.SERIES
            filmAt >= 0 -> AddWant.FILM
            else -> AddWant.ANY
        }
    }

    /** Phrase sent to the bridge so a misspelling is resolved as a film, not a random video. */
    fun query(title: String, want: AddWant): String {
        return when (want) {
            AddWant.FILM -> "фильм $title"
            AddWant.SERIES -> "сериал $title"
            AddWant.VIDEO -> "видео $title"
            AddWant.ANY -> "фильм или сериал $title"
        }
    }

    fun missing(title: String): String = "Не нашёл «$title»"

    /** «что посмотреть» with nothing saved is a recommendation, not an empty board. */
    fun recommendsWhenEmpty(spoken: String): Boolean {
        return LibraryCommands.normalize(spoken) == "что посмотреть"
    }

    /**
     * [visible] is whatever the panel is showing now. [found] is the bridge reply.
     * The on-screen film is used before anything the reply added.
     */
    fun pick(query: String, want: AddWant, visible: List<ResultCard>, found: List<ResultCard>): AddChoice {
        val shown = choose(query, want, visible, loneCatalog = false)
        if (shown !is AddChoice.None) return shown
        return choose(query, want, found, loneCatalog = true)
    }

    fun isVideo(card: ResultCard): Boolean {
        if (card.type.equals(KIND_YOUTUBE, true) || card.type.equals("video", true)) return true
        if (!card.videoId.isNullOrBlank()) return true
        if (LibraryRules.isYoutube(card.type, card.sourcePackage)) return true
        val url = card.openUrl.orEmpty().lowercase()
        return "youtube.com" in url || "youtu.be" in url
    }

    private fun choose(query: String, want: AddWant, cards: List<ResultCard>, loneCatalog: Boolean): AddChoice {
        val pool = prefer(cards.filter { acceptable(it, want) }, want)
        if (pool.isEmpty()) return AddChoice.None
        val decision = LibraryRules.decide(
            query,
            pool.mapIndexed { index, card -> PickCard(card.title, card.subtitle, index) },
        )
        return when (decision) {
            PickDecision.None -> {
                val only = pool.singleOrNull()
                if (loneCatalog && only != null && isCatalog(only)) AddChoice.One(only) else AddChoice.None
            }
            is PickDecision.One -> AddChoice.One(pool[decision.index])
            is PickDecision.Several -> {
                val works = collapse(decision.indexes.map { pool[it] })
                val only = works.singleOrNull()
                if (only != null) AddChoice.One(only) else AddChoice.Several(works)
            }
        }
    }

    /** Previous result cards, one row per work. Pronouns such as «их» are not a title. */
    fun shown(cards: List<ResultCard>, want: AddWant): List<ResultCard> {
        return collapse(prefer(cards.filter { acceptable(it, want) }, want))
    }

    /** Same TMDB id, or the same title and year, across apps. Conflicting years stay apart. */
    fun collapse(cards: List<ResultCard>): List<ResultCard> {
        val kept = mutableListOf<ResultCard>()
        for (card in cards) {
            val index = kept.indexOfFirst { sameWork(it, card) }
            if (index < 0) kept += card
            else if (richer(card, kept[index])) kept[index] = card
        }
        return kept
    }

    fun sameWork(left: ResultCard, right: ResultCard): Boolean {
        val leftId = LibraryRules.tmdbId(left.openUrl, left.imageUrl, left.subtitle, left.title)
        val rightId = LibraryRules.tmdbId(right.openUrl, right.imageUrl, right.subtitle, right.title)
        if (leftId != null && leftId == rightId) return true
        val leftName = stem(left)
        val rightName = stem(right)
        if (leftName.isEmpty() || leftName != rightName) return false
        val leftYear = LibraryRules.yearOf(left.title, left.subtitle)
        val rightYear = LibraryRules.yearOf(right.title, right.subtitle)
        if (leftYear != null && rightYear != null) return leftYear == rightYear
        return true
    }

    private fun acceptable(card: ResultCard, want: AddWant): Boolean {
        if (card.type == "action" || card.type == "section" || card.type == "hint") return false
        if (card.title.isBlank()) return false
        if (isVideo(card) && want != AddWant.VIDEO) return false
        return true
    }

    private fun prefer(cards: List<ResultCard>, want: AddWant): List<ResultCard> {
        val movies = cards.filter { isMovie(it) }
        val series = cards.filter { isSeries(it) }
        val catalog = cards.filter { isCatalog(it) }
        return when (want) {
            AddWant.FILM -> movies.ifEmpty { series }.ifEmpty { catalog }
            AddWant.SERIES -> series.ifEmpty { movies }.ifEmpty { catalog }
            AddWant.VIDEO -> cards.filter { isVideo(it) }
            AddWant.ANY -> catalog
        }
    }

    private fun isMovie(card: ResultCard): Boolean {
        return card.type.equals(KIND_FILM, true) || card.type.equals("movie", true)
    }

    private fun isSeries(card: ResultCard): Boolean {
        val type = card.type.lowercase()
        return type == KIND_SERIES || type == "tv" || type == "show"
    }

    private fun isCatalog(card: ResultCard): Boolean {
        if (isVideo(card)) return false
        return isMovie(card) || isSeries(card) || LibraryRules.tmdbId(card.openUrl, card.imageUrl, card.subtitle) != null
    }

    private fun stem(card: ResultCard): String {
        return LibraryRules.normalizeTitle(card.title)
            .replace(Regex("""\b(?:19|20)\d{2}\b"""), " ")
            .trim()
            .replace(Regex(" +"), " ")
    }

    private fun richer(next: ResultCard, current: ResultCard): Boolean {
        fun score(card: ResultCard): Int {
            var value = 0
            if (LibraryRules.tmdbId(card.openUrl, card.imageUrl, card.subtitle, card.title) != null) value += 4
            if (!card.openUrl.isNullOrBlank()) value += 2
            if (!card.imageUrl.isNullOrBlank()) value += 1
            if (LibraryRules.yearOf(card.title, card.subtitle) != null) value += 1
            return value
        }
        return score(next) > score(current)
    }

    private val videoWords = setOf("видео", "ролик", "ютуб", "ютубе", "youtube")
    private val seriesWords = setOf("сериал", "сериала", "сериалы")
    private val filmWords = setOf("фильм", "фильма", "кино", "мультфильм", "мультфильма", "мульт")
}
