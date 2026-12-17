package dev.voicebot.tv.library

import dev.voicebot.tv.protocol.Json
import dev.voicebot.tv.protocol.ProtocolException

internal data class BadgeNote(
    val key: String,
    val at: Long,
    val labels: List<String>,
)

internal data class LibrarySnapshot(
    val items: List<WatchItem> = emptyList(),
    val history: List<HistoryEntry> = emptyList(),
    val badges: List<BadgeNote> = emptyList(),
)

internal object LibraryCodec {
    fun encode(snapshot: LibrarySnapshot): String {
        return Json.encode(
            linkedMapOf(
                "v" to 1,
                "items" to snapshot.items.map { item ->
                    linkedMapOf(
                        "id" to item.id,
                        "title" to item.title,
                        "originalTitle" to item.originalTitle,
                        "year" to item.year,
                        "kind" to item.kind,
                        "tmdbId" to item.tmdbId,
                        "poster" to item.poster,
                        "packageName" to item.packageName,
                        "openUrl" to item.openUrl,
                        "addedAt" to item.addedAt,
                        "watched" to item.watched,
                        "lastKnown" to markMap(item.lastKnown),
                        "freshEpisode" to markMap(item.freshEpisode),
                        "freshAnnounced" to item.freshAnnounced,
                        "freshWhere" to item.freshWhere,
                    )
                },
                "history" to snapshot.history.map { entry ->
                    linkedMapOf(
                        "id" to entry.id,
                        "title" to entry.title,
                        "year" to entry.year,
                        "tmdbId" to entry.tmdbId,
                        "packageName" to entry.packageName,
                        "openUrl" to entry.openUrl,
                        "kind" to entry.kind,
                        "startedAt" to entry.startedAt,
                        "positionMs" to entry.positionMs,
                        "durationMs" to entry.durationMs,
                        "lastSeen" to entry.lastSeen,
                        "finished" to entry.finished,
                        "poster" to entry.poster,
                        "lastKnown" to markMap(entry.lastKnown),
                        "freshEpisode" to markMap(entry.freshEpisode),
                        "freshAnnounced" to entry.freshAnnounced,
                        "freshWhere" to entry.freshWhere,
                    )
                },
                "badges" to snapshot.badges.map { note ->
                    linkedMapOf(
                        "key" to note.key,
                        "at" to note.at,
                        "labels" to note.labels,
                    )
                },
            ),
        )
    }

    fun decode(json: String): LibrarySnapshot = decodeOrNull(json) ?: LibrarySnapshot()

    /**
     * Null means the bytes are not a library we can trust.
     * An empty list is a real snapshot. A file that names works we could not read is null,
     * so a later save cannot replace those bytes with `"items":[]`.
     */
    fun decodeOrNull(json: String): LibrarySnapshot? {
        if (json.isBlank()) return LibrarySnapshot()
        val root = try {
            Json.parse(json)
        } catch (_: ProtocolException) {
            return null
        } catch (_: Exception) {
            return null
        }
        val snapshot = when (root) {
            is List<*> -> LibrarySnapshot(items = root.mapNotNull { (it as? Map<*, *>)?.let { item -> watchItem(item) } })
            is Map<*, *> -> LibrarySnapshot(
                items = objects(root["items"] ?: root["watchlist"] ?: root["list"]).mapNotNull { watchItem(it) },
                history = objects(root["history"]).mapNotNull { historyItem(it) },
                badges = objects(root["badges"]).mapNotNull { badge(it) },
            )
            else -> return null
        }
        if (snapshot.items.isEmpty() && snapshot.history.isEmpty() && namesAWork(json)) return null
        return snapshot
    }

    private fun watchItem(item: Map<*, *>): WatchItem? {
        val title = text(item["title"]) ?: text(item["name"]) ?: return null
        return WatchItem(
            id = text(item["id"]) ?: title,
            title = title,
            originalTitle = text(item["originalTitle"]) ?: text(item["original_title"]),
            year = int(item["year"]),
            kind = kind(item["kind"] ?: item["type"] ?: item["media_type"]),
            tmdbId = text(item["tmdbId"]) ?: text(item["tmdb_id"]),
            poster = text(item["poster"]) ?: text(item["posterUrl"]) ?: text(item["image"]),
            packageName = text(item["packageName"]) ?: text(item["package"]),
            openUrl = text(item["openUrl"]) ?: text(item["open_url"]),
            addedAt = long(item["addedAt"]) ?: long(item["added_at"]) ?: 0L,
            watched = truth(item["watched"]),
            lastKnown = mark(item["lastKnown"]),
            freshEpisode = mark(item["freshEpisode"]),
            freshAnnounced = truth(item["freshAnnounced"]),
            freshWhere = text(item["freshWhere"]),
        )
    }

    private fun historyItem(entry: Map<*, *>): HistoryEntry? {
        val title = text(entry["title"]) ?: text(entry["name"]) ?: return null
        return HistoryEntry(
            id = text(entry["id"]) ?: title,
            title = title,
            year = int(entry["year"]),
            tmdbId = text(entry["tmdbId"]) ?: text(entry["tmdb_id"]),
            packageName = text(entry["packageName"]) ?: text(entry["package"]),
            openUrl = text(entry["openUrl"]) ?: text(entry["open_url"]),
            kind = kind(entry["kind"] ?: entry["type"]),
            startedAt = long(entry["startedAt"]) ?: 0L,
            positionMs = long(entry["positionMs"]) ?: 0L,
            durationMs = long(entry["durationMs"]) ?: 0L,
            lastSeen = long(entry["lastSeen"]) ?: 0L,
            finished = truth(entry["finished"]),
            poster = text(entry["poster"]) ?: text(entry["posterUrl"]) ?: text(entry["image"]),
            lastKnown = mark(entry["lastKnown"]),
            freshEpisode = mark(entry["freshEpisode"]),
            freshAnnounced = truth(entry["freshAnnounced"]),
            freshWhere = text(entry["freshWhere"]),
        )
    }

    private fun badge(note: Map<*, *>): BadgeNote? {
        val key = text(note["key"]) ?: return null
        return BadgeNote(
            key = key,
            at = long(note["at"]) ?: 0L,
            labels = (note["labels"] as? List<*>)?.mapNotNull { text(it) }.orEmpty(),
        )
    }

    private fun namesAWork(json: String): Boolean {
        return Regex(""""(?:title|name)"\s*:""").containsMatchIn(json)
    }

    private fun objects(value: Any?): List<Map<*, *>> {
        val list = value as? List<*> ?: return emptyList()
        return list.mapNotNull { it as? Map<*, *> }
    }

    private fun text(value: Any?): String? {
        val raw = when (value) {
            is String -> value
            is Long -> value.toString()
            is Int -> value.toString()
            is Double -> if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()
            else -> return null
        }
        return raw.trim().ifEmpty { null }
    }

    private fun truth(value: Any?): Boolean {
        return when (value) {
            true -> true
            is Number -> value.toInt() != 0
            is String -> value.equals("true", true) || value == "1"
            else -> false
        }
    }

    private fun kind(value: Any?): String {
        val raw = text(value) ?: return KIND_FILM
        return when (raw.lowercase()) {
            "tv", "series", "show" -> KIND_SERIES
            "movie", "film" -> KIND_FILM
            "youtube", "video" -> KIND_YOUTUBE
            else -> raw
        }
    }

    private fun long(value: Any?): Long? {
        return when (value) {
            is Long -> value
            is Int -> value.toLong()
            is Double -> value.toLong()
            else -> null
        }
    }

    private fun int(value: Any?): Int? {
        if (value is String) return value.trim().toIntOrNull()
        return long(value)?.toInt()
    }

    private fun markMap(mark: EpisodeMark?): Map<String, Any?>? {
        mark ?: return null
        return linkedMapOf(
            "season" to mark.season,
            "episode" to mark.episode,
            "airDate" to mark.airDate,
            "name" to mark.name,
        )
    }

    private fun mark(value: Any?): EpisodeMark? {
        val obj = value as? Map<*, *> ?: return null
        val season = int(obj["season"]) ?: return null
        val episode = int(obj["episode"]) ?: return null
        return EpisodeMark(season, episode, text(obj["airDate"]), text(obj["name"]))
    }
}
