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
            while (messages.size > MAX) messages.removeAt(0)
            saveLocked()
        }
    }

    fun upsertLast(message: TranscriptMessage) {
        synchronized(lock) {
            val index = messages.indexOfFirst { it.id == message.id }
            if (index >= 0) messages.removeAt(index)
            messages += message
            while (messages.size > MAX) messages.removeAt(0)
            saveLocked()
        }
    }

    private fun load() {
        if (!file.isFile) return
        try {
            val parsed = Protocol.parseTranscript(file.readText(Charsets.UTF_8))
            synchronized(lock) {
                messages.clear()
                messages.addAll(parsed.takeLast(MAX))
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
        file.parentFile?.mkdirs()
        val payload = Protocol.encodeTranscript(messages)
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(payload, Charsets.UTF_8)
        if (file.exists() && !file.delete()) {
            file.writeText(payload, Charsets.UTF_8)
            tmp.delete()
            return
        }
        if (!tmp.renameTo(file)) {
            file.writeText(payload, Charsets.UTF_8)
            tmp.delete()
        }
    }

    companion object {
        private const val MAX = 200
    }
}
