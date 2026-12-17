package dev.voicebot.tv.apps

import dev.voicebot.tv.protocol.ResultCard
import dev.voicebot.tv.ui.AppSources

internal data class PickedCard(
    val card: ResultCard,
    val score: Double,
)

/** Chooses which bridge card belongs to the app the user named. */
internal object CardPick {
    private val year = Regex("""(?:19|20)\d{2}""")

    fun pick(
        cards: List<ResultCard>,
        targetPackage: String,
        rawTitle: String,
        normalizedTitle: String,
        yearValue: Int?,
        youtube: Boolean,
    ): PickedCard? {
        val pool = cards.filter { matches(it, targetPackage, youtube) }
        if (pool.isEmpty()) return null
        if (youtube) {
            val videos = pool.filter { isVideo(it) }.ifEmpty { pool }
            val best = videos.maxBy { score(it, rawTitle, normalizedTitle, yearValue) }
            val bestScore = score(best, rawTitle, normalizedTitle, yearValue)
            val chosen = if (bestScore >= 0.80) best else videos.first()
            return PickedCard(chosen, score(chosen, rawTitle, normalizedTitle, yearValue))
        }
        val top = pool.maxBy { score(it, rawTitle, normalizedTitle, yearValue) }
        val topScore = score(top, rawTitle, normalizedTitle, yearValue)
        if (topScore >= 0.62 || (pool.size == 1 && topScore >= 0.40)) {
            return PickedCard(top, topScore)
        }
        return null
    }

    fun others(cards: List<ResultCard>, targetPackage: String, youtube: Boolean): List<ResultCard> {
        return cards.filterNot { matches(it, targetPackage, youtube) }
    }

    fun score(card: ResultCard, rawTitle: String, normalizedTitle: String, yearValue: Int?): Double {
        val titleForms = TextFold.forms(rawTitle) + TextFold.forms(normalizedTitle)
        val cardForms = TextFold.forms(card.title)
        var best = 0.0
        for (left in titleForms) {
            for (right in cardForms) {
                val value = Fuzzy.score(left, right)
                if (value > best) best = value
            }
        }
        val cardYear = year.find(listOfNotNull(card.title, card.subtitle).joinToString(" "))?.value?.toIntOrNull()
        if (yearValue != null && cardYear != null) {
            best += if (yearValue == cardYear) 0.12 else -0.25
        }
        return best.coerceIn(0.0, 1.0)
    }

    fun matches(card: ResultCard, targetPackage: String, youtube: Boolean): Boolean {
        val pkg = AppSources.packageName(card)
        if (pkg != null && samePackage(pkg, targetPackage)) return true
        if (!youtube) return false
        if (isVideo(card)) return true
        if (pkg != null && (pkg.contains("smarttube", true) || pkg.contains("youtube", true))) return true
        return false
    }

    private fun isVideo(card: ResultCard): Boolean {
        return card.type.equals("youtube", ignoreCase = true) || !card.videoId.isNullOrBlank()
    }

    private fun samePackage(left: String, right: String): Boolean {
        return left.equals(right, ignoreCase = true)
    }

}
