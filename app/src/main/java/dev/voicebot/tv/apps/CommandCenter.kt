package dev.voicebot.tv.apps

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.voicebot.tv.Logx
import dev.voicebot.tv.R
import dev.voicebot.tv.data.SettingsStore
import dev.voicebot.tv.open.ContentOpener
import dev.voicebot.tv.protocol.Protocol
import dev.voicebot.tv.protocol.ResultCard
import dev.voicebot.tv.protocol.ServerReply
import dev.voicebot.tv.session.ChatSession
import dev.voicebot.tv.session.ReplyEdit
import java.util.Locale

/**
 * Handles an utterance before the bridge. A plain open-app command never
 * leaves the device. A title aimed at an app is searched, then the matching
 * card is opened.
 */
class CommandCenter(
    private val context: Context,
    private val session: ChatSession,
    private val catalog: AppCatalog,
    private val onShowChoices: () -> Unit,
    private val onOpened: () -> Unit,
    private val onNarrate: (text: String, searching: Boolean) -> Unit = { _, _ -> },
    private val onFailed: () -> Unit = {},
) {
    private val launcher = AppLauncher(context)
    private val main = Handler(Looper.getMainLooper())
    private var directed: CommandDecision.InApp? = null
    private var commandGen = 0

    /**
     * @param onForward runs later, on the main thread, when a background
     * `/apps` lookup still cannot name the app. The bridge must not also
     * receive [text] until then.
     * @return true when this call consumed [text]
     */
    fun handle(text: String, onForward: () -> Unit = {}): Boolean {
        val gen = ++commandGen
        val rules = AliasTable.resolve(SettingsStore.read(context).appAliases)
        val local = catalog.installed()
        val decision = AppCommands.decide(text, local, rules)
        if (decision is CommandDecision.Forward && decision.reason == "target-unresolved" && !catalog.providersFresh()) {
            onNarrate(context.getString(R.string.pill_searching), true)
            catalog.fetchProviders {
                main.post {
                    if (gen != commandGen) return@post
                    val merged = catalog.mergeProviders(local)
                    val next = if (merged.size != local.size) {
                        AppCommands.decide(text, merged, rules)
                    } else {
                        decision
                    }
                    if (!dispatch(text, next)) onForward()
                }
            }
            return true
        }
        val resolved = if (decision is CommandDecision.Forward && decision.reason == "target-unresolved") {
            val merged = catalog.mergeProviders(local)
            if (merged.size != local.size) AppCommands.decide(text, merged, rules) else decision
        } else {
            decision
        }
        return dispatch(text, resolved)
    }

    private fun dispatch(text: String, decision: CommandDecision): Boolean {
        logDecision(decision)
        return when (decision) {
            is CommandDecision.Forward -> false
            is CommandDecision.Launch -> openNow(text, decision)
            is CommandDecision.Choices -> showChoices(text, decision)
            is CommandDecision.InApp -> searchInApp(text, decision)
        }
    }

    private fun openNow(spoken: String, decision: CommandDecision.Launch): Boolean {
        val via = launcher.openPackage(decision.app.packageName)
        Log.i(
            Logx.TAG,
            "App chosen package=${decision.app.packageName} label=${decision.app.label} " +
                "score=${score(decision.score)} via=$via",
        )
        if (via == "failed") {
            val message = context.getString(
                R.string.app_not_found,
                decision.query.ifBlank { decision.app.label },
            )
            session.noteExchange(spoken, message, emptyList())
            onNarrate(message, false)
            onFailed()
            return true
        }
        val message = context.getString(R.string.opening_app, decision.app.label)
        session.noteExchange(spoken, message, emptyList())
        onNarrate(message, false)
        onOpened()
        return true
    }

    private fun showChoices(spoken: String, decision: CommandDecision.Choices): Boolean {
        val message = if (decision.missing) {
            context.getString(R.string.app_not_found, decision.query)
        } else {
            context.getString(R.string.app_which)
        }
        val cards = decision.candidates.map { candidate ->
            ResultCard(
                type = "app",
                title = candidate.app.label,
                sourcePackage = candidate.app.packageName,
                openUrl = "app://${candidate.app.packageName}",
            )
        }
        session.noteExchange(spoken, message, cards)
        onShowChoices()
        return true
    }

    private fun searchInApp(spoken: String, decision: CommandDecision.InApp): Boolean {
        directed = decision
        onNarrate(context.getString(R.string.search_in_app, decision.rawTitle, decision.app.label), true)
        session.replyEditor = { reply -> editReply(reply) }
        val sent = session.submitUser(decision.bridgeText, spoken)
        if (!sent) {
            session.replyEditor = null
            directed = null
            onFailed()
        }
        Log.i(
            Logx.TAG,
            "App chosen package=${decision.app.packageName} label=${decision.app.label} " +
                "title=${decision.rawTitle} normalized=${decision.normalizedTitle} " +
                "year=${decision.year ?: "-"} bridge=${decision.bridgeText}",
        )
        return true
    }

    private fun editReply(reply: ServerReply): ReplyEdit {
        val target = directed
        directed = null
        if (target == null) return ReplyEdit(reply, hidePanel = false)
        val picked = CardPick.pick(
            cards = reply.cards,
            targetPackage = target.app.packageName,
            rawTitle = target.rawTitle,
            normalizedTitle = target.normalizedTitle,
            yearValue = target.year,
            youtube = target.youtube,
        )
        if (picked != null && ContentOpener.open(context, picked.card)) {
            Log.i(
                Logx.TAG,
                "App reply pick package=${target.app.packageName} title=${picked.card.title} " +
                    "score=${score(picked.score)} opened=true via=card",
            )
            return ReplyEdit(
                reply.copy(
                    status = Protocol.STATUS_DONE,
                    text = context.getString(R.string.opening_app, picked.card.title),
                    cards = listOf(picked.card),
                    error = null,
                ),
                hidePanel = true,
            )
        }
        if (picked != null) {
            Log.i(
                Logx.TAG,
                "App reply pick package=${target.app.packageName} title=${picked.card.title} " +
                    "score=${score(picked.score)} opened=false via=card",
            )
        }
        val via = launcher.searchInApp(target.app.packageName, target.rawTitle)
        Log.i(
            Logx.TAG,
            "App search fallback package=${target.app.packageName} title=${target.rawTitle} via=$via",
        )
        if (via.startsWith("action-search") || via.startsWith("view")) {
            return ReplyEdit(
                reply.copy(
                    status = Protocol.STATUS_DONE,
                    text = context.getString(R.string.opening_app, target.rawTitle),
                    cards = emptyList(),
                    error = null,
                ),
                hidePanel = true,
            )
        }
        val others = CardPick.others(reply.cards, target.app.packageName, target.youtube)
        val names = others.joinToString(", ") { it.title }
        val message = if (names.isBlank()) {
            context.getString(R.string.search_unsupported_empty, target.app.label)
        } else {
            context.getString(R.string.search_unsupported, target.app.label, names)
        }
        return ReplyEdit(
            reply.copy(status = Protocol.STATUS_DONE, text = message, cards = others, error = null),
            hidePanel = false,
        )
    }

    private fun logDecision(decision: CommandDecision) {
        val kind = when (decision) {
            is CommandDecision.Launch -> "launch query=${decision.query}"
            is CommandDecision.Choices -> "choices missing=${decision.missing} query=${decision.query}"
            is CommandDecision.Forward -> "forward reason=${decision.reason}"
            is CommandDecision.InApp -> "in-app title=${decision.rawTitle} app=${decision.app.label}"
        }
        Log.i(Logx.TAG, "App command parsed kind=$kind")
        if (decision.candidates.isEmpty()) return
        Log.i(
            Logx.TAG,
            "App candidates " + decision.candidates.joinToString(" ") {
                "${it.app.label}=${score(it.score)}/${it.app.packageName}"
            },
        )
    }

    private fun score(value: Double): String = String.format(Locale.US, "%.2f", value)
}
