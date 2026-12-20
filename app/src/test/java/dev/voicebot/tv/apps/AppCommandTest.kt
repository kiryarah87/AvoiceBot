package dev.voicebot.tv.apps

import dev.voicebot.tv.protocol.ResultCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.system.measureTimeMillis

class AppCommandTest {
    private val rules = AliasTable.defaults()
    private val apps = listOf(
        KnownApp("com.lampa.tv", "Lampa", true),
        KnownApp("org.smarttube.stable", "SmartTube", true),
        KnownApp("com.google.android.youtube.tv", "YouTube", true),
        KnownApp("com.zona.app", "Zona", true),
        KnownApp("com.zona.plus", "Zona Plus", true),
        KnownApp("com.num.app", "Num", true),
        KnownApp("com.seena.app", "Seena", true),
        KnownApp("com.vk.tv", "VK Видео", true),
        KnownApp("com.kinopoisk.tv", "Кинопоиск", true),
        KnownApp("com.android.tv.settings", "Настройки", true),
        KnownApp("org.videolan.vlc", "VLC", true),
        KnownApp("com.lmd.app", "LMD", true),
        KnownApp("com.kinotrend.app", "Кинотренд", true),
    )

    @Test
    fun openVerbsResolveEndingsTranslitAndAliases() {
        assertPackage("Открой лампу", "com.lampa.tv")
        assertPackage("Открой приложение лампу", "com.lampa.tv")
        assertPackage("Запусти зону", "com.zona.app")
        assertPackage("Открой нум", "com.num.app")
        assertPackage("Открой num", "com.num.app")
        assertPackage("Открой lampa", "com.lampa.tv")
        assertPackage("Открой zona", "com.zona.app")
        assertPackage("Открой seena", "com.seena.app")
        assertPackage("Открой сина", "com.seena.app")
        assertPackage("Открой кинопоиске", "com.kinopoisk.tv")
        assertPackage("Включи ютуб", "org.smarttube.stable")
        assertPackage("перейди в настройки", "com.android.tv.settings")
        assertPackage("Открой настройки", "com.android.tv.settings")
        assertPackage("Открой плеер", "org.videolan.vlc")
        assertPackage("Запусти лмд", "com.lmd.app")
        assertPackage("Открой вк видео", "com.vk.tv")
    }

    @Test
    fun youtubeWithoutSmartTubeFallsToYouTube() {
        val without = apps.filterNot { it.packageName == "org.smarttube.stable" }
        val decision = AppCommands.decide("Включи ютуб", without, rules)
        assertTrue(decision is CommandDecision.Launch)
        assertEquals("com.google.android.youtube.tv", (decision as CommandDecision.Launch).app.packageName)
    }

    @Test
    fun zonaOnTheBoxResolvesByPrepositionalName() {
        val box = listOf(
            KnownApp("com.android.chrome", "Chrome", false),
            KnownApp("mobi.zona", "Zona", true),
            KnownApp("top.rootu.lampa", "Lampa", true),
        )
        val decision = AppCommands.decide("открой фильм Матрица в Зоне", box, rules)
        assertTrue(decision is CommandDecision.InApp)
        val inApp = decision as CommandDecision.InApp
        assertEquals("mobi.zona", inApp.app.packageName)
        assertEquals("Матрица", inApp.rawTitle)

        val missing = AppCommands.decide(
            "открой фильм Матрица в Зоне",
            listOf(KnownApp("com.android.chrome", "Chrome", false)),
            rules,
        )
        assertTrue(missing is CommandDecision.Forward)
        assertEquals("target-unresolved", (missing as CommandDecision.Forward).reason)
    }

    @Test
    fun zonaDoesNotOpenZonaPlus() {
        assertPackage("Запусти зону", "com.zona.app")
    }

    @Test
    fun identicalLabelsAreAmbiguous() {
        val twins = listOf(
            KnownApp("com.num.one", "Num", true),
            KnownApp("com.num.two", "Num", true),
        )
        val decision = AppCommands.decide("Открой нум", twins, rules)
        assertTrue(decision is CommandDecision.Choices)
        assertEquals(false, (decision as CommandDecision.Choices).missing)
        assertTrue(decision.candidates.size >= 2)
    }

    @Test
    fun filmTitleFallsThroughAndVideoExtraWordsStayASearch() {
        val matrix = AppCommands.decide("Открой матрицу", apps, rules)
        assertTrue(matrix is CommandDecision.Forward)
        assertEquals("below-threshold", (matrix as CommandDecision.Forward).reason)

        val dogs = AppCommands.decide("Открой ютуб смешные собаки", apps, rules)
        assertTrue(dogs is CommandDecision.Forward)
        assertEquals("video-search", (dogs as CommandDecision.Forward).reason)

        val find = AppCommands.decide("найди на ютубе смешные собаки", apps, rules)
        assertTrue(find is CommandDecision.Forward)

        val other = AppCommands.decide("Поставь чайник", apps, rules)
        assertTrue(other is CommandDecision.Forward)
        assertEquals("no-command", (other as CommandDecision.Forward).reason)
    }

    @Test
    fun titleInAppParsesTheTitleAndTheTarget() {
        val lampa = AppCommands.decide("Открой фильм Матрица в Лампе", apps, rules) as CommandDecision.InApp
        assertEquals("com.lampa.tv", lampa.app.packageName)
        assertEquals("Матрица", lampa.rawTitle)
        assertEquals("матрица", lampa.normalizedTitle)
        assertEquals("Матрица", lampa.bridgeText)
        assertEquals(false, lampa.youtube)

        val zona = AppCommands.decide("Включи Интерстеллар в Зоне", apps, rules) as CommandDecision.InApp
        assertEquals("com.zona.app", zona.app.packageName)
        assertEquals("Интерстеллар", zona.rawTitle)

        val num = AppCommands.decide("Найди Матрицу в нуме", apps, rules) as CommandDecision.InApp
        assertEquals("com.num.app", num.app.packageName)
        assertEquals("Матрицу", num.rawTitle)
        assertEquals("матрица", num.normalizedTitle)
        assertEquals("Матрицу", num.bridgeText)

        val seena = AppCommands.decide("Матрица в Seena", apps, rules) as CommandDecision.InApp
        assertEquals("com.seena.app", seena.app.packageName)
        assertEquals("Матрица", seena.rawTitle)

        val dated = AppCommands.decide("Открой фильм Матрица 1999 в Лампе", apps, rules) as CommandDecision.InApp
        assertEquals(1999, dated.year)
        assertEquals("Матрица 1999", dated.rawTitle)
        assertEquals("матрица", dated.normalizedTitle)
        assertEquals("Матрица 1999", dated.bridgeText)
    }

    @Test
    fun resumePhrasesStayOnTheBridge() {
        val phrases = listOf(
            "продолжить фильм",
            "продолжи фильм",
            "продолжить видео на ютуб",
            "досмотри голодные игры",
        )
        phrases.forEach { phrase ->
            val decision = AppCommands.decide(phrase, apps, rules)
            assertTrue(phrase, decision is CommandDecision.Forward)
            val forward = decision as CommandDecision.Forward
            assertEquals(phrase, forward.text)
            assertEquals("resume-bridge", forward.reason)
        }
        assertTrue(AppCommands.decide("Включи ютуб", apps, rules) is CommandDecision.Launch)
        assertTrue(AppCommands.decide("Открой Матрицу в Зоне", apps, rules) is CommandDecision.InApp)
    }

    @Test
    fun youtubeTargetBecomesAYouTubeSearch() {
        val decision = AppCommands.decide("Открой смешных собак на ютубе", apps, rules) as CommandDecision.InApp
        assertEquals("org.smarttube.stable", decision.app.packageName)
        assertEquals("смешных собак", decision.rawTitle)
        assertEquals(true, decision.youtube)
        assertTrue(decision.bridgeText.contains("ютубе"))
        assertTrue(decision.bridgeText.contains("смешных собак"))
    }

    @Test
    fun unknownTargetFallsThroughAsANormalSearch() {
        val decision = AppCommands.decide("Открой Матрицу в несуществующем", apps, rules)
        assertTrue(decision is CommandDecision.Forward)
        assertEquals("target-unresolved", (decision as CommandDecision.Forward).reason)
    }

    @Test
    fun nearMissOffersTheClosestApps() {
        val decision = AppCommands.decide("Открой кинотред", apps, rules)
        assertTrue(decision is CommandDecision.Choices || decision is CommandDecision.Launch)
        if (decision is CommandDecision.Choices) {
            assertEquals(true, decision.missing)
            assertTrue(decision.candidates.first().app.packageName == "com.kinotrend.app")
        }
    }

    @Test
    fun cardPickUsesTitleYearAndPackage() {
        val cards = listOf(
            ResultCard("film", "Зона: другое", sourcePackage = "com.zona.app"),
            ResultCard("film", "Матрица", subtitle = "1999", sourcePackage = "com.lampa.tv", openUrl = "intent:#Intent;package=com.lampa.tv;end"),
            ResultCard("film", "Матрица", subtitle = "2003", sourcePackage = "com.lampa.tv"),
        )
        val picked = CardPick.pick(cards, "com.lampa.tv", "Матрица", "матрица", 1999, youtube = false)
        assertEquals("1999", picked?.card?.subtitle)
        assertTrue((picked?.score ?: 0.0) > 0.8)
        val others = CardPick.others(cards, "com.lampa.tv", youtube = false)
        assertEquals(1, others.size)
        assertEquals("com.zona.app", others.first().sourcePackage)
    }

    @Test
    fun youtubePickOpensTheFirstVideoWhenTitlesAreWeak() {
        val cards = listOf(
            ResultCard("film", "Не то", sourcePackage = "com.lampa.tv"),
            ResultCard("youtube", "Первое видео", videoId = "aaaaaaaaaaa", sourcePackage = "org.smarttube.stable"),
            ResultCard("youtube", "Смешные собаки", videoId = "bbbbbbbbbbb", sourcePackage = "org.smarttube.stable"),
        )
        val weak = CardPick.pick(cards, "org.smarttube.stable", "квантовая физика", "квантовая физика", null, true)
        assertEquals("aaaaaaaaaaa", weak?.card?.videoId)
        val strong = CardPick.pick(cards, "org.smarttube.stable", "Смешные собаки", "смешные собаки", null, true)
        assertEquals("bbbbbbbbbbb", strong?.card?.videoId)
        assertNull(CardPick.pick(emptyList(), "com.lampa.tv", "Матрица", "матрица", null, false))
    }

    @Test
    fun aYouTubeSearchReachesTheBridgeWithoutScoringEveryApp() {
        val catalog = (1..400).map { index ->
            KnownApp("app.box.$index", "Приложение $index", index % 2 == 0)
        } + listOf(
            KnownApp("org.smarttube.stable", "SmartTube", true),
            KnownApp("com.google.android.youtube.tv", "YouTube", true),
        )
        assertEquals(402, catalog.size)
        Fuzzy.score("a", "b")
        TextFold.forms("ютуб")
        val phrase = "найди на ютубе смешные видео про котов"
        var decision: CommandDecision = CommandDecision.Forward(phrase, "unset")
        val elapsed = measureTimeMillis {
            decision = AppCommands.decide(phrase, catalog, rules)
        }
        assertTrue(decision is CommandDecision.Forward)
        assertEquals("video-search", (decision as CommandDecision.Forward).reason)
        assertTrue("dispatch took ${elapsed}ms", elapsed < 200L)
    }

    private fun assertPackage(phrase: String, packageName: String) {
        val decision = AppCommands.decide(phrase, apps, rules)
        assertTrue("«$phrase» → $decision", decision is CommandDecision.Launch)
        assertEquals(packageName, (decision as CommandDecision.Launch).app.packageName)
    }
}
