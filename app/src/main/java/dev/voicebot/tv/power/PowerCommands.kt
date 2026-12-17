package dev.voicebot.tv.power

import dev.voicebot.tv.library.LibraryCommands

/** Local sleep and power phrases. Sound, subtitles, and app names stay null. */
internal sealed class PowerCommand {
    data class In(val delayMs: Long) : PowerCommand()
    data object AfterMedia : PowerCommand()
    data object Status : PowerCommand()
    data object Cancel : PowerCommand()
    data object Standby : PowerCommand()
    data object Wake : PowerCommand()
}

internal object PowerCommands {
    private val fillers = setOf("пожалуйста", "можно", "давай")
    private val after = setOf(
        "выключи после серии",
        "выключи после фильма",
        "выключи когда закончится",
        "выключи когда закончится фильм",
        "выключи когда закончится серия",
        "выключи когда закончится это",
        "выключи после этого",
        "выключи после просмотра",
        "выключи по окончании",
        "выключи в конце",
        "выключи в конце фильма",
        "выключи в конце серии",
        "после серии выключи",
        "после фильма выключи",
        "когда закончится выключи",
        "таймер сна после серии",
        "таймер сна после фильма",
    )
    private val cancel = setOf(
        "отмени таймер",
        "отменить таймер",
        "отмени таймер сна",
        "отмена таймера",
        "отмени выключение",
        "отмена выключения",
        "отмени сон",
        "не выключай",
        "не выключать",
        "не выключай все",
        "отмена",
    )
    private val status = setOf(
        "сколько до выключения",
        "сколько осталось до выключения",
        "сколько до сна",
        "когда выключение",
        "когда выключишь",
        "когда выключится",
        "статус таймера",
        "таймер сна",
    )
    private val standby = setOf(
        "выключи",
        "выключить",
        "выключи все",
        "выключи сейчас",
        "выключи все сейчас",
        "выключи приставку",
        "выключи приставку сейчас",
        "выключи проектор",
        "выключи телевизор",
        "выключи тв",
        "выключи бокс",
        "выключи питание",
        "выключи экран",
        "погаси",
        "погаси все",
    )
    private val wake = setOf(
        "включи проектор",
        "включи телевизор",
        "включи тв",
        "включи экран",
        "разбуди проектор",
        "разбуди телевизор",
        "разбуди тв",
        "разбуди экран",
    )
    private val timed = listOf(
        "поставь таймер сна на ",
        "поставь таймер на ",
        "таймер сна на ",
        "таймер сна через ",
        "таймер на ",
        "выключи через ",
        "выключить через ",
    )
    private val ones = mapOf(
        "один" to 1, "одну" to 1, "одна" to 1, "два" to 2, "две" to 2, "три" to 3,
        "четыре" to 4, "пять" to 5, "шесть" to 6, "семь" to 7, "восемь" to 8,
        "девять" to 9, "десять" to 10, "одиннадцать" to 11, "двенадцать" to 12,
        "тринадцать" to 13, "четырнадцать" to 14, "пятнадцать" to 15,
        "шестнадцать" to 16, "семнадцать" to 17, "восемнадцать" to 18,
        "девятнадцать" to 19, "двадцать" to 20, "тридцать" to 30, "сорок" to 40,
        "пятьдесят" to 50, "шестьдесят" to 60, "семьдесят" to 70,
        "восемьдесят" to 80, "девяносто" to 90,
    )

    fun parse(raw: String): PowerCommand? {
        var text = LibraryCommands.normalize(raw)
        while (true) {
            val next = fillers.firstNotNullOfOrNull { filler ->
                text.takeIf { it.startsWith("$filler ") }?.removePrefix("$filler ")
            } ?: break
            text = next
        }
        text = fillers.fold(text) { acc, filler ->
            if (acc.endsWith(" $filler")) acc.removeSuffix(" $filler") else acc
        }.trim()
        if (text.isEmpty() || blocked(text)) return null
        if (text in cancel) return PowerCommand.Cancel
        if (text in status) return PowerCommand.Status
        if (text in after) return PowerCommand.AfterMedia
        if (text in wake) return PowerCommand.Wake
        if (text in standby) return PowerCommand.Standby
        for (prefix in timed) {
            if (!text.startsWith(prefix)) continue
            val minutes = minutesOf(text.removePrefix(prefix)) ?: return null
            return PowerCommand.In(minutes * 60_000L)
        }
        return null
    }

    fun statusText(remainingMs: Long?, afterMedia: Boolean): String {
        if (afterMedia && remainingMs == null) return "🌙 После серии"
        if (remainingMs == null || remainingMs <= 0L) return "Таймер не стоит"
        return "🌙 Выключу через ${span(remainingMs)}"
    }

    fun warning(seconds: Int): String {
        return "Выключаю через $seconds с — скажи «не выключай»"
    }

    fun countdown(seconds: Int): String {
        return "Выключаю через $seconds… (нажми микрофон — отмена)"
    }

    fun span(ms: Long): String {
        val total = ((ms + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
        val hours = total / 60
        val minutes = total % 60
        return when {
            hours > 0 && minutes > 0 -> "$hours ч $minutes мин"
            hours > 0 -> "$hours ч"
            else -> "$minutes мин"
        }
    }

    private fun blocked(text: String): Boolean {
        val second = text.split(' ').getOrNull(1) ?: return false
        return second == "звук" || second == "звука" || second.startsWith("субтитр")
    }

    private fun minutesOf(raw: String): Long? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val named = when (text) {
            "полчаса", "пол часа", "полчасика" -> 30L
            "час", "один час", "часик", "один часик" -> 60L
            "полтора", "полтора часа", "полтора час" -> 90L
            "два часа", "два час" -> 120L
            "три часа" -> 180L
            "четыре часа" -> 240L
            else -> null
        }
        if (named != null) return named
        val hours = Regex("""^(\d+)\s+час""").find(text)
        if (hours != null) {
            val extra = Regex("""(\d+)\s+мин""").find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            return capped(hours.groupValues[1].toLong() * 60L + extra)
        }
        val digits = Regex("""^(\d+)\s+мин""").find(text)
        if (digits != null) return capped(digits.groupValues[1].toLong())
        val words = text.split(' ').filter { it.isNotEmpty() }
        if (words.any { it.startsWith("час") }) {
            val hoursWord = ones[words.first()]?.toLong() ?: words.first().toLongOrNull()
            if (hoursWord != null) return capped(hoursWord * 60L)
        }
        if (words.last().startsWith("мин") || words.size == 1) {
            val values = words.mapNotNull { ones[it] }
            if (values.isNotEmpty()) return capped(values.sum().toLong())
        }
        return null
    }

    private fun capped(minutes: Long): Long? {
        if (minutes <= 0L || minutes > 12L * 60L) return null
        return minutes
    }
}
