package dev.voicebot.tv.library

import dev.voicebot.tv.apps.Fuzzy
import dev.voicebot.tv.apps.TextFold
import dev.voicebot.tv.player.PlayerClock
import kotlin.math.abs

internal sealed class ResumeChoice {
    data class One(val entry: HistoryEntry) : ResumeChoice()
    data class Many(val entries: List<HistoryEntry>) : ResumeChoice()
    data object None : ResumeChoice()
}

internal data class PickCard(
    val title: String,
    val subtitle: String? = null,
    val index: Int = 0,
)

internal sealed class PickDecision {
    data class One(val index: Int) : PickDecision()
    data class Several(val indexes: List<Int>) : PickDecision()
    data object None : PickDecision()
}

internal object LibraryRules {
    const val FINISH_REMAINING_MS = 3L * 60L * 1000L
    const val MIN_DURATION_MS = 5L * 60L * 1000L
    const val YOUTUBE_MIN_MS = 10L * 60L * 1000L
    const val MAX_HISTORY = 200
    const val WEEK_MS = 7L * 24L * 60L * 60L * 1000L
    const val CLEAR_GAP_MS = 12L * 60L * 60L * 1000L
    const val SEEK_GAP_MS = 60_000L
    const val SEEK_LEAD_MS = 10_000L
    const val MAX_REWIND_MS = 15_000L
    const val BADGE_TTL_MS = 6L * 60L * 60L * 1000L
    const val RESUME_WAIT_MS = 25_000L
    const val POLL_MS = 30_000L

    private val yearPattern = Regex("""(?:19|20)\d{2}""")
    private val tmdbPattern = Regex(
        """(?:tmdb(?:id)?[=:/]|themoviedb\.org/(?:movie|tv)/)(\d{2,})""",
        RegexOption.IGNORE_CASE,
    )

    fun normalizeTitle(raw: String): String {
        val folded = TextFold.fold(raw)
        if (folded.isEmpty()) return ""
        return folded.split(' ').joinToString(" ") { TextFold.nominative(it) }
    }

    /** SmartTube reports a stale session title of "OK". A real opened title is longer. */
    fun keepPlayTitle(title: String): Boolean {
        val trimmed = title.trim()
        if (trimmed.length < 3) return false
        if (trimmed.equals("OK", ignoreCase = true) || trimmed.equals("ок", ignoreCase = true)) return false
        return true
    }

    fun resumePaused(state: String?): Boolean = state == "paused"

    fun sameTitle(left: String, right: String): Boolean {
        val a = normalizeTitle(left)
        val b = normalizeTitle(right)
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        if (a.length >= 4 && b.contains(a)) return true
        if (b.length >= 4 && a.contains(b)) return true
        return false
    }

    fun exactTitle(left: String, right: String): Boolean {
        return normalizeTitle(left) == normalizeTitle(right) && normalizeTitle(left).isNotEmpty()
    }

    fun yearOf(vararg parts: String?): Int? {
        val text = parts.filterNotNull().joinToString(" ")
        return yearPattern.find(text)?.value?.toIntOrNull()
    }

    fun tmdbId(vararg parts: String?): String? {
        val text = parts.filterNotNull().joinToString(" ")
        return tmdbPattern.find(text)?.groupValues?.getOrNull(1)
    }

    fun isYoutube(kind: String?, packageName: String?): Boolean {
        if (kind.equals(KIND_YOUTUBE, true)) return true
        val pkg = packageName?.lowercase().orEmpty()
        return pkg.contains("youtube") || pkg.contains("smarttube")
    }

    fun acceptDuration(durationMs: Long, youtube: Boolean): Boolean {
        if (durationMs <= 0L) return true
        return if (youtube) durationMs > YOUTUBE_MIN_MS else durationMs >= MIN_DURATION_MS
    }

    fun isFinished(positionMs: Long, durationMs: Long): Boolean {
        if (durationMs <= 0L || positionMs < 0L) return false
        val remaining = durationMs - positionMs
        val ratio = positionMs >= (durationMs * 92L) / 100L
        return ratio || remaining < FINISH_REMAINING_MS
    }

    /** Seek target, or null when the player is already close or a rewind would pass its own resume. */
    fun seekTo(savedMs: Long, currentMs: Long): Long? {
        if (savedMs < 0L || currentMs < 0L) return null
        if (abs(currentMs - savedMs) <= SEEK_GAP_MS) return null
        val target = (savedMs - SEEK_LEAD_MS).coerceAtLeast(0L)
        if (target < currentMs && currentMs - target > MAX_REWIND_MS) return null
        return target
    }

    fun isDuplicate(item: WatchItem, title: String, year: Int?): Boolean {
        if (!exactTitle(item.title, title) && !exactTitle(item.originalTitle.orEmpty(), title)) return false
        if (item.year != null && year != null && item.year != year) return false
        return true
    }

    fun orderedWatch(items: List<WatchItem>): List<WatchItem> {
        val fresh = items.filterNot { it.watched }.sortedByDescending { it.addedAt }
        val seen = items.filter { it.watched }.sortedByDescending { it.addedAt }
        return fresh + seen
    }

    fun pickOne(items: List<WatchItem>, roll: (Int) -> Int): WatchItem? {
        val open = items.filterNot { it.watched }
        if (open.isEmpty()) return null
        val available = open.filter { !it.packageName.isNullOrBlank() || !it.openUrl.isNullOrBlank() }
        val pool = available.ifEmpty { open }
        if (pool.isEmpty()) return null
        return pool[roll(pool.size).coerceIn(0, pool.lastIndex)]
    }

    fun resumeChoice(entries: List<HistoryEntry>, now: Long, title: String?): ResumeChoice {
        if (title != null) {
            val hits = entries.filter { sameTitle(it.title, title) }.sortedByDescending { it.lastSeen }
            if (hits.isEmpty()) return ResumeChoice.None
            val open = hits.filterNot { it.finished }
            val pool = open.ifEmpty { hits }
            if (pool.size == 1) return ResumeChoice.One(pool.first())
            return ResumeChoice.Many(pool)
        }
        val week = entries
            .filter { !it.finished && now - it.lastSeen in 0..WEEK_MS }
            .sortedByDescending { it.lastSeen }
        if (week.isEmpty()) return ResumeChoice.None
        if (week.size == 1) return ResumeChoice.One(week.first())
        val gap = week[0].lastSeen - week[1].lastSeen
        if (gap >= CLEAR_GAP_MS) return ResumeChoice.One(week.first())
        return ResumeChoice.Many(week)
    }

    fun weekHistory(entries: List<HistoryEntry>, now: Long): List<HistoryEntry> {
        return entries
            .filter { now - it.lastSeen in 0..WEEK_MS }
            .sortedByDescending { it.lastSeen }
    }

    fun mergedTitle(stored: String, session: String): String {
        val old = normalizeTitle(stored)
        val next = normalizeTitle(session)
        if (next.isNotEmpty() && old.isNotEmpty() && next.contains(old) && session.length >= stored.length) {
            return session
        }
        if (old.isNotEmpty() && next.isNotEmpty() && old.contains(next) && stored.length > session.length) {
            return stored
        }
        return session.ifBlank { stored }
    }

    fun sameWork(entry: HistoryEntry, packageName: String?, title: String): Boolean {
        val pkg = packageName?.takeIf { it.isNotBlank() }
        val entryPkg = entry.packageName?.takeIf { it.isNotBlank() }
        if (pkg != null && entryPkg != null && !pkg.equals(entryPkg, true)) return false
        if (pkg != null && entryPkg == null) return false
        return sameTitle(entry.title, title)
    }

    fun decide(query: String, cards: List<PickCard>): PickDecision {
        val wanted = normalizeTitle(query)
        if (wanted.isEmpty() || cards.isEmpty()) return PickDecision.None
        val scored = cards.map { card ->
            Scored(card, titleScore(wanted, card.title), yearOf(card.title, card.subtitle))
        }
        val good = scored.filter { it.score >= 0.62 }
        if (good.isEmpty()) return PickDecision.None
        val ordered = good.sortedWith(
            compareByDescending<Scored> { it.score }.thenBy { it.card.index }.thenByDescending { it.year ?: 0 },
        )
        val top = ordered.first()
        val exact = ordered.filter { exactTitle(it.card.title, wanted) }
        val longer = scored.filter { candidate ->
            val name = normalizeTitle(candidate.card.title)
            name != wanted && wanted.length >= 3 && name.contains(wanted) && candidate.score >= 0.45
        }
        if (exact.isNotEmpty() && longer.isNotEmpty()) {
            return PickDecision.Several((exact + longer).distinctBy { it.card.index }.take(5).map { it.card.index })
        }
        val second = ordered.getOrNull(1)
        if (second == null) return PickDecision.One(top.card.index)
        val same = exactTitle(top.card.title, second.card.title)
        if (!same && second.score >= 0.70 && top.score - second.score < 0.12) {
            return PickDecision.Several(ordered.take(5).map { it.card.index })
        }
        if (same) {
            val twins = ordered.filter { exactTitle(it.card.title, top.card.title) }
            val chosen = twins.maxWith(compareBy<Scored> { it.year ?: 0 }.thenByDescending { -it.card.index })
            return PickDecision.One(chosen.card.index)
        }
        return PickDecision.One(top.card.index)
    }

    fun added(title: String, year: Int?): String {
        val name = if (year != null) "«$title» ($year)" else "«$title»"
        return "⭐ $name в списке"
    }

    fun resumeLabel(title: String, positionMs: Long): String {
        return "▶ Продолжаю «$title» с ${PlayerClock.clock(positionMs)}"
    }

    private fun titleScore(wanted: String, title: String): Double {
        var best = 0.0
        for (left in TextFold.forms(wanted)) {
            for (right in TextFold.forms(title)) {
                val value = Fuzzy.score(left, right)
                if (value > best) best = value
            }
        }
        return best
    }

    private data class Scored(val card: PickCard, val score: Double, val year: Int?)
}
