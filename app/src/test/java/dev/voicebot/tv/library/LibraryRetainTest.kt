package dev.voicebot.tv.library

import dev.voicebot.tv.data.StorageTrim
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LibraryRetainTest {
    @Test
    fun oldWatchHistoryGoesAndTheWatchlistStays() {
        val dir = File("build/tmp/library-retain-${System.nanoTime()}")
        dir.mkdirs()
        val store = LibraryStore(File(dir, LibraryStore.FILE))
        val now = 1_700_000_000_000L
        store.add(WatchItem(id = "film", title = "Книга Илая", addedAt = now - 400L * StorageTrim.DAY_MS))
        store.edit { snap ->
            snap.copy(
                history = listOf(
                    HistoryEntry(id = "old", title = "Старое", lastSeen = now - 181L * StorageTrim.DAY_MS),
                    HistoryEntry(id = "new", title = "Новое", lastSeen = now - 2L * StorageTrim.DAY_MS),
                    HistoryEntry(id = "undated", title = "Без даты"),
                ),
            )
        }
        val freed = store.dropOldHistory(now)
        assertTrue(freed > 0L)
        assertEquals(listOf("Книга Илая"), store.items().map { it.title })
        assertEquals(listOf("Новое", "Без даты"), store.history().map { it.title })
        val again = LibraryStore(File(dir, LibraryStore.FILE))
        assertEquals(listOf("Книга Илая"), again.items().map { it.title })
        assertEquals(listOf("Новое", "Без даты"), again.history().map { it.title })
        assertEquals(0L, again.dropOldHistory(now))
    }
}
