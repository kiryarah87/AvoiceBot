package dev.voicebot.tv.data

import java.io.File

/**
 * What the idle sweep is allowed to drop.
 * Chat messages keep the smaller of the last [MAX_MESSAGES] and the last [CHAT_AGE_MS].
 * Watch history older than [HISTORY_AGE_MS] can go. Watchlist rows are not a part of this.
 */
internal object StorageTrim {
    const val MAX_MESSAGES = 200
    const val DAY_MS = 24L * 60L * 60L * 1000L
    const val CHAT_AGE_MS = 30L * DAY_MS
    const val HISTORY_AGE_MS = 180L * DAY_MS
    const val CACHE_AGE_MS = 14L * DAY_MS
    const val POSTER_DIR = "posters"
    const val DISK_MAX_BYTES = 50L * 1024L * 1024L

    fun due(lastRun: Long, now: Long, intervalMs: Long = DAY_MS): Boolean {
        return lastRun <= 0L || now - lastRun >= intervalMs
    }

    fun playing(state: String?): Boolean = state == "playing" || state == "paused"

    /** Idle means the panel is closed and nothing is playing. A day has passed since the last sweep. */
    fun shouldRun(lastRun: Long, now: Long, playState: String?, panelOpen: Boolean): Boolean {
        if (panelOpen || playing(playState)) return false
        return due(lastRun, now)
    }

    /** Indexes to keep, oldest first. Age is applied first, then the count, so the smaller set wins. */
    fun chatIndexes(
        times: List<Long>,
        now: Long,
        maxCount: Int = MAX_MESSAGES,
        maxAgeMs: Long = CHAT_AGE_MS,
    ): List<Int> {
        val fresh = times.indices.filter { now - times[it] <= maxAgeMs }
        return fresh.takeLast(maxCount.coerceAtLeast(0))
    }

    /** A watch-history row with no timestamp stays. A dated row older than the window does not. */
    fun keepHistory(lastSeen: Long, startedAt: Long, now: Long, maxAgeMs: Long = HISTORY_AGE_MS): Boolean {
        val at = maxOf(lastSeen, startedAt)
        if (at <= 0L) return true
        return now - at <= maxAgeMs
    }

    data class CacheEntry(val name: String, val bytes: Long, val modifiedAt: Long)

    fun expiredNames(entries: List<CacheEntry>, now: Long, maxAgeMs: Long): List<String> {
        return entries.filter { it.modifiedAt > 0L && now - it.modifiedAt > maxAgeMs }.map { it.name }
    }

    /** Oldest files first, until the ones that remain fit in [maxBytes]. */
    fun overCapNames(entries: List<CacheEntry>, maxBytes: Long): List<String> {
        val ordered = entries.sortedBy { it.modifiedAt }
        var used = ordered.sumOf { it.bytes }
        val drop = ArrayList<String>()
        for (file in ordered) {
            if (used <= maxBytes) break
            drop += file.name
            used -= file.bytes
        }
        return drop
    }

    /**
     * Deletes cache files older than [maxAgeMs], then trims [posterName] to [maxBytes].
     * Returns the number of bytes removed.
     */
    fun sweepCache(
        root: File,
        now: Long,
        maxAgeMs: Long = CACHE_AGE_MS,
        posterName: String = POSTER_DIR,
        maxBytes: Long = DISK_MAX_BYTES,
    ): Long {
        if (!root.isDirectory) return 0L
        var freed = 0L
        val files = ArrayList<File>()
        collect(root, files)
        val expired = expiredNames(
            files.map { CacheEntry(it.absolutePath, it.length(), it.lastModified()) },
            now,
            maxAgeMs,
        ).toSet()
        for (file in files) {
            if (file.absolutePath !in expired) continue
            val bytes = file.length()
            if (file.delete()) freed += bytes
        }
        val posters = File(root, posterName)
        val remaining = posters.listFiles()?.filter { it.isFile }.orEmpty()
        val drop = overCapNames(
            remaining.map { CacheEntry(it.name, it.length(), it.lastModified()) },
            maxBytes,
        )
        for (name in drop) {
            val file = File(posters, name)
            val bytes = file.length()
            if (file.delete()) freed += bytes
        }
        return freed
    }

    private fun collect(dir: File, out: MutableList<File>) {
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory) collect(child, out) else if (child.isFile) out += child
        }
    }
}
