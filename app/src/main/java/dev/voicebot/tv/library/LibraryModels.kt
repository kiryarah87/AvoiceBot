package dev.voicebot.tv.library

internal data class WatchItem(
    val id: String,
    val title: String,
    val originalTitle: String? = null,
    val year: Int? = null,
    val kind: String = KIND_FILM,
    val tmdbId: String? = null,
    val poster: String? = null,
    val packageName: String? = null,
    val openUrl: String? = null,
    val addedAt: Long = 0L,
    val watched: Boolean = false,
    val lastKnown: EpisodeMark? = null,
    val freshEpisode: EpisodeMark? = null,
    val freshAnnounced: Boolean = false,
    val freshWhere: String? = null,
)

internal data class HistoryEntry(
    val id: String,
    val title: String,
    val year: Int? = null,
    val tmdbId: String? = null,
    val packageName: String? = null,
    val openUrl: String? = null,
    val kind: String = KIND_FILM,
    val startedAt: Long = 0L,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val lastSeen: Long = 0L,
    val finished: Boolean = false,
    val poster: String? = null,
    val lastKnown: EpisodeMark? = null,
    val freshEpisode: EpisodeMark? = null,
    val freshAnnounced: Boolean = false,
    val freshWhere: String? = null,
)

internal data class OpenedMedia(
    val title: String,
    val year: Int? = null,
    val tmdbId: String? = null,
    val packageName: String? = null,
    val openUrl: String? = null,
    val kind: String = KIND_FILM,
    val poster: String? = null,
)

internal data class PlaySample(
    val packageName: String?,
    val title: String?,
    val positionMs: Long,
    val durationMs: Long,
    val openUrl: String? = null,
)

internal const val KIND_FILM = "film"
internal const val KIND_SERIES = "series"
internal const val KIND_YOUTUBE = "youtube"
