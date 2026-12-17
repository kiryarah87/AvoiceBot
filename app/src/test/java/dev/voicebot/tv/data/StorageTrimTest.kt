package dev.voicebot.tv.data

import dev.voicebot.tv.protocol.TranscriptMessage
import dev.voicebot.tv.ui.PosterDisk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class StorageTrimTest {
    @Test
    fun chatKeepsWhicheverOfCountAndAgeIsSmaller() {
        val now = 1_700_000_000_000L
        val day = StorageTrim.DAY_MS
        val recent = List(250) { index -> now - (249 - index) * 1_000L }
        val kept = StorageTrim.chatIndexes(recent, now)
        assertEquals(200, kept.size)
        assertEquals(50, kept.first())
        assertEquals(249, kept.last())

        val mixed = listOf(
            now - 40 * day,
            now - 35 * day,
            now - 10 * day,
            now - 1 * day,
            now,
        )
        assertEquals(listOf(2, 3, 4), StorageTrim.chatIndexes(mixed, now))
    }

    @Test
    fun aTrimmedTranscriptIsOnDiskBeforeTheCallReturns() {
        val dir = tempDir()
        val file = File(dir, "transcript.json")
        val store = TranscriptStore(file)
        val now = 1_700_000_000_000L
        store.add(message("old", now - 40 * StorageTrim.DAY_MS))
        store.add(message("kept", now - StorageTrim.DAY_MS))
        assertTrue(store.trim(now))
        assertFalse(File(dir, "transcript.json.tmp").exists())
        val loaded = TranscriptStore(file).snapshot()
        assertEquals(listOf("kept"), loaded.map { it.id })
        assertFalse(store.trim(now))
    }

    @Test
    fun housekeepingWaitsADayAndSkipsPlayback() {
        val now = 5 * StorageTrim.DAY_MS
        assertTrue(StorageTrim.shouldRun(lastRun = 0L, now = now, playState = "none", panelOpen = false))
        assertFalse(StorageTrim.shouldRun(lastRun = now - 1_000L, now = now, playState = "none", panelOpen = false))
        assertTrue(StorageTrim.shouldRun(lastRun = now - StorageTrim.DAY_MS, now = now, playState = null, panelOpen = false))
        assertFalse(StorageTrim.shouldRun(lastRun = 0L, now = now, playState = "playing", panelOpen = false))
        assertFalse(StorageTrim.shouldRun(lastRun = 0L, now = now, playState = "paused", panelOpen = false))
        assertFalse(StorageTrim.shouldRun(lastRun = 0L, now = now, playState = "none", panelOpen = true))
    }

    @Test
    fun oldCacheFilesAndPosterOverflowAreRemoved() {
        val root = tempDir()
        val posters = File(root, StorageTrim.POSTER_DIR)
        posters.mkdirs()
        val old = File(root, "stale.bin")
        old.writeBytes(ByteArray(20))
        old.setLastModified(1_000L)
        val young = File(posters, "a")
        val olderPoster = File(posters, "b")
        young.writeBytes(ByteArray(40))
        olderPoster.writeBytes(ByteArray(40))
        val now = 20 * StorageTrim.DAY_MS
        young.setLastModified(now)
        olderPoster.setLastModified(now - 1_000L)
        val freed = StorageTrim.sweepCache(root, now, maxBytes = 40L)
        assertFalse(old.exists())
        assertTrue(young.exists())
        assertFalse(olderPoster.exists())
        assertEquals(60L, freed)
    }

    @Test
    fun thePosterDiskDropsTheOldestFilePastItsCap() {
        val dir = tempDir()
        val disk = PosterDisk(dir, maxBytes = 30L)
        disk.write("one", ByteArray(20))
        Thread.sleep(5)
        disk.write("two", ByteArray(20))
        val left = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") }.orEmpty()
        assertEquals(1, left.size)
        assertEquals(20, disk.read("two")?.size)
        assertEquals(null, disk.read("one"))
    }

    private fun message(id: String, at: Long): TranscriptMessage {
        return TranscriptMessage(id = id, role = "user", text = id, cards = emptyList(), timestamp = at)
    }

    private fun tempDir(): File {
        val dir = File("build/tmp/storage-trim-${System.nanoTime()}")
        dir.mkdirs()
        return dir
    }
}
