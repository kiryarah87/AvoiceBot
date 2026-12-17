package dev.voicebot.tv.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchAppsTest {
    @Test
    fun parsesVbSearchApps() {
        val json = """
            {"apps":[
              {"key":"zona","label":"Zona","package":"mobi.zona","authority":"mobi.zona.TvSearchProvider"},
              {"key":"lampa","label":"Lampa","package":"top.rootu.lampa"},
              {"key":"zona","label":"Zona again","package":"mobi.zona"}
            ]}
        """.trimIndent()
        val apps = SearchApps.parse(json)
        assertEquals(listOf("mobi.zona", "top.rootu.lampa"), apps.map { it.packageName })
        assertEquals("Zona", apps[0].label)
        assertTrue(apps[0].leanback)
    }

    @Test
    fun providerCacheDoesNotRefetchWhileItIsFresh() {
        assertFalse(ProviderCache.fresh(storedAt = 0L, now = 1_000L, ok = false))
        assertTrue(ProviderCache.fresh(storedAt = 1_000L, now = 1_000L + ProviderCache.OK_MS - 1, ok = true))
        assertFalse(ProviderCache.fresh(storedAt = 1_000L, now = 1_000L + ProviderCache.OK_MS, ok = true))
        assertTrue(ProviderCache.fresh(storedAt = 1_000L, now = 1_000L + ProviderCache.MISS_MS - 1, ok = false))
        assertFalse(ProviderCache.fresh(storedAt = 1_000L, now = 1_000L + ProviderCache.MISS_MS, ok = false))
    }

    @Test
    fun badJsonIsAnEmptyList() {
        assertTrue(SearchApps.parse("").isEmpty())
        assertTrue(SearchApps.parse("{\"apps\":[]}").isEmpty())
        assertTrue(SearchApps.parse("not-json").isEmpty())
    }
}
