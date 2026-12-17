package dev.voicebot.tv.debug

import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import dev.voicebot.tv.Actions
import dev.voicebot.tv.Logx
import dev.voicebot.tv.protocol.Protocol
import dev.voicebot.tv.protocol.ServerReply
import java.io.File
import java.io.IOException
import java.util.UUID

/** Reads debug-bridge extras. The receiver does not call this; the foreground service does. */
internal object DebugCommands {
    fun readReply(context: Context, intent: Intent): ServerReply? {
        val json = intent.getStringExtra(Actions.EXTRA_REPLY_JSON)?.takeIf { it.isNotBlank() }
            ?: decodeBase64(intent.getStringExtra(Actions.EXTRA_REPLY_B64))
            ?: readAllowedFile(context, intent.getStringExtra(Actions.EXTRA_FILE))
        if (json != null) return Protocol.parseReply(json)
        val text = intent.getStringExtra(Actions.EXTRA_TEXT)
        val cardsJson = intent.getStringExtra(Actions.EXTRA_CARDS_JSON)
        if (text == null && cardsJson.isNullOrBlank()) return null
        val cards = if (cardsJson.isNullOrBlank()) emptyList() else Protocol.parseCards(cardsJson)
        val id = intent.getStringExtra(Actions.EXTRA_ID) ?: UUID.randomUUID().toString()
        return ServerReply(id = id, status = Protocol.STATUS_DONE, text = text, cards = cards)
    }

    fun readSample(context: Context): String {
        return context.assets.open("sample-reply.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private fun decodeBase64(value: String?): String? {
        if (value.isNullOrBlank()) return null
        return try {
            String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8)
        } catch (error: IllegalArgumentException) {
            Log.w(Logx.TAG, "INJECT_REPLY reply_b64 is not base64: ${error.message}")
            null
        }
    }

    private fun readAllowedFile(context: Context, path: String?): String? {
        if (path.isNullOrBlank()) return null
        val canonical = try {
            File(path).canonicalFile
        } catch (_: IOException) {
            null
        } ?: return null
        val roots = listOfNotNull(context.filesDir, context.getExternalFilesDir(null)).map { it.canonicalFile }
        val allowed = roots.any { root ->
            canonical.path == root.path || canonical.path.startsWith(root.path + File.separator)
        }
        if (!allowed || !canonical.isFile || !canonical.canRead()) {
            Log.w(Logx.TAG, "INJECT_REPLY file is outside app storage or unreadable: $path")
            return null
        }
        return canonical.readText(Charsets.UTF_8)
    }
}
