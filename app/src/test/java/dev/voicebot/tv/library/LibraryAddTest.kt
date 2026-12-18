package dev.voicebot.tv.library

import dev.voicebot.tv.protocol.ResultCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryAddTest {
    @Test
    fun aMisspelledFilmDoesNotSaveTheYouTubeReview() {
        val film = ResultCard(
            type = "movie",
            title = "Книга Илая",
            subtitle = "2010",
            imageUrl = "https://image.tmdb.org/t/p/w342/eli.jpg",
            openUrl = "https://www.themoviedb.org/movie/20504",
        )
        val review = ResultCard(
            type = "youtube",
            title = "Книга Илая (2010) Полный фильм Обзор",
            videoId = "abcdefghijk",
            sourcePackage = "org.smarttube.stable",
        )
        val choice = LibraryAdd.pick("книга эллая", AddWant.FILM, emptyList(), listOf(review, film))
        assertTrue(choice is AddChoice.One)
        assertEquals("Книга Илая", (choice as AddChoice.One).card.title)
        assertEquals("20504", LibraryRules.tmdbId(choice.card.openUrl, choice.card.imageUrl, choice.card.subtitle))
    }

    @Test
    fun youtubeAloneIsNotStoredUnlessTheUserAskedForAVideo() {
        val review = ResultCard(
            type = "youtube",
            title = "Книга Илая (2010) Полный фильм Обзор",
            sourcePackage = "org.smarttube.stable",
        )
        assertTrue(LibraryAdd.pick("книга эллая", AddWant.FILM, emptyList(), listOf(review)) is AddChoice.None)
        assertTrue(LibraryAdd.pick("книга эллая", AddWant.ANY, emptyList(), listOf(review)) is AddChoice.None)
        val video = LibraryAdd.pick("смешные коты", AddWant.VIDEO, emptyList(), listOf(review.copy(title = "Смешные коты")))
        assertTrue(video is AddChoice.One)
    }

    @Test
    fun aFilmAlreadyOnScreenWinsOverALaterYouTubeHit() {
        val shown = ResultCard(type = "film", title = "Книга Илая", subtitle = "2010", imageUrl = "https://image.tmdb.org/t/p/w342/eli.jpg")
        val review = ResultCard(type = "youtube", title = "Книга Илая обзор", videoId = "abcdefghijk")
        val choice = LibraryAdd.pick("книга эллая", AddWant.FILM, listOf(shown), listOf(review))
        assertEquals(shown, (choice as AddChoice.One).card)
    }

    @Test
    fun filmAndSeriesWordsChooseThatKind() {
        assertEquals(AddWant.FILM, LibraryAdd.want("Добавь фильм Книга эллая виш-лист"))
        assertEquals(AddWant.SERIES, LibraryAdd.want("добавь сериал Ведьмака в список"))
        assertEquals(AddWant.VIDEO, LibraryAdd.want("добавь ролик смешные коты в вишлист"))
        assertEquals(AddWant.VIDEO, LibraryAdd.want("добавь на ютуб смешные коты в список"))
        assertEquals("фильм Книга эллая", LibraryAdd.query("Книга эллая", AddWant.FILM))
        assertEquals("Не нашёл «Книга эллая»", LibraryAdd.missing("Книга эллая"))
    }

    @Test
    fun aSeriesRequestPrefersTvAndStillKeepsAMovieWhenThatIsAllTmdbReturned() {
        val movie = ResultCard(type = "movie", title = "Ведьмак", subtitle = "2019")
        val show = ResultCard(type = "tv", title = "Ведьмак", subtitle = "2019")
        val both = LibraryAdd.pick("ведьмак", AddWant.SERIES, emptyList(), listOf(movie, show))
        assertEquals("tv", (both as AddChoice.One).card.type)
        val onlyMovie = LibraryAdd.pick("ведьмак", AddWant.SERIES, emptyList(), listOf(movie))
        assertEquals("movie", (onlyMovie as AddChoice.One).card.type)
    }

    @Test
    fun theSameFilmInThreeAppsIsOneWork() {
        val zona = ResultCard(
            type = "film",
            title = "Дюна",
            subtitle = "2021",
            sourcePackage = "mobi.zona",
            openUrl = "intent://zona",
        )
        val lampa = ResultCard(
            type = "film",
            title = "Дюна (2021)",
            subtitle = "фильм",
            sourcePackage = "top.rootu.lampa",
            openUrl = "https://www.themoviedb.org/movie/438631",
            imageUrl = "https://image.tmdb.org/t/p/w342/dune.jpg",
        )
        val num = ResultCard(
            type = "film",
            title = "Дюну",
            subtitle = "2021",
            sourcePackage = "com.num.app",
        )
        val choice = LibraryAdd.pick("Дюна", AddWant.FILM, emptyList(), listOf(zona, lampa, num))
        assertTrue(choice is AddChoice.One)
        assertEquals("438631", LibraryRules.tmdbId((choice as AddChoice.One).card.openUrl, choice.card.imageUrl))
    }

    @Test
    fun differentYearsAndASequelStayApart() {
        val old = ResultCard(type = "film", title = "Дюна", subtitle = "1984", sourcePackage = "mobi.zona")
        val neu = ResultCard(type = "film", title = "Дюна", subtitle = "2021", sourcePackage = "top.rootu.lampa")
        val part = ResultCard(type = "film", title = "Дюна: Часть вторая", subtitle = "2024", sourcePackage = "com.num.app")
        val choice = LibraryAdd.pick("Дюна", AddWant.FILM, emptyList(), listOf(old, neu, part))
        assertTrue(choice is AddChoice.Several)
        assertEquals(3, (choice as AddChoice.Several).cards.size)
    }

    @Test
    fun anEmptyWhatToWatchAsksForARecommendation() {
        assertTrue(LibraryAdd.recommendsWhenEmpty("что посмотреть"))
        assertTrue(LibraryAdd.recommendsWhenEmpty("Что посмотреть?"))
        assertFalse(LibraryAdd.recommendsWhenEmpty("покажи список"))
        assertFalse(LibraryAdd.recommendsWhenEmpty("что посмотреть сегодня"))
        assertTrue(LibraryCommands.parse("что посмотреть") is LibraryCommand.Show)
    }
}
