package dev.voicebot.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlayerCommandTest {
    @Test
    fun phrases() {
        val cases = listOf(
            "пауза" to PlayerCommand.Pause,
            "стоп" to PlayerCommand.Stop,
            "останови" to PlayerCommand.Stop,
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
            "останови фильм" to PlayerCommand.Stop,
        )
        assertEquals(39, cases.size)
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
}
