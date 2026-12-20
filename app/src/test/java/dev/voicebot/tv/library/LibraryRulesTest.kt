package dev.voicebot.tv.library

import dev.voicebot.tv.open.OpenPlanner
import dev.voicebot.tv.player.ControlBodies
import dev.voicebot.tv.player.PlayerControl
import dev.voicebot.tv.protocol.ResultCard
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
        assertEquals("книга илая", LibraryRules.normalizeTitle("Книгу Илая"))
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

    @Test
    fun aStaleOkTitleUpdatesTheOpenedFilm() {
        val film = HistoryEntry(
            id = "h",
            title = "Интерстеллар",
            packageName = "org.smarttube.stable",
            positionMs = 1_000L,
            durationMs = 5_000_000L,
            lastSeen = 10L,
        )
        val update = LibraryBook.notePlayback(
            history = listOf(film),
            items = emptyList(),
            sample = PlaySample("org.smarttube.stable", "OK", 5_000L, 5_000_000L),
            now = 20L,
            id = { "new" },
        )
        assertEquals(1, update.history.size)
        assertEquals("Интерстеллар", update.history.single().title)
        assertEquals(5_000L, update.history.single().positionMs)
        val empty = LibraryBook.notePlayback(
            history = emptyList(),
            items = emptyList(),
            sample = PlaySample("org.smarttube.stable", "OK", 5_000L, 5_000_000L),
            now = 20L,
            id = { "new" },
        )
        assertTrue(empty.history.isEmpty())
        val short = LibraryBook.notePlayback(
            history = emptyList(),
            items = emptyList(),
            sample = PlaySample("org.smarttube.stable", "Hi", 5_000L, 5_000_000L),
            now = 20L,
            id = { "new" },
        )
        assertTrue(short.history.isEmpty())
        val kept = LibraryBook.notePlayback(
            history = listOf(film),
            items = emptyList(),
            sample = PlaySample("org.smarttube.stable", "OK", 1_000L, 1_000L),
            now = 30L,
            id = { "new" },
        )
        assertEquals(listOf(film), kept.history)
    }

    @Test
    fun kindFilterSkipsTotalCommanderAndLatestOnlyDoesNotOpenAPicker() {
        val now = 20_000_000L
        val oldFilm = entry("Дюна", now - 90_000L, KIND_FILM, "mobi.zona")
        val newFilm = entry("Ведьмак", now - 30_000L, KIND_FILM, "top.rootu.lampa")
        val youtube = entry("Кот", now - 10_000L, KIND_YOUTUBE, "org.smarttube.stable")
        val commander = entry("Рокки", now - 1_000L, KIND_FILM, "com.ghisler.android.TotalCommander")
        val entries = listOf(commander, youtube, newFilm, oldFilm)
        assertEquals(
            ResumeChoice.One(newFilm),
            LibraryRules.resumeChoice(entries, now, null, KIND_FILM, true),
        )
        val films = LibraryRules.resumeChoice(entries, now, null, KIND_FILM, false)
        assertTrue(films is ResumeChoice.Many)
        assertEquals(listOf(newFilm, oldFilm), (films as ResumeChoice.Many).entries)
        assertEquals(
            ResumeChoice.One(youtube),
            LibraryRules.resumeChoice(entries, now, null, KIND_YOUTUBE, true),
        )
        val clips = LibraryRules.resumeChoice(entries, now, null, KIND_YOUTUBE, false)
        assertEquals(ResumeChoice.One(youtube), clips)
        assertEquals(ResumeChoice.None, LibraryRules.resumeChoice(listOf(commander), now, null, KIND_FILM, true))
        assertTrue(LibraryRules.isUtilityPackage("com.ghisler.android.TotalCommander"))
        assertFalse(LibraryRules.isUtilityPackage("org.videolan.vlc"))
    }

    @Test
    fun cleanTorrentTitleDropsTrackerTags() {
        assertEquals(
            "Рокки — это я",
            LibraryRules.cleanTorrentTitle("[KT] Рокки — это я (2026) / WEB-DL 2160p SDR"),
        )
        assertEquals("Фильм", LibraryRules.cleanTorrentTitle("[HD] Фильм (2020) WEBRip"))
        assertEquals("Дюна", LibraryRules.cleanTorrentTitle("Дюна"))
    }

    @Test
    fun standalonePlayersNeedALookupWhenTheyHaveNoUrl() {
        val vlc = HistoryEntry(id = "v", title = "[KT] Рокки", packageName = "org.videolan.vlc")
        assertTrue(LibraryLaunch.needsLookup(vlc))
        assertFalse(LibraryLaunch.needsLookup(vlc.copy(openUrl = "https://example/rocky")))
        assertTrue(LibraryLaunch.needsLookup(vlc.copy(openUrl = "library://resume/v")))
        assertTrue(LibraryLaunch.needsLookup(vlc.copy(packageName = "com.uapplication.uplayer")))
        assertTrue(LibraryLaunch.needsLookup(vlc.copy(packageName = "net.gtvbox.videoplayer")))
        assertTrue(LibraryLaunch.needsLookup(vlc.copy(packageName = "com.mxtech.videoplayer.ad")))
        assertTrue(LibraryLaunch.needsLookup(vlc.copy(packageName = "com.mxtech.videoplayer.pro")))
        assertTrue(LibraryLaunch.needsLookup(vlc.copy(packageName = "is.xyz.mpv")))
        assertTrue(LibraryLaunch.needsLookup(vlc.copy(packageName = "com.brouken.player")))
        assertTrue(LibraryLaunch.needsLookup(vlc.copy(packageName = "com.nova.videoplayer")))
        assertFalse(
            LibraryLaunch.needsLookup(
                HistoryEntry(id = "s", title = "Кот", packageName = "org.smarttube.stable", kind = KIND_YOUTUBE),
            ),
        )
        val search = smartTubeSearch("Рокки")
        assertTrue(LibraryLaunch.needsLookup(vlc.copy(openUrl = search)))
        assertFalse(
            LibraryLaunch.needsLookup(
                HistoryEntry(
                    id = "s",
                    title = "Кот",
                    packageName = "org.smarttube.stable",
                    kind = KIND_YOUTUBE,
                    openUrl = search,
                ),
            ),
        )
    }

    @Test
    fun searchIntentsAreNotPlayableUrls() {
        val search = smartTubeSearch("Серебряный век")
        assertTrue(LibraryRules.isSearchIntent(search))
        assertTrue(LibraryRules.isSearchIntent(search.uppercase()))
        assertNull(LibraryRules.playableUrl(search))
        assertNull(LibraryRules.playableUrl("library://resume/1"))
        assertNull(LibraryRules.playableUrl("  "))
        assertEquals("https://example/film", LibraryRules.playableUrl(" https://example/film "))
        assertFalse(LibraryRules.isSearchIntent("intent:#Intent;package=com.lampa.tv;end"))
        assertEquals("dQw4w9WgXcQ", LibraryRules.youtubeWatch("dQw4w9WgXcQ")?.substringAfter("v="))
        assertNull(LibraryRules.youtubeWatch("short"))
        assertNull(LibraryRules.youtubeWatch("too-long-id!!"))
        assertEquals(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            LibraryLaunch.watchUrl("https://youtu.be/dQw4w9WgXcQ"),
        )
        assertNull(LibraryLaunch.watchUrl(search))
    }

    @Test
    fun historyDoesNotKeepASearchIntent() {
        val search = smartTubeSearch("Серебряный век")
        val saved = LibraryBook.recordOpen(
            history = emptyList(),
            media = OpenedMedia(
                title = "Серебряный век",
                packageName = "org.smarttube.stable",
                openUrl = search,
                kind = KIND_YOUTUBE,
            ),
            now = 10L,
            id = { "h" },
        )
        assertNull(saved.single().openUrl)
        val replaced = LibraryBook.recordOpen(
            history = saved,
            media = OpenedMedia(
                title = "Серебряный век",
                packageName = "org.smarttube.stable",
                openUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                kind = KIND_YOUTUBE,
            ),
            now = 20L,
            id = { "new" },
        )
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", replaced.single().openUrl)
        val kept = LibraryBook.notePlayback(
            history = listOf(replaced.single().copy(openUrl = search)),
            items = emptyList(),
            sample = PlaySample(
                packageName = "org.smarttube.stable",
                title = "Серебряный век",
                positionMs = 371_723L,
                durationMs = 3_600_000L,
                openUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            ),
            now = 30L,
            id = { "p" },
        )
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", kept.history.single().openUrl)
        val cleared = LibraryBook.notePlayback(
            history = listOf(replaced.single().copy(openUrl = search)),
            items = emptyList(),
            sample = PlaySample("org.smarttube.stable", "Серебряный век", 1_000L, 3_600_000L),
            now = 40L,
            id = { "p2" },
        )
        assertNull(cleared.history.single().openUrl)
    }

    @Test
    fun historyResolveReadsAVideoId() {
        val json = """
            {"ok":true,"video_id":"dQw4w9WgXcQ","title":"Серебряный век","position_ms":371723,"duration_ms":2400000}
        """.trimIndent()
        val hit = HistoryResolve.parse(json)
        assertEquals("dQw4w9WgXcQ", hit?.videoId)
        assertEquals("Серебряный век", hit?.title)
        assertEquals(371_723L, hit?.positionMs)
        assertEquals(2_400_000L, hit?.durationMs)
        assertNull(HistoryResolve.parse("""{"ok":false,"video_id":"dQw4w9WgXcQ"}"""))
        assertNull(HistoryResolve.parse("""{"ok":true,"video_id":"short"}"""))
        assertNull(HistoryResolve.parse("""{"ok":true}"""))
        assertNull(HistoryResolve.parse("not-json"))
        assertEquals(2_000, HistoryResolve.TIMEOUT_MS)
        var asked: String? = null
        val looked = HistoryResolve.lookup("A B/C", fetch = { url ->
            asked = url
            json
        })
        assertEquals("dQw4w9WgXcQ", looked?.videoId)
        assertEquals(
            "http://127.0.0.1:8788/history/resolve?title=A%20B%2FC",
            asked,
        )
        assertEquals(
            PlayerControl.DEFAULT_BASE + "/history/resolve?title=A%20B%2FC",
            HistoryResolve.endpoint(PlayerControl.DEFAULT_BASE, "A B/C"),
        )
        val status = ControlBodies.parse(
            """{"ok":true,"package":"org.smarttube.stable","video_id":"dQw4w9WgXcQ","state":"playing","title":"Ролик"}""",
        )
        assertEquals("dQw4w9WgXcQ", status?.videoId)
        assertEquals(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            LibraryRules.youtubeWatch(status?.videoId),
        )
    }

    @Test
    fun aResolvedWatchUrlOpensInSmartTube() {
        val url = LibraryRules.youtubeWatch("dQw4w9WgXcQ")
        val plan = OpenPlanner.plan(
            ResultCard(
                type = KIND_YOUTUBE,
                title = "Серебряный век",
                videoId = "dQw4w9WgXcQ",
                openUrl = url,
                sourcePackage = OpenPlanner.SMARTTUBE_PACKAGE,
            ),
        )!!
        assertEquals(url, plan.attempts.first().uri)
        assertEquals(OpenPlanner.SMARTTUBE_PACKAGE, plan.attempts.first().packageName)
    }

    @Test
    fun theListHintsThatALongPressOpensActions() {
        val cards = LibraryCards.watchBoard(
            listOf(WatchItem(id = "1", title = "Дюна")),
            expanded = false,
            badges = emptyMap(),
        )
        assertEquals("hint", cards.last().type)
        assertEquals("Долгое ОК — действия", cards.last().title)
    }

    @Test
    fun resumePillAlwaysSchedulesAHide() {
        val shown = ResumePill.shown("▶ Продолжаю «Дюна» с 1:00", 4)
        assertTrue(shown.hideMs > 0L)
        assertEquals(1_800L, shown.hideMs)
        assertEquals(1_800L, ResumePill.HIDE_MS)
        assertEquals(5, shown.generation)
        assertTrue(ResumePill.nextHold(playing = false, waiting = true) > 0L)
        assertTrue(ResumePill.nextHold(playing = true, waiting = false) > 0L)
        assertTrue(ResumePill.nextHold(playing = false, waiting = false) > 0L)
        assertEquals(1_800L, ResumePill.nextHold(playing = false, waiting = true))
        assertEquals(1_200L, ResumePill.nextHold(playing = true, waiting = false))
    }

    @Test
    fun aNewSmartTubeVideoDoesNotInheritAnotherTitle() {
        val old = HistoryEntry(
            id = "old",
            title = "Серебряный век",
            packageName = "org.smarttube.stable",
            openUrl = "https://www.youtube.com/watch?v=aaaaaaaaaaa",
            kind = KIND_YOUTUBE,
            positionMs = 1_000L,
            durationMs = 3_600_000L,
        )
        val mixed = LibraryBook.notePlayback(
            history = listOf(old),
            items = emptyList(),
            sample = PlaySample(
                packageName = "org.smarttube.stable",
                title = "OK",
                positionMs = 4_000L,
                durationMs = 3_600_000L,
                openUrl = "https://www.youtube.com/watch?v=-IJoYfVnz8I",
            ),
            now = 50L,
            id = { "new" },
        )
        assertEquals(1, mixed.history.size)
        assertEquals("Серебряный век", mixed.history.single().title)
        assertEquals(old.openUrl, mixed.history.single().openUrl)
        val named = LibraryBook.notePlayback(
            history = listOf(old),
            items = emptyList(),
            sample = PlaySample(
                "org.smarttube.stable",
                "Настоящий ролик",
                4_000L,
                3_600_000L,
                "https://www.youtube.com/watch?v=-IJoYfVnz8I",
            ),
            now = 60L,
            id = { "new" },
        )
        assertEquals("Настоящий ролик", named.history.first { it.id == "new" }.title)
        assertEquals("https://www.youtube.com/watch?v=-IJoYfVnz8I", named.history.first { it.id == "new" }.openUrl)
        assertEquals("Серебряный век", named.history.first { it.id == "old" }.title)
        assertEquals(old.openUrl, named.history.first { it.id == "old" }.openUrl)
        val same = LibraryBook.notePlayback(
            history = listOf(named.history.first { it.id == "new" }),
            items = emptyList(),
            sample = PlaySample(
                "org.smarttube.stable",
                "OK",
                9_000L,
                3_600_000L,
                "https://www.youtube.com/watch?v=-IJoYfVnz8I",
            ),
            now = 70L,
            id = { "other" },
        )
        assertEquals("Настоящий ролик", same.history.single().title)
        assertEquals(9_000L, same.history.single().positionMs)
        val retitled = LibraryBook.retitle(listOf(old), "old", "Настоящее имя", old.openUrl)
        assertEquals("Настоящее имя", retitled.single().title)
        assertEquals(old.openUrl, retitled.single().openUrl)
        assertEquals(listOf(old), LibraryBook.retitle(listOf(old), "old", "OK", old.openUrl))
        assertEquals("Настоящее имя", LibraryRules.playbackTitle("OK", null, "Настоящее имя"))
        assertEquals("Уже известно", LibraryRules.playbackTitle("OK", "Уже известно", "Другое"))
        assertEquals("OK", LibraryRules.playbackTitle("OK", null, "OK"))
    }

    @Test
    fun historyResolveLooksUpAVideoId() {
        var asked: String? = null
        val hit = HistoryResolve.lookupVideo("-IJoYfVnz8I") { url ->
            asked = url
            """{"ok":true,"video_id":"-IJoYfVnz8I","title":"Настоящее имя","position_ms":10,"duration_ms":20}"""
        }
        assertEquals("-IJoYfVnz8I", hit?.videoId)
        assertEquals("Настоящее имя", hit?.title)
        assertEquals("http://127.0.0.1:8788/history/resolve?video_id=-IJoYfVnz8I", asked)
        assertNull(HistoryResolve.lookupVideo("short") { """{"ok":true}""" })
        assertEquals("-IJoYfVnz8I", LibraryRules.videoIdOf("https://www.youtube.com/watch?v=-IJoYfVnz8I"))
        assertEquals("Настоящее имя", LibraryRules.realTitle(hit?.title))
        assertEquals(
            "▶ Продолжаю «Настоящее имя» с 6:11",
            LibraryRules.resumeLabel(LibraryRules.realTitle(hit?.title) ?: "OK", 371_000L),
        )
    }

    private fun entry(
        title: String,
        seen: Long,
        kind: String = KIND_FILM,
        packageName: String? = null,
    ): HistoryEntry {
        return HistoryEntry(
            id = "$title$seen$kind${packageName.orEmpty()}",
            title = title,
            lastSeen = seen,
            positionMs = 60_000L,
            durationMs = 3_600_000L,
            kind = kind,
            packageName = packageName,
        )
    }

    private fun smartTubeSearch(title: String): String {
        return "intent:#Intent;action=android.intent.action.SEARCH;" +
            "component=org.smarttube.stable/com.liskovsoft.leanbackassistant.search.SearchableActivity;" +
            "S.query=$title;end"
    }
}
