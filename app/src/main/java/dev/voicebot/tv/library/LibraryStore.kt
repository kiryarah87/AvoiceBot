package dev.voicebot.tv.library

import android.content.Context
import android.util.Log
import dev.voicebot.tv.Logx
import dev.voicebot.tv.data.StorageTrim
import java.io.File
import java.util.UUID

/** Watchlist, history, and badge cache in filesDir/library.json. */
internal class LibraryStore internal constructor(private val file: File) {
    constructor(context: Context) : this(File(context.filesDir, FILE))

    private val lock = Any()
    private var snapshot = LibraryFiles.load(file)

    fun items(): List<WatchItem> = synchronized(lock) { snapshot.items.toList() }

    fun history(): List<HistoryEntry> = synchronized(lock) { snapshot.history.toList() }

    fun badge(key: String, now: Long): List<String>? = synchronized(lock) {
        val note = snapshot.badges.firstOrNull { it.key == key } ?: return null
        if (now - note.at > LibraryRules.BADGE_TTL_MS) return null
        note.labels
    }

    fun saveBadge(key: String, labels: List<String>, now: Long) = synchronized(lock) {
        val rest = snapshot.badges.filterNot { it.key == key }
        snapshot = snapshot.copy(badges = rest + BadgeNote(key, now, labels))
        write()
    }

    fun add(item: WatchItem): WatchItem? = synchronized(lock) {
        if (snapshot.items.any { LibraryRules.isDuplicate(it, item.title, item.year) }) return null
        snapshot = snapshot.copy(items = snapshot.items + item)
        write()
        item
    }

    fun remove(id: String): WatchItem? = synchronized(lock) {
        val item = snapshot.items.firstOrNull { it.id == id } ?: return null
        snapshot = snapshot.copy(items = snapshot.items.filterNot { it.id == id })
        write()
        item
    }

    fun removeTitle(title: String): WatchItem? = synchronized(lock) {
        val item = snapshot.items.firstOrNull {
            LibraryRules.exactTitle(it.title, title) || LibraryRules.sameTitle(it.title, title)
        } ?: return null
        snapshot = snapshot.copy(items = snapshot.items.filterNot { it.id == item.id })
        write()
        item
    }

    fun markWatched(id: String): WatchItem? = synchronized(lock) {
        val item = snapshot.items.firstOrNull { it.id == id } ?: return null
        val updated = item.copy(watched = true)
        snapshot = snapshot.copy(items = snapshot.items.map { if (it.id == id) updated else it })
        write()
        updated
    }

    fun markWatchedTitle(title: String): WatchItem? = synchronized(lock) {
        val item = snapshot.items.firstOrNull {
            LibraryRules.exactTitle(it.title, title) || LibraryRules.sameTitle(it.title, title)
        } ?: return null
        markWatched(item.id)
    }

    fun find(id: String): WatchItem? = synchronized(lock) { snapshot.items.firstOrNull { it.id == id } }

    fun findHistory(id: String): HistoryEntry? = synchronized(lock) {
        snapshot.history.firstOrNull { it.id == id }
    }

    fun clearItems() = synchronized(lock) {
        snapshot = snapshot.copy(items = emptyList())
        write()
    }

    fun clearHistory() = synchronized(lock) {
        snapshot = snapshot.copy(history = emptyList())
        write()
    }

    fun removeHistoryTitle(title: String): HistoryEntry? = synchronized(lock) {
        val item = snapshot.history.firstOrNull { LibraryRules.sameTitle(it.title, title) } ?: return null
        snapshot = snapshot.copy(history = snapshot.history.filterNot { LibraryRules.sameTitle(it.title, title) })
        write()
        item
    }

    fun recordOpen(media: OpenedMedia) = synchronized(lock) {
        val next = LibraryBook.recordOpen(snapshot.history, media, System.currentTimeMillis()) { UUID.randomUUID().toString() }
        snapshot = snapshot.copy(history = next)
        write()
    }

    fun notePlayback(sample: PlaySample): PlaybackUpdate = synchronized(lock) {
        val update = LibraryBook.notePlayback(
            snapshot.history,
            snapshot.items,
            sample,
            System.currentTimeMillis(),
        ) { UUID.randomUUID().toString() }
        snapshot = snapshot.copy(history = update.history, items = update.items)
        write()
        update
    }

    /** Watch history older than 180 days. Watchlist rows are not examined. */
    fun dropOldHistory(now: Long): Long {
        synchronized(lock) {
            val kept = snapshot.history.filter { entry ->
                StorageTrim.keepHistory(entry.lastSeen, entry.startedAt, now)
            }
            if (kept.size == snapshot.history.size) return 0L
            val before = if (file.isFile) file.length() else 0L
            snapshot = snapshot.copy(history = kept)
            write()
            val after = if (file.isFile) file.length() else 0L
            return (before - after).coerceAtLeast(0L)
        }
    }

    fun edit(block: (LibrarySnapshot) -> LibrarySnapshot) = synchronized(lock) {
        snapshot = block(snapshot)
        write()
    }

    fun retitleHistory(id: String, title: String, openUrl: String?) = edit { snap ->
        snap.copy(history = LibraryBook.retitle(snap.history, id, title, openUrl))
    }

    fun clearFresh(id: String) = edit { snap ->
        snap.copy(
            items = snap.items.map { item ->
                if (item.id == id) item.copy(freshEpisode = null, freshAnnounced = false, freshWhere = null) else item
            },
            history = snap.history.map { entry ->
                if (entry.id == id) entry.copy(freshEpisode = null, freshAnnounced = false, freshWhere = null) else entry
            },
        )
    }

    fun markAnnounced(id: String) = edit { snap ->
        snap.copy(
            items = snap.items.map { if (it.id == id) it.copy(freshAnnounced = true) else it },
            history = snap.history.map { if (it.id == id) it.copy(freshAnnounced = true) else it },
        )
    }

    fun noteFresh(id: String, where: String?, packageName: String?, openUrl: String?) = edit { snap ->
        snap.copy(
            items = snap.items.map { item ->
                if (item.id != id) item
                else item.copy(
                    freshWhere = where ?: item.freshWhere,
                    packageName = packageName ?: item.packageName,
                    openUrl = openUrl ?: item.openUrl,
                )
            },
            history = snap.history.map { entry ->
                if (entry.id != id) entry
                else entry.copy(
                    freshWhere = where ?: entry.freshWhere,
                    packageName = packageName ?: entry.packageName,
                    openUrl = openUrl ?: entry.openUrl,
                )
            },
        )
    }

    private fun write() {
        val payload = try {
            LibraryCodec.encode(snapshot)
        } catch (error: Exception) {
            Log.w(Logx.TAG, "Library file was not saved", error)
            return
        }
        try {
            LibraryFiles.commit(file, payload)
        } catch (error: Exception) {
            Log.w(Logx.TAG, "Library file was not saved", error)
        }
    }

    companion object {
        const val FILE = "library.json"
    }
}
