package dev.voicebot.tv.library

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import dev.voicebot.tv.open.ContentOpener
import dev.voicebot.tv.player.PlayerControl
import dev.voicebot.tv.player.PlayerMessages
import dev.voicebot.tv.player.ResumeHit
import dev.voicebot.tv.protocol.Protocol
import dev.voicebot.tv.protocol.ResultCard
import dev.voicebot.tv.protocol.ServerReply
import dev.voicebot.tv.session.ChatSession
import dev.voicebot.tv.session.ReplyEdit
import dev.voicebot.tv.ui.AppSources
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ExecutorService
import kotlin.random.Random

/** Watchlist and resume commands. Runs on the main thread except lookups and seeks. */
internal class LibraryCenter(
    private val context: Context,
    private val session: ChatSession,
    private val store: LibraryStore,
    private val player: PlayerControl,
    private val jobs: ExecutorService,
    private val main: Handler,
    private val host: Host,
) {
    interface Host {
        fun confirm(text: String, holdMs: Long)
        fun hold(ms: Long)
        fun generation(): Int
        fun board(spoken: String, id: String, text: String, cards: List<ResultCard>)
        fun card(): ResultCard?
        fun note(spoken: String, text: String)
        fun beginSearch(text: String)
        fun panelOpen(): Boolean
        fun opened()

        /** The list is empty and the phrase was «что посмотреть». Ask the bridge for a pick. */
        fun recommend(spoken: String)
    }

    private val provider = ProviderSearch(context)
    private var pending = emptyList<ResultCard>()
    private var watchedExpanded = false
    private var boardId: String? = null
    private var resumeGen = 0

    fun handle(command: LibraryCommand, fromPill: Boolean, spoken: String) {
        when (command) {
            is LibraryCommand.Add -> add(command.title, fromPill, spoken)
            LibraryCommand.AddCurrent -> addCurrent(fromPill, spoken)
            LibraryCommand.Show -> show(spoken)
            LibraryCommand.Pick -> pick(spoken)
            is LibraryCommand.Remove -> remove(command.title, fromPill, spoken)
            LibraryCommand.Clear -> confirmClear(spoken)
            is LibraryCommand.Watched -> watched(command.title, fromPill, spoken)
            LibraryCommand.ResumeLatest -> resumeLatest(null, fromPill, spoken)
            is LibraryCommand.ResumeKind -> resumeLatest(
                title = null,
                fromPill = fromPill,
                spoken = spoken,
                kind = command.kind,
                latestOnly = command.latestOnly,
            )
            is LibraryCommand.ResumeTitle -> resumeLatest(command.title, fromPill, spoken)
            LibraryCommand.HistoryWeek -> week(spoken)
            is LibraryCommand.HistoryRemove -> removeHistory(command.title, fromPill, spoken)
            LibraryCommand.ClearHistory -> confirmHistory(spoken)
        }
    }

    fun onUrl(url: String) {
        when {
            url.startsWith(WATCH) -> openWatch(url.substringAfter(WATCH).substringBefore('?'))
            url.startsWith(RESUME) -> {
                val id = url.substringAfter(RESUME).substringBefore('?')
                val entry = store.findHistory(id) ?: return
                resume(entry, fromPill = false, spoken = "")
            }
            url.startsWith(SAVE) -> savePending(url.substringAfter(SAVE).substringBefore('?').toIntOrNull())
            url.startsWith(WATCHED) -> {
                store.markWatched(url.substringAfter(WATCHED).substringBefore('?'))
                if (boardId == BOARD_WATCH) renderWatch("")
            }
            url.startsWith(DELETE) -> {
                store.remove(url.substringAfter(DELETE).substringBefore('?'))
                if (boardId == BOARD_WATCH) renderWatch("")
            }
            url == TOGGLE -> {
                watchedExpanded = !watchedExpanded
                renderWatch("")
            }
            url == CLEAR_YES -> {
                store.clearItems()
                boardId = null
                host.confirm(CLEARED, 1_200L)
            }
            url == CLEAR_NO -> host.confirm("Список на месте", 1_200L)
            url == HISTORY_YES -> {
                store.clearHistory()
                boardId = null
                host.confirm(HISTORY_CLEARED, 1_200L)
            }
            url == HISTORY_NO -> host.confirm("История на месте", 1_200L)
            url.startsWith(HISTORY_DELETE) -> {
                val id = url.substringAfter(HISTORY_DELETE).substringBefore('?')
                val entry = store.findHistory(id) ?: return
                store.removeHistoryTitle(entry.title)
                if (boardId == BOARD_HISTORY) week("")
            }
        }
    }

    fun shutdown() {
        resumeGen += 1
    }

    private fun add(title: String, fromPill: Boolean, spoken: String) {
        val name = titled(title)
        val want = LibraryAdd.want(spoken)
        when (val local = LibraryAdd.pick(name, want, visibleResults(), emptyList())) {
            is AddChoice.One -> {
                finishAdd(store.add(fromCard(local.card, name)), fromPill, spoken)
                return
            }
            is AddChoice.Several -> {
                offer(name, local.cards, spoken)
                return
            }
            AddChoice.None -> Unit
        }
        if (!provider.canSearch()) {
            say(fromPill, spoken, LibraryAdd.missing(name), 2_000L)
            return
        }
        host.beginSearch("Ищу «$name»…")
        session.replyEditor = { reply -> editAdd(reply, name, want, fromPill) }
        val started = session.submitUser(LibraryAdd.query(name, want), spoken)
        if (!started) {
            session.replyEditor = null
            say(fromPill, spoken, LibraryAdd.missing(name), 2_000L)
        }
    }

    private fun editAdd(reply: ServerReply, name: String, want: AddWant, fromPill: Boolean): ReplyEdit {
        return when (val decision = LibraryAdd.pick(name, want, emptyList(), reply.cards)) {
            is AddChoice.One -> savedReply(reply, store.add(fromCard(decision.card, name)), fromPill)
            is AddChoice.Several -> {
                pending = decision.cards
                ReplyEdit(
                    reply.copy(
                        status = Protocol.STATUS_DONE,
                        text = "Какую «$name» добавить?",
                        cards = pending.mapIndexed { index, card -> card.copy(openUrl = "$SAVE$index") },
                        error = null,
                    ),
                    hidePanel = false,
                )
            }
            AddChoice.None -> ReplyEdit(
                reply.copy(
                    status = Protocol.STATUS_DONE,
                    text = LibraryAdd.missing(name),
                    cards = emptyList(),
                    error = null,
                ),
                hidePanel = fromPill,
            )
        }
    }

    private fun savedReply(reply: ServerReply, saved: WatchItem?, fromPill: Boolean): ReplyEdit {
        return ReplyEdit(
            reply.copy(
                status = Protocol.STATUS_DONE,
                text = if (saved == null) ALREADY else LibraryRules.added(saved.title, saved.year),
                cards = emptyList(),
                error = null,
            ),
            hidePanel = fromPill,
        )
    }

    private fun finishAdd(saved: WatchItem?, fromPill: Boolean, spoken: String) {
        say(fromPill, spoken, if (saved == null) ALREADY else LibraryRules.added(saved.title, saved.year), 1_200L)
    }

    private fun offer(name: String, cards: List<ResultCard>, spoken: String) {
        pending = cards
        host.board(
            spoken,
            BOARD_PICK,
            "Какую «$name» добавить?",
            cards.mapIndexed { index, card -> card.copy(openUrl = "$SAVE$index") },
        )
    }

    private fun visibleResults(): List<ResultCard> {
        return session.snapshot().lastOrNull { it.role == "bot" && it.cards.isNotEmpty() }?.cards.orEmpty()
    }

    private fun savePending(index: Int?) {
        val card = index?.let { pending.getOrNull(it) } ?: return
        val saved = store.add(fromCard(card, card.title))
        pending = emptyList()
        host.confirm(if (saved == null) ALREADY else LibraryRules.added(saved.title, saved.year), 1_200L)
    }

    private fun addCurrent(fromPill: Boolean, spoken: String) {
        val shown = LibraryAdd.shown(visibleResults(), LibraryAdd.want(spoken))
        if (shown.isNotEmpty()) {
            addWorks(shown, fromPill, spoken)
            return
        }
        val card = host.card()?.takeIf { usable(it) }
        if (card == null) {
            say(fromPill, spoken, UNKNOWN, 2_000L)
            return
        }
        val saved = store.add(fromCard(card, card.title))
        say(fromPill, spoken, if (saved == null) ALREADY else LibraryRules.added(saved.title, saved.year), 1_200L)
    }

    private fun addWorks(cards: List<ResultCard>, fromPill: Boolean, spoken: String) {
        val saved = cards.mapNotNull { store.add(fromCard(it, it.title)) }
        val text = when {
            saved.isEmpty() -> ALREADY
            saved.size == 1 -> LibraryRules.added(saved.first().title, saved.first().year)
            else -> "⭐ В списке: " + saved.joinToString(", ") { it.title }
        }
        say(fromPill, spoken, text, 1_200L)
    }

    private fun show(spoken: String) {
        if (store.items().isEmpty()) {
            if (LibraryAdd.recommendsWhenEmpty(spoken)) host.recommend(spoken)
            else host.confirm(EMPTY, 2_000L)
            return
        }
        renderWatch(spoken)
    }

    private fun renderWatch(spoken: String) {
        val now = System.currentTimeMillis()
        host.board(
            spoken,
            BOARD_WATCH,
            "Список",
            LibraryCards.watchBoard(store.items(), watchedExpanded, badgeMap(now)),
        )
        boardId = BOARD_WATCH
    }

    private fun badgeMap(now: Long): Map<String, List<String>> {
        return store.items().mapNotNull { item ->
            val key = LibraryRules.normalizeTitle(item.title)
            val labels = store.badge(key, now)
                ?: listOfNotNull(item.packageName?.let { AppSources.shortName(item.kind, it) })
            if (labels.isEmpty()) null else key to labels
        }.toMap()
    }

    private fun pick(spoken: String) {
        val items = store.items()
        if (items.isEmpty()) {
            host.confirm(EMPTY, 2_000L)
            return
        }
        val item = LibraryRules.pickOne(items) { Random.nextInt(it) }
        if (item == null) {
            host.confirm("В списке всё уже просмотрено", 2_000L)
            return
        }
        host.board(spoken, BOARD_PICK, "Открыть", listOf(LibraryCards.suggestion(item)))
        boardId = BOARD_PICK
    }

    private fun remove(title: String, fromPill: Boolean, spoken: String) {
        val item = store.removeTitle(title)
        if (item == null) say(fromPill, spoken, "Нет в списке «${titled(title)}»", 2_000L)
        else {
            say(fromPill, spoken, "Убрал «${item.title}»", 1_200L)
            if (boardId == BOARD_WATCH) renderWatch("")
        }
    }

    private fun watched(title: String, fromPill: Boolean, spoken: String) {
        val item = store.markWatchedTitle(title)
        if (item == null) say(fromPill, spoken, "Нет в списке «${titled(title)}»", 2_000L)
        else {
            say(fromPill, spoken, "«${item.title}» просмотрена", 1_200L)
            if (boardId == BOARD_WATCH) renderWatch("")
        }
    }

    private fun confirmClear(spoken: String) {
        host.board(spoken, BOARD_CONFIRM, "Очистить список?", LibraryCards.confirm(CLEAR_YES, CLEAR_NO))
        boardId = BOARD_CONFIRM
    }

    private fun confirmHistory(spoken: String) {
        host.board(spoken, BOARD_CONFIRM, "Очистить историю?", LibraryCards.confirm(HISTORY_YES, HISTORY_NO))
        boardId = BOARD_CONFIRM
    }

    private fun resumeLatest(
        title: String?,
        fromPill: Boolean,
        spoken: String,
        kind: String? = null,
        latestOnly: Boolean = false,
    ) {
        if (title != null || kind != null) {
            showResume(title, fromPill, spoken, kind, latestOnly)
            return
        }
        val stamp = host.generation()
        jobs.execute {
            val hit = try {
                player.resumePausedOrReopen()
            } catch (_: Exception) {
                ResumeHit.Miss
            }
            main.post {
                if (host.generation() != stamp) return@post
                when (hit) {
                    is ResumeHit.Handled -> {
                        val hold = if (PlayerMessages.slow(hit.message)) 2_000L else 1_200L
                        say(fromPill, spoken, hit.message, hold)
                    }
                    ResumeHit.Miss -> showResume(null, fromPill, spoken, null, false)
                }
            }
        }
    }

    private fun showResume(
        title: String?,
        fromPill: Boolean,
        spoken: String,
        kind: String? = null,
        latestOnly: Boolean = false,
    ) {
        val choice = LibraryRules.resumeChoice(
            store.history(),
            System.currentTimeMillis(),
            title,
            kind,
            latestOnly,
        )
        when (choice) {
            ResumeChoice.None -> say(fromPill, spoken, NOTHING, 2_000L)
            is ResumeChoice.One -> resume(choice.entry, fromPill, spoken)
            is ResumeChoice.Many -> {
                host.board(spoken, BOARD_RESUME, "Продолжить", LibraryCards.resumeRow(choice.entries))
                boardId = BOARD_RESUME
            }
        }
    }

    private fun week(spoken: String) {
        val entries = LibraryRules.weekHistory(store.history(), System.currentTimeMillis())
        if (entries.isEmpty()) {
            host.confirm("На этой неделе пусто", 2_000L)
            return
        }
        host.board(spoken, BOARD_HISTORY, "На этой неделе", LibraryCards.historyBoard(entries))
        boardId = BOARD_HISTORY
    }

    private fun removeHistory(title: String, fromPill: Boolean, spoken: String) {
        val item = store.removeHistoryTitle(title)
        if (item == null) say(fromPill, spoken, "Нет в истории «${titled(title)}»", 2_000L)
        else say(fromPill, spoken, "Убрал «${item.title}» из истории", 1_200L)
    }

    fun showFresh(fromPill: Boolean, spoken: String) {
        val cards = LibraryCards.freshBoard(store.items(), store.history())
        if (cards.isEmpty()) {
            say(fromPill, spoken, "Новых серий нет", 2_000L)
            return
        }
        host.board(spoken, BOARD_NEW, "Новые серии", cards)
        boardId = BOARD_NEW
    }

    fun saveCard(card: ResultCard) {
        if (card.type == "action" || card.type == "section" || card.type == "hint") return
        if (!usable(card)) return
        say(false, "", LibrarySave.add(store, card), 1_200L)
    }

    private fun openWatch(id: String) {
        val item = store.find(id) ?: return
        jobs.execute {
            val opened = try {
                LibraryLaunch.open(context, item)
            } catch (_: Exception) {
                false
            }
            main.post {
                if (opened) {
                    store.clearFresh(id)
                    host.opened()
                } else {
                    host.note("", "Не удалось открыть «${item.title}»")
                }
            }
        }
    }

    private fun resume(entry: HistoryEntry, fromPill: Boolean, spoken: String) {
        if (LibraryLaunch.needsLookup(entry)) {
            lookupStandalone(entry, fromPill, spoken)
            return
        }
        val token = ++resumeGen
        val stamp = host.generation()
        jobs.execute {
            val outcome = try {
                LibraryLaunch.openEntry(context, entry)
            } catch (_: Exception) {
                OpenOutcome(false, entry.title)
            }
            main.post {
                if (token != resumeGen || host.generation() != stamp) return@post
                if (!outcome.opened) {
                    say(fromPill, spoken, "Не удалось открыть «${entry.title}»", 2_000L)
                    return@post
                }
                val shownTitle = LibraryRules.realTitle(outcome.title) ?: entry.title
                if (!LibraryRules.exactTitle(shownTitle, entry.title)) {
                    store.retitleHistory(entry.id, shownTitle, outcome.openUrl)
                }
                store.clearFresh(entry.id)
                val presented = ResumePill.shown(
                    LibraryRules.resumeLabel(shownTitle, entry.positionMs),
                    host.generation(),
                )
                host.confirm(presented.text, presented.hideMs)
                armResume(entry, token, host.generation())
            }
        }
    }

    private fun armResume(entry: HistoryEntry, token: Int, stamp: Int) {
        val deadline = SystemClock.elapsedRealtime() + LibraryRules.RESUME_WAIT_MS
        fun tick() {
            if (token != resumeGen || host.generation() != stamp) return
            jobs.execute {
                val body = try {
                    player.readStatus()
                } catch (_: Exception) {
                    null
                }
                main.post {
                    if (token != resumeGen || host.generation() != stamp) return@post
                    val playing = body != null && body.ok && body.state == "playing" && samePackage(entry, body.packageName)
                    val waiting = SystemClock.elapsedRealtime() < deadline
                    if (playing) {
                        val target = LibraryRules.seekTo(entry.positionMs, body.positionMs ?: 0L)
                        if (target != null) jobs.execute { player.seekAbsolute(target) }
                    } else if (waiting) {
                        host.hold(ResumePill.nextHold(playing = false, waiting = true))
                        main.postDelayed({ tick() }, 1_000L)
                        return@post
                    }
                    host.hold(ResumePill.nextHold(playing = playing, waiting = false))
                }
            }
        }
        main.postDelayed({ tick() }, 1_000L)
    }

    private fun lookupStandalone(entry: HistoryEntry, fromPill: Boolean, spoken: String) {
        val title = LibraryRules.cleanTorrentTitle(entry.title).ifBlank { entry.title.trim() }
        if (title.isBlank()) {
            say(fromPill, spoken, "Не нашёл фильм", 2_000L)
            return
        }
        host.beginSearch("Ищу «$title»")
        val stamp = host.generation()
        val library = LibraryContext.build(store.items(), store.history())
        jobs.execute {
            val cards = try {
                provider.lookupCards(title, library)
            } catch (_: Exception) {
                emptyList()
            }
            main.post {
                if (host.generation() != stamp) return@post
                val card = cards.firstOrNull { it.title.isNotBlank() }
                if (card != null && ContentOpener.open(context, card)) {
                    store.clearFresh(entry.id)
                    val shown = card.title.ifBlank { title }
                    host.confirm(LibraryRules.resumeLabel(shown, entry.positionMs), 1_200L)
                } else {
                    say(fromPill, spoken, "Не нашёл «$title»", 2_000L)
                }
            }
        }
    }

    private fun samePackage(entry: HistoryEntry, packageName: String?): Boolean {
        val wanted = entry.packageName?.takeIf { it.isNotBlank() } ?: return true
        return wanted.equals(packageName, true)
    }

    private fun saveNamed(name: String, year: Int?, fromPill: Boolean, spoken: String) {
        val saved = store.add(blank(name).copy(year = year))
        say(fromPill, spoken, if (saved == null) ALREADY else LibraryRules.added(saved.title, saved.year), 1_200L)
    }

    private fun say(fromPill: Boolean, spoken: String, text: String, holdMs: Long) {
        if (fromPill || !host.panelOpen()) host.confirm(text, holdMs)
        else host.note(spoken, text)
    }

    private fun blank(title: String): WatchItem {
        return WatchItem(
            id = UUID.randomUUID().toString(),
            title = title,
            addedAt = System.currentTimeMillis(),
        )
    }

    private fun fromCard(card: ResultCard, fallback: String): WatchItem {
        return LibrarySave.from(card, fallback)
    }

    private fun usable(card: ResultCard): Boolean {
        if (card.type == "action" || card.type == "section" || card.type == "hint") return false
        val url = card.openUrl.orEmpty()
        if (url.startsWith("library://clear") || url.startsWith("library://history-clear")) return false
        if (url.startsWith("library://toggle") || url.startsWith(SAVE)) return false
        return card.title.isNotBlank()
    }

    private fun titled(raw: String): String {
        val normalized = LibraryRules.normalizeTitle(raw)
        if (normalized.isEmpty()) return raw.trim()
        return normalized.replaceFirstChar { char ->
            if (char.isLowerCase()) char.titlecase(Locale("ru")) else char.toString()
        }
    }

    companion object {
        const val BOARD_WATCH = "library-watch"
        const val BOARD_RESUME = "library-resume"
        const val BOARD_HISTORY = "library-history"
        const val BOARD_PICK = "library-pick"
        const val BOARD_CONFIRM = "library-confirm"
        const val BOARD_NEW = "library-new"
        private const val WATCH = "library://watch/"
        private const val RESUME = "library://resume/"
        private const val SAVE = "library://save/"
        private const val WATCHED = "library://watched/"
        private const val DELETE = "library://delete/"
        private const val TOGGLE = "library://toggle-watched"
        private const val CLEAR_YES = "library://clear-yes"
        private const val CLEAR_NO = "library://clear-no"
        private const val HISTORY_YES = "library://history-clear-yes"
        private const val HISTORY_NO = "library://history-clear-no"
        private const val HISTORY_DELETE = "library://history-delete/"
        private const val ALREADY = "Уже в списке"
        private const val UNKNOWN = "Не понял, что добавить"
        private const val EMPTY = "Список пуст. Скажи «добавь …»"
        private const val NOTHING = "Нечего продолжать"
        private const val CLEARED = "Список очищен"
        private const val HISTORY_CLEARED = "История очищена"
    }
}
