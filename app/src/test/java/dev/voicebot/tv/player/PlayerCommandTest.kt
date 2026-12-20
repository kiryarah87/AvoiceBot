package dev.voicebot.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlayerCommandTest {
    @Test
    fun phrases() {
        val cases = listOf(
            "пауза" to PlayerCommand.Pause,
            "стоп" to PlayerCommand.Pause,
            "останови" to PlayerCommand.Pause,
            "остановись" to PlayerCommand.Pause,
            "остановить" to PlayerCommand.Pause,
            "поставь на паузу" to PlayerCommand.Pause,
            "продолжи" to PlayerCommand.Resume,
            "играй" to PlayerCommand.Resume,
            "дальше" to PlayerCommand.Resume,
            "воспроизведи" to PlayerCommand.Resume,
            "сними с паузы" to PlayerCommand.Resume,
            "плей пауза" to PlayerCommand.PlayPause,
            "play pause" to PlayerCommand.PlayPause,
            "перемотай вперёд на пять минут" to PlayerCommand.SeekDelta(5 * 60_000L),
            "промотай назад на 30 секунд" to PlayerCommand.SeekDelta(-30_000L),
            "на полчаса назад" to PlayerCommand.SeekDelta(-30 * 60_000L),
            "перемотай на минуту" to PlayerCommand.SeekDelta(60_000L),
            "вперёд" to PlayerCommand.SeekDelta(30_000L),
            "назад" to PlayerCommand.SeekDelta(-30_000L),
            "перемотай" to PlayerCommand.SeekDelta(30_000L),
            "в начало" to PlayerCommand.SeekTo(0),
            "с начала" to PlayerCommand.SeekTo(0),
            "на 40-ю минуту" to PlayerCommand.SeekTo(40 * 60_000L),
            "на сороковую минуту" to PlayerCommand.SeekTo(40 * 60_000L),
            "перейди на 1:20:00" to PlayerCommand.SeekTo((1 * 3_600 + 20 * 60) * 1_000L),
            "следующая серия" to PlayerCommand.Next,
            "следующий" to PlayerCommand.Next,
            "дальше серию" to PlayerCommand.Next,
            "предыдущая серия" to PlayerCommand.Previous,
            "громче" to PlayerCommand.Volume("up", 1),
            "сделай погромче" to PlayerCommand.Volume("up", 1),
            "сделать погромче" to PlayerCommand.Volume("up", 1),
            "прибавь громче" to PlayerCommand.Volume("up", 1),
            "убавь тише" to PlayerCommand.Volume("down", 1),
            "тише на три" to PlayerCommand.Volume("down", 3),
            "выключи звук" to PlayerCommand.Volume("mute", 1),
            "включи звук" to PlayerCommand.Volume("unmute", 1),
            "сколько осталось" to PlayerCommand.Remaining,
            "сколько идёт" to PlayerCommand.Elapsed,
            "включи субтитры" to PlayerCommand.Subtitles(true),
            "выключи субтитры" to PlayerCommand.Subtitles(false),
            "на пятьдесят пять секунд вперед" to PlayerCommand.SeekDelta(55_000L),
            "перемотай вперед на 2 часа" to PlayerCommand.SeekDelta(2 * 3_600_000L),
            "можно паузу" to PlayerCommand.Pause,
            "останови фильм" to PlayerCommand.Pause,
            "выключи видео" to PlayerCommand.Close,
            "выключить видео" to PlayerCommand.Close,
            "закрой видео" to PlayerCommand.Close,
            "закрыть видео" to PlayerCommand.Close,
            "закрой плеер" to PlayerCommand.Close,
            "закрыть плеер" to PlayerCommand.Close,
        )
        assertEquals(51, cases.size)
        val missed = cases.mapNotNull { (phrase, expected) ->
            val got = PlayerCommands.parse(phrase)
            if (got == expected) null else "$phrase expected=$expected got=$got"
        }
        assertEquals(emptyList<String>(), missed)
    }

    @Test
    fun searchAndAppNamesAreNotPlayerCommands() {
        assertNull(PlayerCommands.parse("найди фильм Вперёд"))
        assertNull(PlayerCommands.parse("открой лампу"))
        assertNull(PlayerCommands.parse("включи ютуб"))
        assertNull(PlayerCommands.parse("найди Матрицу в нуме"))
        assertNull(PlayerCommands.parse("поставь чайник"))
        assertNull(PlayerCommands.parse("выключи ютуб"))
    }

    @Test
    fun aPlayerPhraseDoesNotLookLikeASearch() {
        assertEquals(PlayerCommand.Close, PlayerCommands.parse("выключи видео"))
        assertEquals(true, PlayerCommands.blocksBridge("сделай погромче"))
        assertEquals(true, PlayerCommands.blocksBridge("стоп"))
        assertEquals(true, PlayerCommands.blocksBridge("перемотай куда-нибудь"))
        assertEquals(false, PlayerCommands.blocksBridge("включи ютуб"))
        assertEquals(false, PlayerCommands.blocksBridge("открой лампу"))
        assertEquals(false, PlayerCommands.blocksBridge("найди фильм"))
        assertEquals(false, PlayerCommands.blocksBridge("поставь чайник"))
    }

    @Test
    fun aFailedSeekIsNotAFakeJump() {
        val seek = PlayerCommand.SeekDelta(5 * 60_000L)
        assertEquals("⏩ +5 мин", PlayerCommands.label(seek))
        assertEquals("Не получилось перемотать", PlayerMessages.denied(seek))
        val failed = ControlBodies.parse("""{"ok":false,"approx":true,"reason":"approx"}""")
        assertEquals(false, failed?.ok)
        assertEquals(true, failed?.approx)
        assertEquals(false, PlayerMessages.accepted(failed!!))
        val approximate = ControlBody(ok = true, approx = true)
        assertEquals(true, PlayerMessages.accepted(approximate))
        assertEquals("⏩ +2 мин", PlayerCommands.label(PlayerCommand.SeekDelta(2 * 60_000L)))
        assertEquals("⏪ −2 мин", PlayerCommands.label(PlayerCommand.SeekDelta(-2 * 60_000L)))
        assertEquals(true, PlayerMessages.accepted(ControlBody(ok = true)))
        assertEquals(false, PlayerMessages.denied(seek).contains("+"))
        assertEquals(18_000, PlayerControl.readTimeoutMs("action=seek&delta_ms=120000"))
        assertEquals(18_000, PlayerControl.readTimeoutMs("action=seek&to_ms=0"))
        assertEquals(5_000, PlayerControl.readTimeoutMs("action=status"))
        assertEquals(5_000, PlayerControl.readTimeoutMs("action=media&cmd=pause"))
        assertEquals(5_000, PlayerControl.readTimeoutMs("action=volume&dir=up&steps=1"))
        assertEquals(4_000, PlayerControl.CONNECT_MS)
    }

    @Test
    fun aClosedVideoReopensOnlyWhileItIsRecent() {
        val saved = 1_000L
        assertEquals(true, PlayerResume.shouldReopen("none", saved, saved + 29 * 60_000L))
        assertEquals(true, PlayerResume.shouldReopen("stopped", saved, saved + 1_000L))
        assertEquals(false, PlayerResume.shouldReopen("paused", saved, saved + 1_000L))
        assertEquals(false, PlayerResume.shouldReopen("playing", saved, saved + 1_000L))
        assertEquals(false, PlayerResume.shouldReopen("none", saved, saved + PlayerResume.WINDOW_MS))
        assertEquals("https://youtu.be/abc?t=90", PlayerResume.withTime("https://youtu.be/abc", 90_000L))
        assertEquals("https://youtu.be/abc?v=1&t=90", PlayerResume.withTime("https://youtu.be/abc?v=1", 90_000L))
        assertEquals("https://youtu.be/abc?v=1&t=12", PlayerResume.withTime("https://youtu.be/abc?v=1&t=3", 12_000L))
        assertEquals("action=media&cmd=stop", PlayerQueries.of(PlayerCommand.Close))
        assertEquals("action=media&cmd=pause", PlayerQueries.of(PlayerCommand.Pause))
    }

    @Test
    fun aCappedSeekShowsTheActualDistance() {
        val body = ControlBodies.parse(
            """{"ok":true,"capped":true,"actual_delta_ms":1020000,"requested_delta_ms":3600000}""",
        )
        assertEquals(true, body?.ok)
        assertEquals(true, body?.capped)
        assertEquals(1_020_000L, body?.actualDeltaMs)
        assertEquals(3_600_000L, body?.requestedDeltaMs)
        assertEquals(
            "⏩ +17 мин (лимит)",
            PlayerMessages.success(PlayerCommand.SeekDelta(3_600_000L), body!!),
        )
        assertEquals(
            "⏪ −17 мин (лимит)",
            PlayerMessages.success(
                PlayerCommand.SeekDelta(-3_600_000L),
                body.copy(actualDeltaMs = -1_020_000L),
            ),
        )
        assertEquals(
            "⏩ +1 ч",
            PlayerMessages.success(PlayerCommand.SeekDelta(3_600_000L), ControlBody(ok = true)),
        )
    }

    @Test
    fun confirmationLabels() {
        assertEquals("⏸ Пауза", PlayerCommands.label(PlayerCommand.Pause))
        assertEquals("▶ Продолжаю", PlayerCommands.label(PlayerCommand.Resume))
        assertEquals("⏩ +5 мин", PlayerCommands.label(PlayerCommand.SeekDelta(5 * 60_000L)))
        assertEquals("⏪ −30 с", PlayerCommands.label(PlayerCommand.SeekDelta(-30_000L)))
        assertEquals("⏭ Следующая серия", PlayerCommands.label(PlayerCommand.Next))
        assertEquals("🔊 Громче", PlayerCommands.label(PlayerCommand.Volume("up", 1)))
    }

    @Test
    fun statusClock() {
        assertEquals("Осталось 42 мин", PlayerClock.remaining(18 * 60_000L, 60 * 60_000L))
        assertEquals("Идёт 12 мин", PlayerClock.elapsed(12 * 60_000L))
        assertEquals("1:20:00", PlayerClock.clock((1 * 3_600 + 20 * 60) * 1_000L))
    }

    @Test
    fun helperQueries() {
        assertEquals("action=media&cmd=pause", PlayerQueries.of(PlayerCommand.Pause))
        assertEquals("action=media&cmd=play-pause", PlayerQueries.of(PlayerCommand.PlayPause))
        assertEquals("action=seek&delta_ms=-30000", PlayerQueries.of(PlayerCommand.SeekDelta(-30_000L)))
        assertEquals("action=seek&to_ms=0", PlayerQueries.of(PlayerCommand.SeekTo(0)))
        assertEquals("action=status", PlayerQueries.of(PlayerCommand.Remaining))
        assertEquals("action=volume&dir=up&steps=1", PlayerQueries.of(PlayerCommand.Volume("up", 1)))
        assertEquals("action=subtitles&on=0", PlayerQueries.of(PlayerCommand.Subtitles(false)))
    }

    @Test
    fun helperJson() {
        val body = ControlBodies.parse(
            """{"ok":true,"method":"session","package":"org.smarttube.stable","position_ms":1000,"duration_ms":90000,"state":"playing","title":"Серия"}""",
        )
        assertEquals(true, body?.ok)
        assertEquals("session", body?.method)
        assertEquals("org.smarttube.stable", body?.packageName)
        assertEquals(1000L, body?.positionMs)
        assertEquals(90_000L, body?.durationMs)
        assertEquals("playing", body?.state)
        val denied = ControlBodies.parse("""{"ok":false,"reason":"unsupported"}""")
        assertEquals(false, denied?.ok)
        assertEquals("unsupported", denied?.reason)
    }

    @Test
    fun openChatPhrase() {
        assertEquals(true, ChatPhrases.isOpenChat("открой чат"))
        assertEquals(false, ChatPhrases.isOpenChat("открой лампу"))
    }

    @Test
    fun botSettingsAndHelpStayOnTheDevice() {
        val settings = listOf(
            "открой настройки бота",
            "настройки бота",
            "открой настройки voicebot",
            "открой настройки войсбота",
            "настройки voicebot",
            "настройки войсбота",
            "перейди в настройки бота",
            "Открой настройки VoiceBot",
        )
        val help = listOf(
            "открой справку",
            "покажи справку",
            "справка",
            "справка по командам",
            "открой справку по командам",
            "покажи команды",
            "какие есть команды",
            "Какие есть команды?",
            "голосовые команды",
            "помощь",
        )
        settings.forEach { phrase ->
            assertEquals(phrase, ScreenCommand.Settings, ScreenPhrases.parse(phrase))
        }
        help.forEach { phrase ->
            assertEquals(phrase, ScreenCommand.Help, ScreenPhrases.parse(phrase))
        }
        assertNull(ScreenPhrases.parse("открой настройки"))
        assertNull(ScreenPhrases.parse("перейди в настройки"))
        assertNull(ScreenPhrases.parse("Открой настройки"))
        assertNull(ScreenPhrases.parse("Перейди в настройки"))
        assertNull(ScreenPhrases.parse("открой лампу"))
        assertNull(ScreenPhrases.parse("включи ютуб"))
    }
}
