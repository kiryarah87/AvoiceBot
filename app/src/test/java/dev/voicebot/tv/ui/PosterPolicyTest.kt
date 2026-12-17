package dev.voicebot.tv.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PosterPolicyTest {
    @Test
    fun emptyAndNonImageValuesAreNotFetched() {
        assertNull(PosterUrls.resolve(null, 200))
        assertNull(PosterUrls.resolve("", 200))
        assertNull(PosterUrls.resolve("  ", 200))
        assertNull(PosterUrls.resolve("null", 200))
        assertNull(PosterUrls.resolve("undefined", 200))
        assertNull(PosterUrls.resolve("poster", 200))
        assertNull(PosterUrls.resolve("file:///tmp/a.jpg", 200))
    }

    @Test
    fun relativeTmdbPathsGetAValidSize() {
        assertEquals(
            "https://image.tmdb.org/t/p/w185/abc.jpg",
            PosterUrls.resolve("/abc.jpg", 200),
        )
        assertEquals(
            "https://image.tmdb.org/t/p/w185/abc.jpg",
            PosterUrls.resolve("/w200/abc.jpg", 200),
        )
        assertEquals(
            "https://image.tmdb.org/t/p/w342/abc.jpg",
            PosterUrls.resolve("original/abc.jpg", 300),
        )
    }

    @Test
    fun absoluteTmdbUrlsAreHttpsAndUseAKnownSize() {
        assertEquals(
            "https://image.tmdb.org/t/p/w342/abc.jpg",
            PosterUrls.resolve("http://image.tmdb.org/t/p/w200/abc.jpg", 300),
        )
        assertEquals(
            "https://image.tmdb.org/t/p/w500/abc.jpg",
            PosterUrls.resolve("//image.tmdb.org/t/p/original/abc.jpg", 500),
        )
        assertEquals(
            "https://i.ytimg.com/vi/x/hqdefault.jpg",
            PosterUrls.resolve("https://i.ytimg.com/vi/x/hqdefault.jpg", 200),
        )
    }

    @Test
    fun tmdbPostersTryCubAndImagetmdbBeforeTheBlockedOrigin() {
        val mirrors = PosterMirrors.candidates("https://nmtmdb.duckdns.org/t/p/w342/abc.jpg")
        assertEquals("https://imagetmdb.cub.red/t/p/w342/abc.jpg", mirrors[0])
        assertEquals("https://imagetmdb.com/t/p/w342/abc.jpg", mirrors[1])
        assertEquals("https://image.tmdb.org/t/p/w342/abc.jpg", mirrors.last())
        assertFalse(mirrors.contains("https://nmtmdb.duckdns.org/t/p/w342/abc.jpg"))

        val youtube = PosterMirrors.candidates("https://i.ytimg.com/vi/x/hqdefault.jpg")
        assertEquals(listOf("https://i.ytimg.com/vi/x/hqdefault.jpg"), youtube)
        assertTrue(PosterMirrors.candidates("https://imagetmdb.cub.red/t/p/w185/abc.jpg").distinct().size >= 2)
    }

    @Test
    fun sampleSizeStopsOnceAnotherStepWouldPassTheView() {
        assertEquals(1, PosterDecode.sampleSize(0, 100, 50, 50))
        assertEquals(1, PosterDecode.sampleSize(200, 200, 180, 180))
        assertEquals(8, PosterDecode.sampleSize(1000, 1500, 100, 150))
    }
}
