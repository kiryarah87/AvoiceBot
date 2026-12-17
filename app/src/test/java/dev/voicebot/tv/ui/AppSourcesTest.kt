package dev.voicebot.tv.ui

import dev.voicebot.tv.open.OpenPlanner
import dev.voicebot.tv.protocol.ResultCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppSourcesTest {
    @Test
    fun youtubeDefaultsToSmartTubeUnlessAPackageIsSet() {
        val card = ResultCard(type = "youtube", title = "Ролик")
        assertEquals(OpenPlanner.SMARTTUBE_PACKAGE, AppSources.packageName(card))
        assertEquals(
            "com.example.player",
            AppSources.packageName(card.copy(sourcePackage = "com.example.player")),
        )
    }

    @Test
    fun intentUrlPackageIsUsedForFilms() {
        val card = ResultCard(
            type = "film",
            title = "Прибытие",
            openUrl = "intent://watch#Intent;scheme=vnd.example;package=com.kino.app;end",
        )
        assertEquals("com.kino.app", AppSources.packageName(card))
        assertEquals("Kino", AppSources.shortName("film", "com.kino.app"))
    }

    @Test
    fun plainLinkHasNoPackageAndAShortFallback() {
        val card = ResultCard(type = "generic", title = "Сайт", openUrl = "https://example.com")
        assertNull(AppSources.packageName(card))
        assertEquals("Ссылка", AppSources.shortName("generic", null))
        assertEquals("Фильм", AppSources.shortName("film", null))
        assertEquals("SmartTube", AppSources.shortName("youtube", null))
    }
}
