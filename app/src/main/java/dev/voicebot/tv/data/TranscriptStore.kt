package dev.voicebot.tv.data

import dev.voicebot.tv.protocol.Protocol
import dev.voicebot.tv.protocol.ProtocolException
import dev.voicebot.tv.protocol.TranscriptMessage
import java.io.File

class TranscriptStore(
    val file: File,
    private val log: (String) -> Unit = {},
) {
    private val messages = mutableListOf<TranscriptMessage>()
    private val lock = Any()

    init {
        load()
    }

    fun snapshot(): List<TranscriptMessage> = synchronized(lock) { messages.toList() }

    fun add(message: TranscriptMessage) {
        synchronized(lock) {
            messages += message
            while (messages.size > StorageTrim.MAX_MESSAGES) messages.removeAt(0)
            saveLocked()
        }
    }

    fun upsertLast(message: TranscriptMessage) {
        synchronized(lock) {
            val index = messages.indexOfFirst { it.id == message.id }
            if (index >= 0) messages.removeAt(index)
            messages += message
            while (messages.size > StorageTrim.MAX_MESSAGES) messages.removeAt(0)
            saveLocked()
        }
    }

    /** Drops messages outside the last 200 or the last 30 days, whichever set is smaller. */
    fun trim(now: Long): Boolean {
        synchronized(lock) {
            val keep = StorageTrim.chatIndexes(messages.map { it.timestamp }, now)
            val next = keep.map { messages[it] }
            if (next == messages.toList()) return false
            messages.clear()
            messages.addAll(next)
            saveLocked()
            return true
        }
    }

    private fun load() {
        if (!file.isFile) return
        try {
            val parsed = Protocol.parseTranscript(file.readText(Charsets.UTF_8))
            synchronized(lock) {
                messages.clear()
                messages.addAll(parsed.takeLast(StorageTrim.MAX_MESSAGES))
            }
        } catch (error: ProtocolException) {
            log("transcript rejected: ${error.message}")
            val broken = File(file.parentFile, "transcript.bad")
            file.renameTo(broken)
        } catch (error: Exception) {
            log("transcript unreadable: ${error.message}")
        }
    }

    private fun saveLocked() {
        val payload = Protocol.encodeTranscript(messages).toByteArray(Charsets.UTF_8)
        DurableFile.write(file, payload)
    }
}
