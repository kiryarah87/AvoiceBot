package dev.voicebot.tv.library

import dev.voicebot.tv.player.PlayerCommand
import dev.voicebot.tv.player.PlayerCommands
import dev.voicebot.tv.power.PowerCommands
import dev.voicebot.tv.protocol.Protocol
import dev.voicebot.tv.protocol.ClientMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MoodPhraseTest {
    @Test
    fun moodExamplesGoToTheBridge() {
        val phrases = listOf(
            "что-нибудь лёгкое на полтора часа",
            "посоветуй комедию на вечер",
            "хочу что-то как Интерстеллар, только посвежее",
            "что посмотреть с женой, чтобы не скучно",
            "мрачный триллер на вечер",
            "подбери мультфильм для всей семьи",
        )
        phrases.forEach { phrase ->
            assertTrue(phrase, MoodPhrases.isMood(phrase))
            assertNull(phrase, LibraryCommands.parse(phrase))
            assertNull(phrase, PlayerCommands.parse(phrase))
            assertNull(phrase, PowerCommands.parse(phrase))
        }
    }

    @Test
    fun bareWhatToWatchStaysTheList() {
        assertFalse(MoodPhrases.isMood("что посмотреть"))
        assertTrue(LibraryCommands.parse("что посмотреть") is LibraryCommand.Show)
        assertFalse(MoodPhrases.isMood("что посмотреть из списка"))
        assertTrue(LibraryCommands.parse("что посмотреть из списка") is LibraryCommand.Pick)
        assertFalse(MoodPhrases.isMood("что посмотреть сегодня"))
        assertFalse(MoodPhrases.isMood("посоветуй что посмотреть"))
        assertTrue(LibraryCommands.parse("хочу посмотреть Дюну") is LibraryCommand.Add)
        assertFalse(MoodPhrases.isMood("хочу посмотреть Дюну"))
    }

    @Test
    fun playAndResumeStaySplit() {
        assertEquals(LibraryCommand.ResumeLatest, LibraryCommands.parse("продолжи"))
        assertTrue(PlayerCommands.parse("продолжи") is PlayerCommand.Resume)
        assertTrue(PlayerCommands.parse("играй") is PlayerCommand.Resume)
        assertTrue(LibraryCommands.parse("продолжи фильм") is LibraryCommand.ResumeLatest)
        assertFalse(MoodPhrases.isMood("продолжи"))
        assertFalse(MoodPhrases.isMood("продолжи фильм"))
        assertFalse(MoodPhrases.isMood("включи ютуб"))
        assertNull(PowerCommands.parse("включи ютуб"))
    }

    @Test
    fun contextUsesTheListAndTheLastHundredFinished() {
        val finished = (1..3).map { index ->
            HistoryEntry(
                id = "h$index",
                title = "Фильм $index",
                tmdbId = index.toString(),
                kind = KIND_FILM,
                finished = true,
                lastSeen = index.toLong(),
            )
        }
        val series = HistoryEntry(
            id = "s",
            title = "Ведьмак",
            tmdbId = "1399",
            kind = KIND_SERIES,
            finished = true,
            lastSeen = 50,
        )
        val list = listOf(
            WatchItem(id = "w", title = "Дюна", tmdbId = "438631", kind = KIND_FILM),
            WatchItem(id = "t", title = "Сериал", tmdbId = "not-a-number", kind = KIND_SERIES),
        )
        val context = LibraryContext.build(list, finished + series)
        assertEquals("tv", context.watched.first().kind)
        assertEquals(1399L, context.watched.first().tmdbId)
        assertEquals(4, context.watched.size)
        assertEquals(2, context.watchlist.size)
        assertNull(context.watchlist[1].tmdbId)
        assertEquals("tv", context.watchlist[1].kind)
        assertEquals("Ведьмак", context.recentTitles.first())
        val json = Protocol.encodeClient(
            ClientMessage("id", "подбери", "ru-RU", 1L, context),
        )
        assertTrue(json.contains("\"recent_titles\""))
        assertTrue(json.contains("\"tmdb_id\":1399"))
        assertTrue(json.contains("\"kind\":\"tv\""))
        val plain = Protocol.encodeClient(ClientMessage("id", "привет", "ru-RU", 1L))
        assertFalse(plain.contains("context"))
        assertEquals("подбери", Protocol.parseClient(json).text)
        assertEquals("привет", Protocol.parseClient(plain).text)
    }
}
