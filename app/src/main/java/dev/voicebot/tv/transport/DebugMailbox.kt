package dev.voicebot.tv.transport

import dev.voicebot.tv.protocol.ClientMessage
import dev.voicebot.tv.protocol.Protocol
import dev.voicebot.tv.protocol.ProtocolException
import dev.voicebot.tv.protocol.ServerReply
import java.io.File
import java.security.MessageDigest

/**
 * Files the external voiceBot (or an adb session) can read and write
 * without a network service. User messages are appended to outbox.jsonl.
 * A reply replaces inbox.json; a new hash is delivered once.
 */
class DebugMailbox(
    val internalDir: File,
    val externalDir: File?,
    private val log: (String) -> Unit = {},
) {
    private val lock = Any()
    private var lastHash: String? = null
    private var lastFailedHash: String? = null

    fun ensure() {
        internalDir.mkdirs()
        externalDir?.mkdirs()
        if (lastHash == null) {
            val stamp = File(internalDir, STAMP)
            if (stamp.isFile) lastHash = stamp.readText(Charsets.UTF_8).trim().ifEmpty { null }
        }
    }

    fun appendOutbox(message: ClientMessage) {
        val line = Protocol.encodeClient(message)
        synchronized(lock) {
            ensure()
            append(File(internalDir, OUTBOX), line)
            externalDir?.let { dir ->
                try {
                    append(File(dir, OUTBOX), line)
                } catch (error: Exception) {
                    log("OUTBOX external write failed: ${error.message}")
                }
            }
        }
        log("OUTBOX $line")
    }

    fun pollInbox(): ServerReply? {
        val file = newestInbox() ?: return null
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (error: Exception) {
            log("INBOX unreadable ${file.path}: ${error.message}")
            return null
        }
        if (text.isBlank()) return null
        val hash = sha256(text)
        synchronized(lock) {
            if (hash == lastHash || hash == lastFailedHash) return null
        }
        return try {
            val reply = Protocol.parseReply(text)
            synchronized(lock) {
                lastHash = hash
                lastFailedHash = null
                writeStamp(hash)
            }
            log("INBOX $text")
            reply
        } catch (error: ProtocolException) {
            synchronized(lock) { lastFailedHash = hash }
            log("INBOX rejected: ${error.message}")
            null
        }
    }

    fun describe(): String {
        return buildString {
            append("internal ")
            append(internalDir.absolutePath)
            append("\nexternal ")
            append(externalDir?.absolutePath ?: "—")
        }
    }

    private fun newestInbox(): File? {
        return listOfNotNull(
            File(internalDir, INBOX),
            externalDir?.let { File(it, INBOX) },
        ).filter { it.isFile }.maxByOrNull { it.lastModified() }
    }

    private fun append(file: File, line: String) {
        file.parentFile?.mkdirs()
        file.appendText(line + "\n", Charsets.UTF_8)
    }

    private fun writeStamp(hash: String) {
        val stamp = File(internalDir, STAMP)
        stamp.parentFile?.mkdirs()
        stamp.writeText(hash, Charsets.UTF_8)
    }

    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }

    companion object {
        const val OUTBOX = "outbox.jsonl"
        const val INBOX = "inbox.json"
        const val STAMP = "inbox.stamp"
        const val TRANSCRIPT = "transcript.json"
    }
}
