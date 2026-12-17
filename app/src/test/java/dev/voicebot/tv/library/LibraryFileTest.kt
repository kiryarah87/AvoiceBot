package dev.voicebot.tv.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LibraryFileTest {
    @Test
    fun anAddIsOnDiskBeforeTheCallReturns() {
        val dir = tempDir()
        val file = File(dir, LibraryStore.FILE)
        val store = LibraryStore(file)
        val saved = store.add(item("Книга Илая"))
        assertEquals("Книга Илая", saved?.title)
        val again = LibraryStore(file)
        assertEquals(listOf("Книга Илая"), again.items().map { it.title })
        assertTrue(file.isFile)
        assertFalse(File(dir, "library.json.tmp").exists())
    }

    @Test
    fun aLeftoverTempFileDoesNotReplaceAGoodLibrary() {
        val dir = tempDir()
        val file = File(dir, LibraryStore.FILE)
        LibraryFiles.commit(file, LibraryCodec.encode(LibrarySnapshot(items = listOf(item("Книга Илая")))))
        File(dir, "library.json.tmp").writeText(
            LibraryCodec.encode(LibrarySnapshot(items = listOf(item("Чужой фильм")))),
            Charsets.UTF_8,
        )
        assertEquals("Книга Илая", LibraryFiles.load(file).items.single().title)
        assertEquals("Книга Илая", file.readText(Charsets.UTF_8).let { LibraryCodec.decode(it).items.single().title })
    }

    @Test
    fun aTempFileIsAdoptedWhenTheRenameNeverLanded() {
        val dir = tempDir()
        val file = File(dir, LibraryStore.FILE)
        File(dir, "library.json.tmp").writeText(
            LibraryCodec.encode(LibrarySnapshot(items = listOf(item("Книга Илая")))),
            Charsets.UTF_8,
        )
        val loaded = LibraryFiles.load(file)
        assertEquals("Книга Илая", loaded.items.single().title)
        assertTrue(file.isFile)
        assertEquals("Книга Илая", LibraryStore(file).items().single().title)
    }

    @Test
    fun anOlderShapeStillLoadsAndABrokenFileIsKeptAside() {
        val old = """
            {"items":[{"name":"Книга Илая","tmdb_id":20504,"year":"2010","media_type":"movie","posterUrl":"https://image.tmdb.org/t/p/w342/eli.jpg","watched":1}]}
        """.trim()
        val decoded = LibraryCodec.decodeOrNull(old)
        assertEquals("Книга Илая", decoded?.items?.single()?.title)
        assertEquals("20504", decoded?.items?.single()?.tmdbId)
        assertEquals(2010, decoded?.items?.single()?.year)
        assertEquals(KIND_FILM, decoded?.items?.single()?.kind)
        assertEquals("https://image.tmdb.org/t/p/w342/eli.jpg", decoded?.items?.single()?.poster)
        assertTrue(decoded?.items?.single()?.watched == true)

        val dir = tempDir()
        val file = File(dir, LibraryStore.FILE)
        file.writeText("{\"items\":[{\"title\":", Charsets.UTF_8)
        assertTrue(LibraryFiles.load(file).items.isEmpty())
        val bad = File(dir, "library.json.bad")
        assertTrue(bad.isFile)
        assertEquals("{\"items\":[{\"title\":", bad.readText(Charsets.UTF_8))
        assertFalse(file.exists())
        LibraryStore(file).add(item("Новое"))
        assertTrue(file.isFile)
        assertEquals("{\"items\":[{\"title\":", bad.readText(Charsets.UTF_8))
        assertNull(LibraryCodec.decodeOrNull("{"))
        assertTrue(LibraryCodec.decodeOrNull("""{"v":1,"items":[]}""")?.items?.isEmpty() == true)
    }

    private fun item(title: String): WatchItem {
        return WatchItem(id = title, title = title, tmdbId = "20504", year = 2010, poster = "https://image.tmdb.org/t/p/w342/eli.jpg")
    }

    private fun tempDir(): File {
        val dir = File("build/tmp/library-files-${System.nanoTime()}")
        dir.mkdirs()
        return dir
    }
}
