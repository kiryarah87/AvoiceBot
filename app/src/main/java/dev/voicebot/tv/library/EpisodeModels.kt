package dev.voicebot.tv.library

internal data class EpisodeMark(
    val season: Int,
    val episode: Int,
    val airDate: String? = null,
    val name: String? = null,
)

internal data class FreshNotice(
    val id: String,
    val title: String,
    val mark: EpisodeMark,
)

internal data class EpisodeMerge(
    val items: List<WatchItem>,
    val history: List<HistoryEntry>,
    val notices: List<FreshNotice>,
)

internal data class PendingEpisode(
    val id: String,
    val title: String,
    val mark: EpisodeMark,
    val where: String?,
)

internal data class TvStatusItem(
    val tmdbId: String,
    val name: String?,
    val status: String?,
    val lastEpisode: EpisodeMark?,
    val nextEpisode: EpisodeMark?,
)
