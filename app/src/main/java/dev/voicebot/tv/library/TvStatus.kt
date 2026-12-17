package dev.voicebot.tv.library

import dev.voicebot.tv.protocol.Json
import dev.voicebot.tv.protocol.ProtocolException

/** Parser for GET /v1/tv/status on the local bridge. */
internal object TvStatus {
    fun parse(json: String): List<TvStatusItem> {
        if (json.isBlank()) return emptyList()
        val root = Json.parse(json) as? Map<*, *> ?: throw ProtocolException("Статус сериалов не объект")
        val items = root["items"] as? List<*> ?: return emptyList()
        return items.mapNotNull { raw ->
            val obj = raw as? Map<*, *> ?: return@mapNotNull null
            val id = when (val value = obj["tmdb_id"]) {
                is Long -> value.toString()
                is Int -> value.toString()
                is String -> value.trim().takeIf { it.isNotEmpty() }
                else -> null
            } ?: return@mapNotNull null
            TvStatusItem(
                tmdbId = id,
                name = text(obj["name"]),
                status = text(obj["status"]),
                lastEpisode = episode(obj["last_episode"]),
                nextEpisode = episode(obj["next_episode"]),
            )
        }
    }

    private fun episode(value: Any?): EpisodeMark? {
        val obj = value as? Map<*, *> ?: return null
        val season = number(obj["season"]) ?: return null
        val episode = number(obj["episode"]) ?: return null
        return EpisodeMark(
            season = season,
            episode = episode,
            airDate = text(obj["air_date"]),
            name = text(obj["name"]),
        )
    }

    private fun text(value: Any?): String? = (value as? String)?.trim()?.ifEmpty { null }

    private fun number(value: Any?): Int? {
        return when (value) {
            is Long -> value.toInt()
            is Int -> value
            is Double -> value.toInt()
            else -> null
        }
    }
}
