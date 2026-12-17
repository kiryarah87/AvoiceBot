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

    fun decode(json: String): LibrarySnapshot {
        if (json.isBlank()) return LibrarySnapshot()
        val root = try {
            Json.parse(json)
        } catch (_: ProtocolException) {
            return LibrarySnapshot()
        }
        if (root !is Map<*, *>) return LibrarySnapshot()
        return LibrarySnapshot(
            items = objects(root["items"]).mapNotNull { item ->
                val title = text(item["title"]) ?: return@mapNotNull null
                WatchItem(
                    id = text(item["id"]) ?: title,
                    title = title,
                    originalTitle = text(item["originalTitle"]),
                    year = int(item["year"]),
                    kind = text(item["kind"]) ?: KIND_FILM,
                    tmdbId = text(item["tmdbId"]),
                    poster = text(item["poster"]),
                    packageName = text(item["packageName"]),
                    openUrl = text(item["openUrl"]),
                    addedAt = long(item["addedAt"]) ?: 0L,
                    watched = item["watched"] == true,
                    lastKnown = mark(item["lastKnown"]),
                    freshEpisode = mark(item["freshEpisode"]),
                    freshAnnounced = item["freshAnnounced"] == true,
                    freshWhere = text(item["freshWhere"]),
                )
            },
            history = objects(root["history"]).mapNotNull { entry ->
                val title = text(entry["title"]) ?: return@mapNotNull null
                HistoryEntry(
                    id = text(entry["id"]) ?: title,
                    title = title,
                    year = int(entry["year"]),
                    tmdbId = text(entry["tmdbId"]),
                    packageName = text(entry["packageName"]),
                    openUrl = text(entry["openUrl"]),
                    kind = text(entry["kind"]) ?: KIND_FILM,
                    startedAt = long(entry["startedAt"]) ?: 0L,
                    positionMs = long(entry["positionMs"]) ?: 0L,
                    durationMs = long(entry["durationMs"]) ?: 0L,
                    lastSeen = long(entry["lastSeen"]) ?: 0L,
                    finished = entry["finished"] == true,
                    poster = text(entry["poster"]),
                    lastKnown = mark(entry["lastKnown"]),
                    freshEpisode = mark(entry["freshEpisode"]),
                    freshAnnounced = entry["freshAnnounced"] == true,
                    freshWhere = text(entry["freshWhere"]),
                )
            },
            badges = objects(root["badges"]).mapNotNull { note ->
                val key = text(note["key"]) ?: return@mapNotNull null
                BadgeNote(
                    key = key,
                    at = long(note["at"]) ?: 0L,
                    labels = (note["labels"] as? List<*>)?.mapNotNull { it as? String }.orEmpty(),
                )
            },
        )
    }

    private fun objects(value: Any?): List<Map<*, *>> {
        val list = value as? List<*> ?: return emptyList()
        return list.mapNotNull { it as? Map<*, *> }
    }

    private fun text(value: Any?): String? {
        return (value as? String)?.trim()?.ifEmpty { null }
    }

    private fun long(value: Any?): Long? {
        return when (value) {
            is Long -> value
            is Int -> value.toLong()
            is Double -> value.toLong()
            else -> null
        }
    }

    private fun int(value: Any?): Int? = long(value)?.toInt()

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
