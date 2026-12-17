package dev.voicebot.tv.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryRulesTest {
    @Test
    fun duneAccusativeBecomesNominative() {
        assertEquals("дюна", LibraryRules.normalizeTitle("Дюну"))
        assertEquals("дюна", LibraryRules.normalizeTitle("Дюна"))
    }

    @Test
    fun shortClipsAreDroppedAndLongYoutubeStays() {
        assertFalse(LibraryRules.acceptDuration(4 * 60_000L, youtube = false))
        assertTrue(LibraryRules.acceptDuration(5 * 60_000L, youtube = false))
        assertFalse(LibraryRules.acceptDuration(10 * 60_000L, youtube = true))
        assertTrue(LibraryRules.acceptDuration(11 * 60_000L, youtube = true))
        assertTrue(LibraryRules.acceptDuration(0L, youtube = false))
    }

    @Test
    fun finishedNearTheEndOrWithLittleLeft() {
        assertTrue(LibraryRules.isFinished(92 * 60_000L, 100 * 60_000L))
        assertTrue(LibraryRules.isFinished(58 * 60_000L, 60 * 60_000L))
        assertFalse(LibraryRules.isFinished(10 * 60_000L, 60 * 60_000L))
    }

    @Test
    fun seekSkipsAClosePointAndALongRewind() {
        val saved = (1 * 3600 + 12 * 60 + 30) * 1000L
        assertEquals(saved - 10_000L, LibraryRules.seekTo(saved, 0L))
        assertNull(LibraryRules.seekTo(saved, saved - 20_000L))
        assertNull(LibraryRules.seekTo(saved, saved + 8 * 60_000L))
    }

    @Test
    fun oneRecentUnfinishedItemResumesDirectly() {
        val now = 10_000_000L
        val dune = entry("Дюна", now - 3_600_000L)
        val choice = LibraryRules.resumeChoice(listOf(dune), now, null)
        assertEquals(ResumeChoice.One(dune), choice)
    }

    @Test
    fun severalRecentItemsOpenTheRow() {
        val now = 10_000_000L
        val entries = listOf(
            entry("Дюна", now - 60_000L),
            entry("Ведьмак", now - 120_000L),
        )
        val choice = LibraryRules.resumeChoice(entries, now, null)
        assertTrue(choice is ResumeChoice.Many)
    }

    @Test
    fun resumeTitlePicksThatFilm() {
        val now = 10_000_000L
        val dune = entry("Дюна", now - 60_000L)
        val other = entry("Ведьмак", now - 30_000L)
        val choice = LibraryRules.resumeChoice(listOf(other, dune), now, "Дюну")
        assertEquals(ResumeChoice.One(dune), choice)
    }

    @Test
    fun seriesKeepsTheLaterEpisodeTitle() {
        val stored = "Игра престолов"
        val episode = "Игра престолов 2 сезон 3 серия"
        assertEquals(episode, LibraryRules.mergedTitle(stored, episode))
    }

    @Test
    fun sameTitleDifferentYearsIsTheNewerOne() {
        val cards = listOf(
            PickCard("Дюна", "1984", 0),
            PickCard("Дюна", "2021", 1),
        )
        assertEquals(PickDecision.One(1), LibraryRules.decide("Дюну", cards))
    }

    @Test
    fun differentHitsStayAmbiguous() {
        val cards = listOf(
            PickCard("Дюна", "2021", 0),
            PickCard("Дюна: Часть вторая", "2024", 1),
        )
        val decision = LibraryRules.decide("Дюна", cards)
        assertTrue(decision is PickDecision.Several)
    }

    @Test
    fun searchPhraseIsNotATitleHitWhenNothingMatches() {
        val cards = listOf(PickCard("Список Шиндлера", "1993", 0))
        assertEquals(PickDecision.None, LibraryRules.decide("чай", cards))
    }

    @Test
    fun duplicateNeedsTheSameYearWhenBothAreKnown() {
        val item = WatchItem(id = "1", title = "Дюна", year = 1984)
        assertTrue(LibraryRules.isDuplicate(item, "Дюну", null))
        assertFalse(LibraryRules.isDuplicate(item, "Дюну", 2021))
    }

    @Test
    fun codecRoundTrip() {
        val snapshot = LibrarySnapshot(
            items = listOf(WatchItem(id = "a", title = "Дюна", year = 2021, addedAt = 5L)),
            history = listOf(HistoryEntry(id = "h", title = "Дюна", positionMs = 1000L, lastSeen = 9L)),
            badges = listOf(BadgeNote("дюна", 9L, listOf("Lampa"))),
        )
        val again = LibraryCodec.decode(LibraryCodec.encode(snapshot))
        assertEquals(snapshot, again)
    }

    @Test
    fun playbackMarksTheWatchlistWhenAlmostDone() {
        val item = WatchItem(id = "1", title = "Дюна", year = 2021)
        val update = LibraryBook.notePlayback(
            history = emptyList(),
            items = listOf(item),
            sample = PlaySample("app.lampa", "Дюна", 58 * 60_000L, 60 * 60_000L),
            now = 50L,
            id = { "h" },
        )
        assertTrue(update.markedWatched)
        assertTrue(update.items.single().watched)
        assertTrue(update.history.single().finished)
    }

    private fun entry(title: String, seen: Long): HistoryEntry {
        return HistoryEntry(id = title, title = title, lastSeen = seen, positionMs = 60_000L, durationMs = 3_600_000L)
    }
}
