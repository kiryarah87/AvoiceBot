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
            "продолжи смотреть" to LibraryCommand.ResumeLatest,
            "что я смотрел" to LibraryCommand.ResumeLatest,
            "продолжи фильм" to LibraryCommand.ResumeLatest,
            "включи то, что смотрел вчера" to LibraryCommand.ResumeLatest,
            "включи то что я смотрел вчера" to LibraryCommand.ResumeLatest,
            "продолжи сериал" to LibraryCommand.ResumeLatest,
            "продолжи смотреть фильм" to LibraryCommand.ResumeLatest,
            "играй фильм" to LibraryCommand.ResumeLatest,
            "продолжи" to LibraryCommand.ResumeLatest,
            "продолжи просмотр" to LibraryCommand.ResumeLatest,
            "продолжить просмотр" to LibraryCommand.ResumeLatest,
            "продолжай смотреть" to LibraryCommand.ResumeLatest,
            "играть дальше" to LibraryCommand.ResumeLatest,
            "resume" to LibraryCommand.ResumeLatest,
            "продолжи смотреть Дюну" to LibraryCommand.ResumeTitle("дюну"),
            "продолжи Дюну" to LibraryCommand.ResumeTitle("дюну"),
            "продолжи фильм Дюна" to LibraryCommand.ResumeTitle("дюна"),
            "что я смотрел на этой неделе" to LibraryCommand.HistoryWeek,
            "покажи историю" to LibraryCommand.HistoryWeek,
            "удали из истории Дюну" to LibraryCommand.HistoryRemove("дюну"),
            "убери Дюну из истории" to LibraryCommand.HistoryRemove("дюну"),
            "очисти историю" to LibraryCommand.ClearHistory,
        )
        assertTrue(cases.size >= 15)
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
        assertEquals(LibraryCommand.ResumeLatest, LibraryCommands.parse("продолжи"))
        assertNull(LibraryCommands.parse("играй"))
        assertNull(LibraryCommands.parse("играй дальше"))
        assertEquals(LibraryCommand.ResumeLatest, LibraryCommands.parse("играть дальше"))
        assertEquals(PlayerCommand.Resume, PlayerCommands.parse("продолжи"))
        assertEquals(PlayerCommand.Resume, PlayerCommands.parse("играй"))
        assertEquals(PlayerCommand.Resume, PlayerCommands.parse("продолжи фильм"))
    }
}
