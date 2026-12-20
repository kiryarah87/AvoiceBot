package dev.voicebot.tv.player

import dev.voicebot.tv.apps.TextFold

internal sealed class PlayerCommand {
    data object Pause : PlayerCommand()
    data object Resume : PlayerCommand()
    data object PlayPause : PlayerCommand()
    data object Stop : PlayerCommand()

    /** Close the playing video (`cmd=stop`). Spoken stop words are [Pause]. */
    data object Close : PlayerCommand()
    data class SeekDelta(val deltaMs: Long) : PlayerCommand()
    data class SeekTo(val toMs: Long) : PlayerCommand()
    data object Next : PlayerCommand()
    data object Previous : PlayerCommand()
    data class Volume(val dir: String, val steps: Int) : PlayerCommand()
    data object Remaining : PlayerCommand()
    data object Elapsed : PlayerCommand()
    data class Subtitles(val on: Boolean) : PlayerCommand()
}

/** Local player phrases. A search or an app name returns null so the caller can keep going. */
internal object PlayerCommands {
    private val leading = setOf(
        "пожалуйста", "можно", "давай", "а", "ну", "слушай",
        "сделай", "сделать", "прибавь", "убавь",
    )
    private val trailing = setOf("пожалуйста", "плиз", "please", "фильм", "видео", "плеер", "ролик")
    private val contentTrail = setOf("фильм", "видео", "плеер", "ролик")
    private val searchLeads = setOf(
        "найди", "найти", "открой", "открыть", "запусти", "запустить", "покажи", "поищи", "поиск", "ищи",
    )
    private val seekVerbs = setOf(
        "перемотай", "перемотать", "промотай", "промотать", "мотай", "отмотай", "отмотать", "перейди", "перейти",
    )
    private val skipWords = setOf("на", "в", "во", "с", "к", "фильм", "видео", "плеер", "ролик")
    private val minuteUnits = setOf("мин", "минуту", "минута", "минуты", "минут")
    private val units = minuteUnits + setOf("сек", "секунду", "секунда", "секунды", "секунд", "час", "часа", "часов")
    private val ordinalSuffix = setOf("ю", "й", "я", "го", "ую", "ой", "ая", "ый", "ое", "ью")
    private val stepWords = setOf("шаг", "шага", "шагов", "пункт", "пункта", "пунктов")
    private val controlWords = setOf(
        "пауза", "паузу", "стоп", "останови", "остановись", "остановить",
        "громче", "погромче", "тише", "потише", "перемотай", "перемотать",
        "промотай", "промотать", "мотай", "отмотай", "отмотать", "субтитры",
    )
    private val time = Regex("""(\d{1,2}):(\d{2})(?::(\d{2}))?""")
    private val ones = mapOf(
        "ноль" to 0, "один" to 1, "одна" to 1, "одну" to 1, "одно" to 1,
        "два" to 2, "две" to 2, "три" to 3, "четыре" to 4, "пять" to 5,
        "шесть" to 6, "семь" to 7, "восемь" to 8, "девять" to 9, "десять" to 10,
        "одиннадцать" to 11, "двенадцать" to 12, "тринадцать" to 13, "четырнадцать" to 14,
        "пятнадцать" to 15, "шестнадцать" to 16, "семнадцать" to 17, "восемнадцать" to 18,
        "девятнадцать" to 19,
    )
    private val tens = mapOf(
        "двадцать" to 20, "тридцать" to 30, "сорок" to 40, "пятьдесят" to 50,
        "шестьдесят" to 60, "семьдесят" to 70, "восемьдесят" to 80, "девяносто" to 90,
    )
    private val ordinals = mapOf(
        "первую" to 1, "первая" to 1, "первый" to 1, "вторую" to 2, "вторая" to 2,
        "третью" to 3, "четвертую" to 4, "пятую" to 5, "шестую" to 6, "седьмую" to 7,
        "восьмую" to 8, "девятую" to 9, "десятую" to 10, "двадцатую" to 20,
        "тридцатую" to 30, "сороковую" to 40, "пятидесятую" to 50, "шестидесятую" to 60,
    )
    private val exact = mapOf(
        "пауза" to PlayerCommand.Pause,
        "паузу" to PlayerCommand.Pause,
        "на паузу" to PlayerCommand.Pause,
        "поставь на паузу" to PlayerCommand.Pause,
        "поставь паузу" to PlayerCommand.Pause,
        "стоп" to PlayerCommand.Pause,
        "останови" to PlayerCommand.Pause,
        "остановись" to PlayerCommand.Pause,
        "остановить" to PlayerCommand.Pause,
        "выключи видео" to PlayerCommand.Close,
        "выключить видео" to PlayerCommand.Close,
        "закрой видео" to PlayerCommand.Close,
        "закрыть видео" to PlayerCommand.Close,
        "закрой плеер" to PlayerCommand.Close,
        "закрыть плеер" to PlayerCommand.Close,
        "продолжи" to PlayerCommand.Resume,
        "продолжить" to PlayerCommand.Resume,
        "продолжай" to PlayerCommand.Resume,
        "играй" to PlayerCommand.Resume,
        "играть" to PlayerCommand.Resume,
        "дальше" to PlayerCommand.Resume,
        "воспроизведи" to PlayerCommand.Resume,
        "воспроизвести" to PlayerCommand.Resume,
        "сними с паузы" to PlayerCommand.Resume,
        "снять с паузы" to PlayerCommand.Resume,
        "сними паузу" to PlayerCommand.Resume,
        "играй дальше" to PlayerCommand.Resume,
        "плей пауза" to PlayerCommand.PlayPause,
        "play pause" to PlayerCommand.PlayPause,
        "пауза плей" to PlayerCommand.PlayPause,
        "переключи паузу" to PlayerCommand.PlayPause,
        "переключи воспроизведение" to PlayerCommand.PlayPause,
        "следующая серия" to PlayerCommand.Next,
        "следующую серию" to PlayerCommand.Next,
        "следующий" to PlayerCommand.Next,
        "следующая" to PlayerCommand.Next,
        "следующую" to PlayerCommand.Next,
        "дальше серию" to PlayerCommand.Next,
        "дальше серии" to PlayerCommand.Next,
        "некст" to PlayerCommand.Next,
        "предыдущая серия" to PlayerCommand.Previous,
        "предыдущую серию" to PlayerCommand.Previous,
        "предыдущий" to PlayerCommand.Previous,
        "предыдущая" to PlayerCommand.Previous,
        "прошлая серия" to PlayerCommand.Previous,
        "прошлую серию" to PlayerCommand.Previous,
        "громче" to PlayerCommand.Volume("up", 1),
        "погромче" to PlayerCommand.Volume("up", 1),
        "сделай громче" to PlayerCommand.Volume("up", 1),
        "тише" to PlayerCommand.Volume("down", 1),
        "потише" to PlayerCommand.Volume("down", 1),
        "сделай тише" to PlayerCommand.Volume("down", 1),
        "выключи звук" to PlayerCommand.Volume("mute", 1),
        "выключить звук" to PlayerCommand.Volume("mute", 1),
        "отключи звук" to PlayerCommand.Volume("mute", 1),
        "без звука" to PlayerCommand.Volume("mute", 1),
        "включи звук" to PlayerCommand.Volume("unmute", 1),
        "включить звук" to PlayerCommand.Volume("unmute", 1),
        "со звуком" to PlayerCommand.Volume("unmute", 1),
        "сколько осталось" to PlayerCommand.Remaining,
        "сколько осталось времени" to PlayerCommand.Remaining,
        "сколько еще" to PlayerCommand.Remaining,
        "сколько уже осталось" to PlayerCommand.Remaining,
        "сколько идет" to PlayerCommand.Elapsed,
        "сколько уже идет" to PlayerCommand.Elapsed,
        "включи субтитры" to PlayerCommand.Subtitles(true),
        "включить субтитры" to PlayerCommand.Subtitles(true),
        "выключи субтитры" to PlayerCommand.Subtitles(false),
        "выключить субтитры" to PlayerCommand.Subtitles(false),
        "отключи субтитры" to PlayerCommand.Subtitles(false),
        "убери субтитры" to PlayerCommand.Subtitles(false),
        "в начало" to PlayerCommand.SeekTo(0),
        "с начала" to PlayerCommand.SeekTo(0),
        "сначала" to PlayerCommand.SeekTo(0),
        "в самое начало" to PlayerCommand.SeekTo(0),
        "перемотай в начало" to PlayerCommand.SeekTo(0),
        "промотай в начало" to PlayerCommand.SeekTo(0),
        "вперед" to PlayerCommand.SeekDelta(30_000),
        "назад" to PlayerCommand.SeekDelta(-30_000),
        "перемотай" to PlayerCommand.SeekDelta(30_000),
        "промотай" to PlayerCommand.SeekDelta(30_000),
        "перемотай вперед" to PlayerCommand.SeekDelta(30_000),
        "промотай вперед" to PlayerCommand.SeekDelta(30_000),
        "перемотай назад" to PlayerCommand.SeekDelta(-30_000),
        "промотай назад" to PlayerCommand.SeekDelta(-30_000),
    )

    fun parse(raw: String): PlayerCommand? {
        var tokens = tokenize(raw)
        if (tokens.isEmpty()) return null
        tokens = strip(tokens)
        if (tokens.isEmpty()) return null
        if (isSearch(tokens)) return null
        exact(tokens)?.let { return it }
        parseVolume(tokens)?.let { return it }
        return parseSeek(tokens)
    }

    /**
     * A player phrase that must not be sent to the bridge while something is playing.
     * Search and app names stay false.
     */
    fun blocksBridge(raw: String): Boolean {
        if (parse(raw) != null) return true
        val tokens = strip(tokenize(raw))
        if (tokens.isEmpty() || isSearch(tokens)) return false
        return tokens.first() in controlWords
    }

    fun label(command: PlayerCommand): String {
        return when (command) {
            PlayerCommand.Pause -> "⏸ Пауза"
            PlayerCommand.Resume -> "▶ Продолжаю"
            PlayerCommand.PlayPause -> "⏯ Пауза"
            PlayerCommand.Stop -> "⏸ Пауза"
            PlayerCommand.Close -> "⏹ Закрыл"
            is PlayerCommand.SeekDelta -> seekLabel(command.deltaMs, capped = false)
            is PlayerCommand.SeekTo -> if (command.toMs == 0L) "⏪ В начало" else "⏩ ${PlayerClock.clock(command.toMs)}"
            PlayerCommand.Next -> "⏭ Следующая серия"
            PlayerCommand.Previous -> "⏮ Предыдущая серия"
            is PlayerCommand.Volume -> when (command.dir) {
                "down" -> "🔉 Тише"
                "mute" -> "🔇 Без звука"
                "unmute" -> "🔊 Звук"
                else -> "🔊 Громче"
            }
            PlayerCommand.Remaining -> "Сколько осталось"
            PlayerCommand.Elapsed -> "Сколько идёт"
            is PlayerCommand.Subtitles -> if (command.on) "💬 Субтитры" else "💬 Без субтитров"
        }
    }

    fun seekLabel(deltaMs: Long, capped: Boolean): String {
        val text = PlayerClock.span(kotlin.math.abs(deltaMs))
        val base = if (deltaMs >= 0) "⏩ +$text" else "⏪ −$text"
        return if (capped) "$base (лимит)" else base
    }

    private fun tokenize(raw: String): List<String> {
        val folded = TextFold.fold(raw)
        if (folded.isEmpty()) return emptyList()
        val kept = buildString(raw.length) {
            for (char in raw.lowercase().replace('ё', 'е')) {
                when {
                    char.isLetterOrDigit() || char == ':' -> append(char)
                    else -> append(' ')
                }
            }
        }
        return kept.trim().replace(Regex(" +"), " ").split(" ").filter { it.isNotEmpty() }
    }

    private fun strip(tokens: List<String>): List<String> {
        var rest = tokens
        while (rest.firstOrNull() in leading) rest = rest.drop(1)
        while (rest.lastOrNull() in setOf("пожалуйста", "плиз", "please")) rest = rest.dropLast(1)
        return rest
    }

    private fun isSearch(tokens: List<String>): Boolean {
        val first = tokens.first()
        if (first in searchLeads) return true
        if (first == "включи" || first == "включить" || first == "выключи" || first == "выключить") {
            val second = tokens.getOrNull(1)
            if ((first == "выключи" || first == "выключить") && second == "видео" && tokens.size == 2) return false
            return second != "звук" && second != "звука" && second != "субтитры"
        }
        return false
    }

    private fun exact(tokens: List<String>): PlayerCommand? {
        exact[tokens.joinToString(" ")]?.let { return it }
        if (tokens.size > 1 && tokens.last() in trailing) {
            val command = exact[tokens.dropLast(1).joinToString(" ")] ?: return null
            // «продолжи фильм» is a bridge resume, not an unpause. «останови фильм» still pauses.
            if (command is PlayerCommand.Resume && tokens.last() in contentTrail) return null
            return command
        }
        return null
    }

    private fun parseVolume(tokens: List<String>): PlayerCommand.Volume? {
        val dir = when (tokens.firstOrNull()) {
            "громче", "погромче" -> "up"
            "тише", "потише" -> "down"
            else -> return null
        }
        if (tokens.size == 1) return PlayerCommand.Volume(dir, 1)
        var index = 1
        if (tokens[index] == "на") index++
        val number = readNumber(tokens, index) ?: return null
        val after = number.second
        if (after < tokens.size) {
            if (tokens[after] !in stepWords || after + 1 != tokens.size) return null
        }
        return PlayerCommand.Volume(dir, number.first.coerceIn(1, 20))
    }

    private fun parseSeek(tokens: List<String>): PlayerCommand? {
        var index = 0
        var direction = 1
        var sawDirection = false
        var sawVerb = false
        var span: Span? = null
        if (index < tokens.size && tokens[index] in seekVerbs) {
            sawVerb = true
            index++
        }
        while (index < tokens.size) {
            val token = tokens[index]
            when {
                token in skipWords -> index++
                token == "вперед" -> {
                    direction = 1
                    sawDirection = true
                    index++
                }
                token == "назад" -> {
                    direction = -1
                    sawDirection = true
                    index++
                }
                token == "начало" || token == "начала" || token == "сначала" -> {
                    if (index + 1 != tokens.size) return null
                    return PlayerCommand.SeekTo(0)
                }
                else -> {
                    val read = readSpan(tokens, index) ?: return null
                    if (span != null) return null
                    span = read
                    index = read.next
                }
            }
        }
        val found = span ?: return if (sawVerb || sawDirection) PlayerCommand.SeekDelta(direction * 30_000L) else null
        return if (found.absolute) PlayerCommand.SeekTo(found.ms) else PlayerCommand.SeekDelta(direction * found.ms)
    }

    private data class Span(val ms: Long, val absolute: Boolean, val next: Int)

    private fun readSpan(tokens: List<String>, index: Int): Span? {
        if (index >= tokens.size) return null
        when (tokens[index]) {
            "полчаса" -> return Span(30 * 60_000L, false, index + 1)
            "полминуты" -> return Span(30_000L, false, index + 1)
        }
        time.matchEntire(tokens[index])?.let { match ->
            val first = match.groupValues[1].toLong()
            val second = match.groupValues[2].toLong()
            val third = match.groupValues[3]
            val ms = if (third.isNotEmpty()) {
                (first * 3_600 + second * 60 + third.toLong()) * 1_000
            } else {
                (first * 60 + second) * 1_000
            }
            return Span(ms, true, index + 1)
        }
        readOrdinal(tokens, index)?.let { ordinal ->
            val unit = tokens.getOrNull(ordinal.second)
            if (unit in minuteUnits) return Span(ordinal.first * 60_000L, true, ordinal.second + 1)
        }
        if (tokens[index] in units) return Span(unitMs(tokens[index]), false, index + 1)
        val number = readNumber(tokens, index) ?: return null
        val unit = tokens.getOrNull(number.second) ?: return null
        if (unit !in units) return null
        return Span(number.first * unitMs(unit), false, number.second + 1)
    }

    private fun readOrdinal(tokens: List<String>, index: Int): Pair<Int, Int>? {
        val token = tokens.getOrNull(index) ?: return null
        ordinals[token]?.let { return it to index + 1 }
        val number = readNumber(tokens, index) ?: return null
        val suffix = tokens.getOrNull(number.second)
        if (suffix in ordinalSuffix) return number.first to number.second + 1
        return null
    }

    private fun readNumber(tokens: List<String>, index: Int): Pair<Int, Int>? {
        if (index >= tokens.size) return null
        val token = tokens[index]
        token.toIntOrNull()?.let { return it to index + 1 }
        ones[token]?.let { return it to index + 1 }
        val ten = tens[token] ?: return null
        val one = tokens.getOrNull(index + 1)?.let { ones[it] }
        return if (one != null) ten + one to index + 2 else ten to index + 1
    }

    private fun unitMs(unit: String): Long {
        return when (unit) {
            "сек", "секунду", "секунда", "секунды", "секунд" -> 1_000L
            "час", "часа", "часов" -> 3_600_000L
            else -> 60_000L
        }
    }
}

internal object ChatPhrases {
    private val open = setOf(
        "открой чат", "открыть чат", "покажи чат", "включи чат", "запусти чат",
        "открой панель", "открыть панель", "покажи панель",
    )

    fun isOpenChat(raw: String): Boolean = TextFold.fold(raw) in open
}

internal sealed class ScreenCommand {
    data object Settings : ScreenCommand()
    data object Help : ScreenCommand()
}

/**
 * voiceBot's own screens. «Открой настройки» is not here: that alias opens
 * Android TV system settings.
 */
internal object ScreenPhrases {
    private val settings = setOf(
        "открой настройки бота",
        "настройки бота",
        "открой настройки voicebot",
        "открой настройки войсбота",
        "настройки voicebot",
        "настройки войсбота",
        "перейди в настройки бота",
    )
    private val help = setOf(
        "открой справку",
        "покажи справку",
        "справка",
        "справка по командам",
        "открой справку по командам",
        "покажи команды",
        "какие есть команды",
        "голосовые команды",
        "помощь",
    )

    fun parse(raw: String): ScreenCommand? {
        val text = TextFold.fold(raw)
        if (text in settings) return ScreenCommand.Settings
        if (text in help) return ScreenCommand.Help
        return null
    }
}

internal object PlayerClock {
    fun span(ms: Long): String {
        val abs = kotlin.math.abs(ms)
        return when {
            abs >= 3_600_000L && abs % 3_600_000L == 0L -> "${abs / 3_600_000L} ч"
            abs >= 60_000L && abs % 60_000L == 0L -> "${abs / 60_000L} мин"
            else -> "${abs / 1_000L} с"
        }
    }

    fun clock(ms: Long): String {
        val total = (ms / 1_000L).coerceAtLeast(0)
        val hours = total / 3_600
        val minutes = (total % 3_600) / 60
        val seconds = total % 60
        return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds)
        else "%d:%02d".format(minutes, seconds)
    }

    fun remaining(positionMs: Long, durationMs: Long): String {
        val left = (durationMs - positionMs).coerceAtLeast(0)
        return "Осталось ${span(left)}"
    }

    fun elapsed(positionMs: Long): String = "Идёт ${span(positionMs)}"
}

internal object PlayerQueries {
    fun of(command: PlayerCommand): String {
        return when (command) {
            PlayerCommand.Pause -> "action=media&cmd=pause"
            PlayerCommand.Resume -> "action=media&cmd=play"
            PlayerCommand.PlayPause -> "action=media&cmd=play-pause"
            PlayerCommand.Stop -> "action=media&cmd=stop"
            PlayerCommand.Close -> "action=media&cmd=stop"
            PlayerCommand.Next -> "action=media&cmd=next"
            PlayerCommand.Previous -> "action=media&cmd=previous"
            is PlayerCommand.SeekDelta -> "action=seek&delta_ms=${command.deltaMs}"
            is PlayerCommand.SeekTo -> "action=seek&to_ms=${command.toMs}"
            PlayerCommand.Remaining, PlayerCommand.Elapsed -> "action=status"
            is PlayerCommand.Volume -> "action=volume&dir=${command.dir}&steps=${command.steps}"
            is PlayerCommand.Subtitles -> "action=subtitles&on=${if (command.on) 1 else 0}"
        }
    }
}

internal object PlayerMessages {
    const val FAILED = "Не удалось управлять плеером"
    const val SUBTITLES = "Этот плеер не даёт переключать субтитры голосом"
    const val NO_PLAYER = "Плеер не играет"
    const val NO_TIME = "Плеер не сообщил время"
    const val UNPARSED = "Не понял команду плеера"

    /**
     * `ok: true` confirmed the command, including a paced seek that returns `approx: true`
     * because the player has no playback position. Only `ok: false` is a failure.
     */
    fun accepted(body: ControlBody): Boolean = body.ok

    /** Success text. A capped seek shows the distance that actually ran. */
    fun success(command: PlayerCommand, body: ControlBody): String {
        val actual = body.actualDeltaMs
        if (body.capped && actual != null &&
            (command is PlayerCommand.SeekDelta || command is PlayerCommand.SeekTo)
        ) {
            return PlayerCommands.seekLabel(actual, capped = true)
        }
        return PlayerCommands.label(command)
    }

    /** What to say when the helper did not confirm the command. Never the success label. */
    fun denied(command: PlayerCommand): String {
        return when (command) {
            is PlayerCommand.SeekDelta, is PlayerCommand.SeekTo -> "Не получилось перемотать"
            is PlayerCommand.Volume -> "Не получилось изменить громкость"
            PlayerCommand.Pause, PlayerCommand.Stop -> "Не получилось поставить на паузу"
            PlayerCommand.Close -> "Не получилось закрыть"
            PlayerCommand.Resume, PlayerCommand.PlayPause -> "Не получилось продолжить"
            PlayerCommand.Next, PlayerCommand.Previous -> "Не получилось переключить серию"
            PlayerCommand.Remaining, PlayerCommand.Elapsed -> NO_PLAYER
            is PlayerCommand.Subtitles -> SUBTITLES
        }
    }

    fun slow(message: String): Boolean {
        return message == FAILED || message == SUBTITLES || message == NO_PLAYER ||
            message == NO_TIME || message == UNPARSED || message.startsWith("Не получилось")
    }
}

/** Whether a video closed a moment ago should be opened again, and how to attach its position. */
internal object PlayerResume {
    const val WINDOW_MS = 30L * 60L * 1000L

    fun shouldReopen(state: String?, savedAt: Long, now: Long): Boolean {
        if (savedAt <= 0L || now < savedAt || now - savedAt >= WINDOW_MS) return false
        return state == "none" || state == "stopped"
    }

    fun withTime(url: String, positionMs: Long): String {
        val seconds = (positionMs / 1000L).coerceAtLeast(0L)
        val without = url.replace(Regex("([?&])t=\\d*"), "").trimEnd('?', '&')
        val join = if ('?' in without) "&" else "?"
        return "$without${join}t=$seconds"
    }
}
