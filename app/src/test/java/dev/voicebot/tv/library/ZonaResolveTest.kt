package dev.voicebot.tv.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ZonaResolveTest {
    @Test
    fun endpointEncodesTheTitle() {
        assertEquals(
            "http://127.0.0.1:8788/zona/resolve?title=%D0%B3%D0%BE%D0%BB%D0%BE%D0%B4%D0%BD%D1%8B%D0%B5%20%D0%B8%D0%B3%D1%80%D1%8B",
            ZonaResolve.endpoint("http://127.0.0.1:8788", "голодные игры"),
        )
        assertEquals(1_500, ZonaResolve.TIMEOUT_MS)
    }

    @Test
    fun parseKeepsAZonaMovieUrl() {
        val url = "https://mobi.zona/movie/5927239"
        assertEquals(url, ZonaResolve.parse("""{"ok":true,"url":"$url"}"""))
        assertEquals(url, ZonaResolve.parse("""{"url":"http://www.mobi.zona/movie/5927239"}"""))
        assertNull(ZonaResolve.parse("""{"ok":false,"url":"$url"}"""))
        assertNull(ZonaResolve.parse("""{"ok":true}"""))
        assertNull(ZonaResolve.parse("""{"url":"https://example.com/movie/1"}"""))
    }

    @Test
    fun lookupUsesTheInjectedBody() {
        val found = ZonaResolve.lookup("Голодные игры", fetch = { endpoint ->
            assertEquals(
                "http://127.0.0.1:8788/zona/resolve?title=%D0%93%D0%BE%D0%BB%D0%BE%D0%B4%D0%BD%D1%8B%D0%B5%20%D0%B8%D0%B3%D1%80%D1%8B",
                endpoint,
            )
            """{"ok":true,"url":"https://mobi.zona/movie/5927239"}"""
        })
        assertEquals("https://mobi.zona/movie/5927239", found)
    }
}
