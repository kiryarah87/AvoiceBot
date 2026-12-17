package dev.voicebot.tv.library

import android.content.Context
import android.util.Log
import dev.voicebot.tv.Logx
import dev.voicebot.tv.data.SettingsStore
import dev.voicebot.tv.protocol.ClientContext
import dev.voicebot.tv.protocol.ResultCard
import dev.voicebot.tv.ui.AppSources
import java.time.LocalDate

/** One pass over the watchlist and recent series. The first aired episode is only a baseline. */
internal object EpisodeSync {
    fun check(context: Context, store: LibraryStore) {
        if (!SettingsStore.read(context).notifyEpisodes) return
        val now = System.currentTimeMillis()
        val items = store.items()
        val history = store.history()
        val ids = EpisodeRules.ids(items, history, now)
        val remote = if (ids.isEmpty()) emptyList() else TvStatusClient.fetch(ids)
        val merged = EpisodeRules.merge(items, history, remote, LocalDate.now().toString())
        store.edit { snap -> snap.copy(items = merged.items, history = merged.history) }
        val library = LibraryContext.build(store.items(), store.history())
        val search = ProviderSearch(context)
        merged.notices.forEach { notice ->
            val where = place(store, search, notice.title, library)
            val card = where.second
            store.noteFresh(
                id = notice.id,
                where = where.first,
                packageName = card?.let { AppSources.packageName(it) },
                openUrl = card?.openUrl?.takeIf { it.isNotBlank() && !it.startsWith("library://") },
            )
        }
        SettingsStore.setEpisodeCheckAt(context, now)
        Log.i(Logx.TAG, "Episode check ids=${ids.size} new=${merged.notices.size}")
    }

    private fun place(
        store: LibraryStore,
        search: ProviderSearch,
        title: String,
        library: ClientContext,
    ): Pair<String?, ResultCard?> {
        val key = LibraryRules.normalizeTitle(title)
        val cached = store.badge(key, System.currentTimeMillis())
        if (!cached.isNullOrEmpty()) return cached.first() to null
        val card = try {
            search.lookupCards(title, library).firstOrNull()
        } catch (error: Exception) {
            Log.i(Logx.TAG, "Episode provider lookup skipped: ${error.javaClass.simpleName}")
            null
        }
        if (card == null) return null to null
        val pkg = AppSources.packageName(card)
        val label = if (pkg == null && !card.type.equals(KIND_YOUTUBE, true)) {
            null
        } else {
            AppSources.shortName(card.type, pkg)
        }
        if (label != null) store.saveBadge(key, listOf(label), System.currentTimeMillis())
        return label to card
    }
}
