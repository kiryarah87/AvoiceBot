package dev.voicebot.tv.transport

import android.os.FileObserver
import android.util.Log
import dev.voicebot.tv.Logx
import dev.voicebot.tv.protocol.ClientMessage
import java.io.File

/**
 * Watches inbox.json. The thread sleeps until a command is sent, then checks
 * for a reply for [ACTIVE_MS]. It does not poll while the chat is idle.
 */
class DebugFileTransport(
    private val mailbox: DebugMailbox,
) : BotTransport {
    @Volatile
    private var running = false

    @Volatile
    private var armedUntil = 0L

    private var listener: BotTransport.Listener? = null
    private var thread: Thread? = null
    private val watchers = mutableListOf<FileObserver>()
    private val gate = Object()

    override fun start(listener: BotTransport.Listener) {
        this.listener = listener
        mailbox.ensure()
        running = true
        watch(mailbox.internalDir)
        mailbox.externalDir?.let { watch(it) }
        deliverOnce()
        Log.i(Logx.TAG, "Inbox watch started. No poll while idle.")
        thread = Thread({
            while (running) {
                if (System.currentTimeMillis() < armedUntil) {
                    deliverOnce()
                    val slice = (armedUntil - System.currentTimeMillis()).coerceIn(50L, POLL_MS)
                    try {
                        Thread.sleep(slice)
                    } catch (_: InterruptedException) {
                        break
                    }
                } else {
                    synchronized(gate) {
                        while (running && System.currentTimeMillis() >= armedUntil) {
                            try {
                                gate.wait()
                            } catch (_: InterruptedException) {
                                return@Thread
                            }
                        }
                    }
                }
            }
        }, "voicebot-inbox").apply {
            isDaemon = true
            start()
        }
    }

    override fun stop() {
        running = false
        armedUntil = 0L
        synchronized(gate) { gate.notifyAll() }
        thread?.interrupt()
        thread = null
        watchers.forEach { watcher ->
            try {
                watcher.stopWatching()
            } catch (_: Exception) {
            }
        }
        watchers.clear()
        listener = null
    }

    override fun send(message: ClientMessage) {
        mailbox.appendOutbox(message)
        armedUntil = System.currentTimeMillis() + ACTIVE_MS
        synchronized(gate) { gate.notifyAll() }
    }

    private fun watch(dir: File) {
        if (!dir.isDirectory) return
        @Suppress("DEPRECATION")
        val observer = object : FileObserver(dir.absolutePath) {
            override fun onEvent(event: Int, path: String?) {
                if (!running) return
                if (path != null && path != DebugMailbox.INBOX) return
                val kind = event and ALL_EVENTS
                if (kind != CLOSE_WRITE && kind != MOVED_TO && kind != CREATE && kind != MODIFY) return
                deliverOnce()
            }
        }
        try {
            observer.startWatching()
            watchers += observer
        } catch (error: Exception) {
            Log.w(Logx.TAG, "Inbox watch failed for ${dir.absolutePath}", error)
        }
    }

    private fun deliverOnce() {
        val reply = try {
            mailbox.pollInbox()
        } catch (_: Exception) {
            null
        } ?: return
        listener?.onReply(reply)
        armedUntil = 0L
    }

    companion object {
        private const val POLL_MS = 700L
        private const val ACTIVE_MS = 90_000L
    }
}
