package dev.voicebot.tv.library

import dev.voicebot.tv.player.PlayerCommand
import dev.voicebot.tv.player.PlayerCommands
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryCommandTest {
    @Test
    fun watchPhrases() {
        val cases = listOf(
            "добавь Дюну в список" to LibraryCommand.Add("дюну"),
            "добавь Дюну в вишлист" to LibraryCommand.Add("дюну"),
            "добавь Дюну в «что посмотреть»" to LibraryCommand.Add("дюну"),
            "добавь фильм Дюна в мой список" to LibraryCommand.Add("дюна"),
            "запомни фильм Дюна" to LibraryCommand.Add("дюна"),
            "запомни сериал Ведьмак" to LibraryCommand.Add("ведьмак"),
            "хочу посмотреть Дюну" to LibraryCommand.Add("дюну"),
            "отложи Дюну на потом" to LibraryCommand.Add("дюну"),
            "добавь Интерстеллар в список что посмотреть" to LibraryCommand.Add("интерстеллар"),
            "добавь это" to LibraryCommand.AddCurrent,
            "добавь это в список" to LibraryCommand.AddCurrent,
            "запомни это" to LibraryCommand.AddCurrent,
            "отложи это" to LibraryCommand.AddCurrent,
            "отложи это на потом" to LibraryCommand.AddCurrent,
            "добавь их в список" to LibraryCommand.AddCurrent,
            "добавь его в список" to LibraryCommand.AddCurrent,
            "добавь её в вишлист" to LibraryCommand.AddCurrent,
            "запомни эти" to LibraryCommand.AddCurrent,
            "добавь их звёздный час в список" to LibraryCommand.Add("их звездный час"),
            "что посмотреть" to LibraryCommand.Show,
            "покажи список" to LibraryCommand.Show,
            "покажи мой список" to LibraryCommand.Show,
            "покажи вишлист" to LibraryCommand.Show,
            "покажи мой вишлист" to LibraryCommand.Show,
            "что у меня в списке" to LibraryCommand.Show,
            "убери Дюну из списка" to LibraryCommand.Remove("дюну"),
            "удали Дюну из списка" to LibraryCommand.Remove("дюну"),
            "удали Дюну из вишлиста" to LibraryCommand.Remove("дюну"),
            "очисти список" to LibraryCommand.Clear,
            "очистить вишлист" to LibraryCommand.Clear,
            "отметь Дюну просмотренной" to LibraryCommand.Watched("дюну"),
            "отметь Дюну просмотренным" to LibraryCommand.Watched("дюну"),
            "я посмотрел Дюну" to LibraryCommand.Watched("дюну"),
            "что посмотреть из списка сегодня" to LibraryCommand.Pick,
            "выбери что-нибудь из списка" to LibraryCommand.Pick,
            "выбери что нибудь из списка" to LibraryCommand.Pick,
        )
        assertTrue(cases.size >= 25)
        val missed = cases.mapNotNull { (phrase, expected) ->
            val got = LibraryCommands.parse(phrase)
            if (got == expected) null else "$phrase expected=$expected got=$got"
        }
        assertEquals(emptyList<String>(), missed)
    }

    @Test
    fun historyPhrases() {
        val cases = listOf(
            "что я смотрел на этой неделе" to LibraryCommand.HistoryWeek,
            "покажи историю" to LibraryCommand.HistoryWeek,
            "удали из истории Дюну" to LibraryCommand.HistoryRemove("дюну"),
            "убери Дюну из истории" to LibraryCommand.HistoryRemove("дюну"),
            "очисти историю" to LibraryCommand.ClearHistory,
        )
        assertTrue(cases.size >= 5)
        val missed = cases.mapNotNull { (phrase, expected) ->
            val got = LibraryCommands.parse(phrase)
            if (got == expected) null else "$phrase expected=$expected got=$got"
        }
        assertEquals(emptyList<String>(), missed)
    }

    @Test
    fun wishlistHearingVariants() {
        assertEquals(
            LibraryCommand.Add("книга эллая"),
            LibraryCommands.parse("Добавь фильм Книга эллая виш-лист"),
        )
        assertEquals(
            LibraryCommand.Add("книгу илая"),
            LibraryCommands.parse("добавь в вишлист Книгу Илая"),
        )
        assertEquals(
            LibraryCommand.Add("книгу илая"),
            LibraryCommands.parse("добавь в список Книгу Илая"),
        )
        assertEquals(LibraryCommand.Show, LibraryCommands.parse("какое у меня сейчас вишнист"))
        assertEquals(LibraryCommand.Remove("книгу илая"), LibraryCommands.parse("убери из списка Книгу Илая"))
        assertEquals(LibraryCommand.Remove("книгу илая"), LibraryCommands.parse("удали из вишлиста Книгу Илая"))
        assertEquals(
            LibraryCommand.Remove("книгу илая"),
            LibraryCommands.parse("удали фильм Книгу Илая", listOf("Книга Илая")),
        )
        assertNull(LibraryCommands.parse("удали фильм Матрица"))
        assertEquals(LibraryCommand.Remove("дюну"), LibraryCommands.parse("убери дюну из виш листа"))
        assertEquals(LibraryCommand.Add("дюну"), LibraryCommands.parse("добавь Дюну в wish list"))
        assertEquals(LibraryCommand.Add("дюну"), LibraryCommands.parse("добавь Дюну в wishlist"))
        assertEquals(LibraryCommand.Show, LibraryCommands.parse("какой у меня вишлис"))
        assertEquals("добавь дюну в вишлист", LibraryCommands.normalize("добавь Дюну в виш-лист"))
        assertEquals("какое у меня сейчас вишлист", LibraryCommands.normalize("какое у меня сейчас вишнист"))
    }

    @Test
    fun aBrokenListPhraseStaysOnTheDevice() {
        assertNull(LibraryCommands.parse("добавь в вишлист"))
        assertTrue(LibraryCommands.unparsedList("добавь в вишлист"))
        assertTrue(LibraryCommands.unparsedList("покажи мой любимый вишлист"))
        assertFalse(LibraryCommands.unparsedList("Добавь фильм Книга эллая виш-лист"))
        assertFalse(LibraryCommands.unparsedList("что посмотреть с женой, чтобы не скучно"))
        assertFalse(LibraryCommands.unparsedList("найди фильм Список Шиндлера"))
        assertFalse(LibraryCommands.unparsedList("открой лампу"))
    }

    @Test
    fun searchAndBarePlayAreNotLibrary() {
        assertNull(LibraryCommands.parse("найди фильм Список Шиндлера"))
        assertNull(LibraryCommands.parse("найди Дюну"))
        assertNull(LibraryCommands.parse("открой лампу"))
        assertNull(LibraryCommands.parse("поставь чайник"))
        assertNull(LibraryCommands.parse("включи ютуб"))
        assertNull(LibraryCommands.parse("открой ютуб"))
        assertNull(LibraryCommands.parse("продолжи"))
        assertNull(LibraryCommands.parse("продолжить"))
        assertNull(LibraryCommands.parse("играй"))
        assertNull(LibraryCommands.parse("играй дальше"))
        assertNull(LibraryCommands.parse("играть дальше"))
        assertEquals(PlayerCommand.Resume, PlayerCommands.parse("продолжи"))
        assertEquals(PlayerCommand.Resume, PlayerCommands.parse("продолжить"))
        assertEquals(PlayerCommand.Resume, PlayerCommands.parse("играй"))
        assertNull(PlayerCommands.parse("продолжи фильм"))
        assertNull(PlayerCommands.parse("продолжить фильм"))
    }

    @Test
    fun resumePhrasesGoToTheBridge() {
        val phrases = listOf(
            "продолжить фильм",
            "продолжи фильм",
            "продолжить видео на ютуб",
            "досмотри голодные игры",
            "продолжи последний фильм",
            "продолжи последний сериал",
            "продолжи последнее кино",
            "продолжи смотреть последний фильм",
            "досмотри последний фильм",
            "включи последний фильм",
            "включи последний сериал",
            "продолжи сериал",
            "продолжи смотреть фильм",
            "досмотри фильм",
            "досмотри сериал",
            "продолжи последний ролик в ютуб",
            "продолжи последний ролик в ютубе",
            "продолжи последний ролик на ютубе",
            "продолжи последнее видео в ютубе",
            "продолжи последнее видео на ютубе",
            "продолжи последний ролик",
            "продолжи последнее видео",
            "досмотри последний ролик на ютубе",
            "включи последний ролик в ютубе",
            "включи последнее видео на ютубе",
            "продолжи ютуб",
            "продолжи смотреть ютуб",
            "продолжи ролик",
            "продолжи смотреть ролик",
            "досмотри ролик",
            "Продолжи последнее",
            "продолжи фильм Дюна",
            "продолжи Дюну",
            "продолжи смотреть",
            "что я смотрел",
            "играть дальше",
            "resume",
            "играй фильм",
        )
        phrases.forEach { phrase ->
            assertNull(phrase, LibraryCommands.parse(phrase))
            assertNull(phrase, PlayerCommands.parse(phrase))
            assertFalse(phrase, PlayerCommands.blocksBridge(phrase))
        }
        assertNull(LibraryCommands.parse("Включи ютуб"))
        assertNull(LibraryCommands.parse("Открой ютуб"))
        assertEquals(PlayerCommand.Pause, PlayerCommands.parse("останови фильм"))
    }
}
