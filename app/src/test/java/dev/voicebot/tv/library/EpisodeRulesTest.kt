package dev.voicebot.tv.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EpisodeRulesTest {
    @Test
    fun episodePhrasesOpenTheBoard() {
        assertTrue(EpisodeCommands.parse("есть новые серии?"))
        assertTrue(EpisodeCommands.parse("что нового вышло"))
        assertTrue(EpisodeCommands.parse("что нового вышло из моего списка"))
        assertTrue(EpisodeCommands.parse("новые серии"))
        assertTrue(EpisodeCommands.parse("вышли новые серии"))
        assertTrue(EpisodeCommands.parse("что нового из списка"))
        assertTrue(EpisodeCommands.parse("есть новые серии в списке"))
        assertTrue(EpisodeCommands.parse("что нового"))
        assertFalse(EpisodeCommands.parse("что посмотреть"))
        assertFalse(EpisodeCommands.parse("что посмотреть с женой, чтобы не скучно"))
    }

    @Test
    fun firstSightIsABaseline() {
        val merged = EpisodeRules.merge(listOf(series()), emptyList(), listOf(remote(2, 5, "2026-12-15")), TODAY)
        assertNull(merged.items.single().freshEpisode)
        assertEquals(5, merged.items.single().lastKnown?.episode)
        assertTrue(merged.notices.isEmpty())
    }

    @Test
    fun aNewerAiredEpisodeIsNew() {
        val stored = series().copy(lastKnown = EpisodeMark(2, 5, "2026-12-01"))
        val merged = EpisodeRules.merge(
            listOf(stored),
            emptyList(),
            listOf(remote(3, 4, "2026-12-15", "Ведьмак")),
            TODAY,
        )
        val fresh = merged.items.single().freshEpisode
        assertEquals(3, fresh?.season)
        assertEquals(4, fresh?.episode)
        assertEquals("Ведьмак", merged.notices.single().title)
        assertEquals(
            "🆕 «Ведьмак» — вышла 4 серия 3 сезона · есть в Zona",
            EpisodeRules.text("Ведьмак", fresh!!, "Zona"),
        )
    }

    @Test
    fun aFutureAirDateDoesNotAdvanceOrNotify() {
        val stored = series().copy(lastKnown = EpisodeMark(2, 5, "2026-12-01"))
        val merged = EpisodeRules.merge(
            listOf(stored),
            emptyList(),
            listOf(remote(2, 6, "2026-12-20")),
            TODAY,
        )
        assertEquals(5, merged.items.single().lastKnown?.episode)
        assertNull(merged.items.single().freshEpisode)
        assertTrue(merged.notices.isEmpty())
    }

    @Test
    fun theSameEpisodeIsQuiet() {
        val mark = EpisodeMark(2, 5, "2026-12-01")
        val merged = EpisodeRules.merge(listOf(series().copy(lastKnown = mark)), emptyList(), listOf(remote(2, 5, "2026-12-01")), TODAY)
        assertNull(merged.items.single().freshEpisode)
        assertTrue(merged.notices.isEmpty())
    }

    @Test
    fun missingAirDateIsNotNew() {
        val stored = series().copy(lastKnown = EpisodeMark(1, 1, "2026-01-01"))
        val merged = EpisodeRules.merge(listOf(stored), emptyList(), listOf(remote(1, 2, null)), TODAY)
        assertEquals(1, merged.items.single().lastKnown?.episode)
        assertTrue(merged.notices.isEmpty())
    }

    @Test
    fun idsCoverTheListAndRecentUnfinishedHistory() {
        val now = 1_700_000_000_000L
        val film = WatchItem(id = "f", title = "Фильм", kind = KIND_FILM, tmdbId = "1")
        val show = WatchItem(id = "s", title = "Сериал", kind = KIND_SERIES, tmdbId = "1399")
        val recent = history("h1", "94997", finished = true, lastSeen = now - 1_000L)
        val old = history("h2", "10", finished = true, lastSeen = now - EpisodeRules.RECENT_MS - 1)
        val unfinished = history("h3", "11", finished = false, lastSeen = now - EpisodeRules.RECENT_MS - 5)
        val ids = EpisodeRules.ids(listOf(film, show), listOf(recent, old, unfinished), now)
        assertEquals(listOf("1399", "94997", "11"), ids)
    }

    @Test
    fun statusJsonRoundTripFields() {
        val parsed = TvStatus.parse(
            """
            {"items":[{"tmdb_id":1399,"name":"Ведьмак","status":"Returning Series",
            "last_episode":{"season":3,"episode":4,"air_date":"2026-12-15","name":"Финал"},
            "next_episode":null}]}
            """.trimIndent(),
        )
        val item = parsed.single()
        assertEquals("1399", item.tmdbId)
        assertEquals("Returning Series", item.status)
        assertEquals(4, item.lastEpisode?.episode)
        assertEquals("2026-12-15", item.lastEpisode?.airDate)
        assertNull(item.nextEpisode)
    }

    @Test
    fun codecKeepsTheEpisodeAndIgnoresAnOldFile() {
        val mark = EpisodeMark(3, 4, "2026-12-15", "Финал")
        val snapshot = LibrarySnapshot(
            items = listOf(series().copy(lastKnown = mark, freshEpisode = mark, freshWhere = "Zona")),
        )
        val again = LibraryCodec.decode(LibraryCodec.encode(snapshot))
        assertEquals(snapshot, again)
        val old = LibraryCodec.decode("""{"v":1,"items":[{"id":"w","title":"Ведьмак"}],"history":[]}""")
        assertNull(old.items.single().lastKnown)
        assertFalse(old.items.single().freshAnnounced)
    }

    @Test
    fun theLatestUnannouncedEpisodeIsNext() {
        val older = series().copy(
            id = "a",
            freshEpisode = EpisodeMark(3, 1, "2026-12-01"),
            freshAnnounced = false,
        )
        val newer = series().copy(
            id = "b",
            title = "Другой",
            tmdbId = "2",
            freshEpisode = EpisodeMark(1, 4, "2026-12-15"),
            freshAnnounced = false,
        )
        val next = EpisodeRules.nextPending(listOf(older, newer), emptyList())
        assertEquals("b", next?.id)
    }

    private fun series(): WatchItem {
        return WatchItem(id = "w", title = "Ведьмак", kind = KIND_SERIES, tmdbId = "1399")
    }

    private fun remote(season: Int, episode: Int, airDate: String?, name: String? = null): TvStatusItem {
        return TvStatusItem(
            tmdbId = "1399",
            name = name,
            status = "Returning Series",
            lastEpisode = EpisodeMark(season, episode, airDate),
            nextEpisode = null,
        )
    }

    private fun history(id: String, tmdb: String, finished: Boolean, lastSeen: Long): HistoryEntry {
        return HistoryEntry(
            id = id,
            title = id,
            tmdbId = tmdb,
            kind = KIND_SERIES,
            finished = finished,
            lastSeen = lastSeen,
        )
    }

    private companion object {
        const val TODAY = "2026-12-17"
    }
}
