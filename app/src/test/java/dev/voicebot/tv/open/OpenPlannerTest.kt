package dev.voicebot.tv.open

import dev.voicebot.tv.protocol.Protocol
import dev.voicebot.tv.protocol.ResultCard
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OpenPlannerTest {
    @Test
    fun youtubeVideoTriesSmartTubeThenAPlainView() {
        val plan = OpenPlanner.plan(
            ResultCard(
                type = "youtube",
                title = "Ролик",
                videoId = "abcdefghijk",
                openUrl = "https://youtu.be/abcdefghijk",
            ),
        )!!
        assertEquals(
            listOf(
                OpenAttempt("https://www.youtube.com/watch?v=abcdefghijk", OpenPlanner.SMARTTUBE_PACKAGE),
                OpenAttempt("vnd.youtube:abcdefghijk", OpenPlanner.SMARTTUBE_PACKAGE),
                OpenAttempt("https://www.youtube.com/watch?v=abcdefghijk", null),
            ),
            plan.attempts,
        )
    }

    @Test
    fun youtubeIdIsTakenFromWatchShortsAndEmbedUrls() {
        assertEquals("abcdefghijk", OpenPlanner.extractYoutubeId("https://www.youtube.com/watch?v=abcdefghijk&t=3"))
        assertEquals("abcdefghijk", OpenPlanner.extractYoutubeId("https://youtu.be/abcdefghijk"))
        assertEquals("abcdefghijk", OpenPlanner.extractYoutubeId("https://www.youtube.com/shorts/abcdefghijk"))
        assertEquals("abcdefghijk", OpenPlanner.extractYoutubeId("https://www.youtube.com/embed/abcdefghijk"))
    }

    @Test
    fun filmNeverUsesSmartTubeEvenIfTheUrlLooksLikeYoutube() {
        val plan = OpenPlanner.plan(
            ResultCard(
                type = "film",
                title = "Фильм",
                videoId = "abcdefghijk",
                openUrl = "https://www.youtube.com/watch?v=abcdefghijk",
            ),
        )!!
        assertEquals(listOf(OpenAttempt("https://www.youtube.com/watch?v=abcdefghijk", null)), plan.attempts)
    }

    @Test
    fun genericYoutubeLinkStillPrefersSmartTube() {
        val plan = OpenPlanner.plan(
            ResultCard(
                type = "generic",
                title = "Ролик",
                openUrl = "https://youtu.be/abcdefghijk",
            ),
        )!!
        assertEquals(OpenPlanner.SMARTTUBE_PACKAGE, plan.attempts.first().packageName)
    }

    @Test
    fun plainLinkHasNoPackage() {
        val plan = OpenPlanner.plan(
            ResultCard(type = "generic", title = "Сайт", openUrl = "https://example.com/space"),
        )!!
        assertEquals(listOf(OpenAttempt("https://example.com/space", null)), plan.attempts)
    }

    @Test
    fun intentUrlIsOpenedAsAnIntentEvenWhenTheCardIsYoutube() {
        val uri = "intent://watch#Intent;scheme=vnd.youtube;package=org.smarttube.stable;end"
        val launch = OpenPlanner.launch(
            ResultCard(
                type = "youtube",
                title = "Ролик",
                videoId = "abcdefghijk",
                openUrl = "  $uri  ",
            ),
        )
        assertEquals(CardLaunch.IntentUri(uri), launch)
    }

    @Test
    fun httpsAndCustomSchemesAreNotIntentUris() {
        assertNull(OpenPlanner.intentUri("https://example.com/films/arrival"))
        assertNull(OpenPlanner.intentUri("http://example.com/intent:foo"))
        assertNull(OpenPlanner.intentUri("vnd.youtube:abcdefghijk"))
        assertEquals("intent:#Intent;end", OpenPlanner.intentUri(" intent:#Intent;end "))
        val launch = OpenPlanner.launch(
            ResultCard(type = "film", title = "Фильм", openUrl = "https://example.com/films/arrival"),
        )
        val views = launch as CardLaunch.Views
        assertEquals(listOf(OpenAttempt("https://example.com/films/arrival", null)), views.plan.attempts)
    }

    @Test
    fun nothingToOpenReturnsNull() {
        assertNull(OpenPlanner.plan(ResultCard(type = "film", title = "Без ссылки")))
        assertNull(OpenPlanner.plan(ResultCard(type = "youtube", title = "Пусто")))
    }

    @Test
    fun sampleCardsOpenAsDocumented() {
        val file = listOf(
            File("src/main/assets/sample-reply.json"),
            File("app/src/main/assets/sample-reply.json"),
        ).first { it.isFile }
        val reply = Protocol.parseReply(file.readText(Charsets.UTF_8))
        val youtube = OpenPlanner.plan(reply.cards[0])!!
        assertEquals(OpenPlanner.SMARTTUBE_PACKAGE, youtube.attempts[0].packageName)
        assertEquals("org.smarttube.stable", OpenPlanner.SMARTTUBE_PACKAGE)
        val film = OpenPlanner.plan(reply.cards[1])!!
        assertNull(film.attempts.single().packageName)
        assertEquals("https://example.com/films/arrival", film.attempts.single().uri)
    }
}
