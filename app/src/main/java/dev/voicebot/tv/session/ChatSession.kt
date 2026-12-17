package dev.voicebot.tv.session

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.voicebot.tv.R
import dev.voicebot.tv.data.SettingsStore
import dev.voicebot.tv.protocol.ClientMessage
import dev.voicebot.tv.protocol.Protocol
import dev.voicebot.tv.protocol.ProtocolException
import dev.voicebot.tv.protocol.ServerReply
import dev.voicebot.tv.protocol.TranscriptMessage
import dev.voicebot.tv.data.TranscriptStore
import dev.voicebot.tv.transport.BotTransport
import dev.voicebot.tv.transport.DebugMailbox
import dev.voicebot.tv.transport.TransportFactory
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

data class ReplyEdit(
    val reply: ServerReply,
    val hidePanel: Boolean,
)

/** Assistant text from a pending poll. Replaced by the finished reply. */
data class InterimReply(
    val id: String,
    val text: String,
    val progress: String?,
)

class ChatSession(
    private val context: Context,
    private val transcript: TranscriptStore,
    private val mailbox: DebugMailbox,
    private val externalTranscript: File?,
    private val main: Handler,
    private val log: (String) -> Unit,
) {
    var status: String = context.getString(R.string.status_ready)
        private set

    var mode: String = dev.voicebot.tv.data.TransportMode.DEBUG
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val mirror = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "voicebot-transcript").apply { isDaemon = true }
    }
    private val requests = PendingRequests()
    private var pendingListener: ((Boolean) -> Unit)? = null
    private var transport: BotTransport? = null
    private var hidePanelAfterReply = false

    /** One-shot rewrite of the next bridge reply. Used by a title-in-app command. */
    var replyEditor: ((ServerReply) -> ReplyEdit)? = null

    /** Library snapshot attached to every POST /v1/messages. Null omits the field. */
    var contextSource: (() -> dev.voicebot.tv.protocol.ClientContext?)? = null

    /** Live line while the bridge is still pending. Null when that poll had no text. */
    var interim: InterimReply? = null
        private set

    private val transportListener = object : BotTransport.Listener {
        override fun onReply(reply: ServerReply) {
            post { deliver(reply) }
        }

        override fun onPending(reply: ServerReply) {
            post { showInterim(reply) }
        }

        override fun onFailure(messageId: String, reason: String) {
            post { fail(reason) }
        }
    }

    fun start() {
        mailbox.ensure()
        reloadTransport()
    }

    fun reloadTransport() {
        transport?.stop()
        val settings = SettingsStore.read(context)
        mode = settings.transport
        transport = TransportFactory.create(settings, mailbox, log)
        transport?.start(transportListener)
        log("transport=$mode")
        notifyListeners()
    }

    fun setPendingListener(listener: ((Boolean) -> Unit)?) {
        pendingListener = listener
    }

    fun hasPendingRequest(): Boolean = requests.isPending()

    /** @return true while a send is still waiting for a reply */
    fun submitUser(text: String, displayText: String = text): Boolean {
        val trimmed = text.trim()
        val shown = displayText.trim().ifEmpty { trimmed }
        if (trimmed.isEmpty()) {
            setStatus(context.getString(R.string.empty_send))
            return false
        }
        interim = null
        val message = ClientMessage(
            id = UUID.randomUUID().toString(),
            text = trimmed,
            locale = "ru-RU",
            timestamp = System.currentTimeMillis(),
            context = contextSource?.invoke(),
        )
        transcript.add(
            TranscriptMessage(
                id = message.id,
                role = "user",
                text = shown,
                cards = emptyList(),
                timestamp = message.timestamp,
            ),
        )
        mirrorTranscript()
        status = context.getString(R.string.waiting)
        notifyListeners()
        val current = transport
        if (current == null) {
            fail(context.getString(R.string.transport_stopped))
            return false
        }
        beginPending()
        current.send(message)
        return requests.isPending()
    }

    fun showInterim(reply: ServerReply) {
        val next = InterimUpdate.apply(interim, reply)
        if (next == interim) return
        interim = next
        log("PENDING id=${reply.id} progress=${next?.progress ?: "-"}")
        notifyListeners()
    }

    fun deliver(reply: ServerReply) {
        interim = null
        val editor = replyEditor
        replyEditor = null
        val edit = try {
            editor?.invoke(reply)
        } catch (error: Exception) {
            log("Reply editor failed: ${error.message}")
            null
        }
        val shownReply = edit?.reply ?: reply
        hidePanelAfterReply = edit?.hidePanel == true
        val body = when (shownReply.status) {
            Protocol.STATUS_ERROR -> shownReply.error ?: shownReply.text ?: context.getString(R.string.bot_error)
            else -> shownReply.text.orEmpty()
        }
        transcript.add(
            TranscriptMessage(
                id = shownReply.id.ifBlank { UUID.randomUUID().toString() },
                role = "bot",
                text = body,
                cards = shownReply.cards,
                timestamp = System.currentTimeMillis(),
            ),
        )
        mirrorTranscript()
        status = if (shownReply.cards.isNotEmpty()) {
            context.getString(R.string.results_ready, shownReply.cards.size)
        } else {
            context.getString(R.string.status_ready)
        }
        log("REPLY id=${shownReply.id} status=${shownReply.status} cards=${shownReply.cards.size}")
        notifyListeners()
        endPending()
    }

    fun deliverSample(json: String) {
        val reply = try {
            Protocol.parseReply(json)
        } catch (error: ProtocolException) {
            fail(error.message ?: context.getString(R.string.bot_error))
            return
        }
        deliver(reply.copy(id = "sample-" + UUID.randomUUID()))
    }

    /** Replaces the local board with this id and does not talk to the bridge. */
    fun showBoard(spoken: String, id: String, text: String, cards: List<dev.voicebot.tv.protocol.ResultCard>) {
        val now = System.currentTimeMillis()
        if (spoken.isNotBlank()) {
            transcript.add(
                TranscriptMessage(
                    id = UUID.randomUUID().toString(),
                    role = "user",
                    text = spoken.trim(),
                    cards = emptyList(),
                    timestamp = now,
                ),
            )
        }
        transcript.upsertLast(
            TranscriptMessage(
                id = id,
                role = "bot",
                text = text,
                cards = cards,
                timestamp = now + 1,
            ),
        )
        mirrorTranscript()
        status = if (cards.isNotEmpty()) {
            context.getString(R.string.results_ready, cards.size)
        } else {
            context.getString(R.string.status_ready)
        }
        notifyListeners()
    }

    fun consumeHide(): Boolean {
        val hide = hidePanelAfterReply
        hidePanelAfterReply = false
        return hide
    }

    /** A local result: the user's phrase and a bot line, with no bridge request. */
    fun noteExchange(userText: String, botText: String, cards: List<dev.voicebot.tv.protocol.ResultCard>) {
        val now = System.currentTimeMillis()
        if (userText.isNotBlank()) {
            transcript.add(
                TranscriptMessage(
                    id = UUID.randomUUID().toString(),
                    role = "user",
                    text = userText.trim(),
                    cards = emptyList(),
                    timestamp = now,
                ),
            )
        }
        transcript.add(
            TranscriptMessage(
                id = UUID.randomUUID().toString(),
                role = "bot",
                text = botText,
                cards = cards,
                timestamp = now + 1,
            ),
        )
        mirrorTranscript()
        status = if (cards.isNotEmpty()) {
            context.getString(R.string.results_ready, cards.size)
        } else {
            context.getString(R.string.status_ready)
        }
        notifyListeners()
    }

    fun fail(reason: String) {
        interim = null
        replyEditor = null
        hidePanelAfterReply = false
        log("FAIL $reason")
        transcript.add(
            TranscriptMessage(
                id = UUID.randomUUID().toString(),
                role = "bot",
                text = reason,
                cards = emptyList(),
                timestamp = System.currentTimeMillis(),
            ),
        )
        mirrorTranscript()
        status = reason
        notifyListeners()
        endPending()
    }

    fun setStatus(text: String) {
        status = text
        notifyListeners()
    }

    fun snapshot(): List<TranscriptMessage> = transcript.snapshot()

    /** Rewrites the transcript when messages are past 200 or 30 days. Returns bytes freed. */
    fun trimStored(now: Long): Long {
        val before = if (transcript.file.isFile) transcript.file.length() else 0L
        if (!transcript.trim(now)) return 0L
        val target = externalTranscript
        if (target != null) {
            try {
                target.parentFile?.mkdirs()
                transcript.file.copyTo(target, overwrite = true)
            } catch (error: Exception) {
                log("transcript mirror failed: ${error.message}")
            }
        }
        val after = if (transcript.file.isFile) transcript.file.length() else 0L
        return (before - after).coerceAtLeast(0L)
    }

    fun debugPaths(): String = mailbox.describe()

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun beginPending() {
        if (requests.begin()) pendingListener?.invoke(true)
    }

    private fun endPending() {
        if (requests.end()) pendingListener?.invoke(false)
    }

    private fun mirrorTranscript() {
        val target = externalTranscript ?: return
        val source = transcript.file
        mirror.execute {
            try {
                if (!source.isFile) return@execute
                target.parentFile?.mkdirs()
                source.copyTo(target, overwrite = true)
            } catch (error: Exception) {
                log("transcript mirror failed: ${error.message}")
            }
        }
    }

    private fun notifyListeners() {
        if (Looper.myLooper() == main.looper) {
            listeners.forEach { it.invoke() }
        } else {
            main.post { listeners.forEach { it.invoke() } }
        }
    }

    private fun post(block: () -> Unit) {
        if (Looper.myLooper() == main.looper) block() else main.post(block)
    }
}
