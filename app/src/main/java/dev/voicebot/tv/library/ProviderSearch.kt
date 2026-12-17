package dev.voicebot.tv.library

import android.content.Context
import android.util.Log
import dev.voicebot.tv.Logx
import dev.voicebot.tv.data.SettingsStore
import dev.voicebot.tv.data.TransportMode
import dev.voicebot.tv.protocol.ClientContext
import dev.voicebot.tv.protocol.ClientMessage
import dev.voicebot.tv.protocol.Protocol
import dev.voicebot.tv.protocol.ProtocolException
import dev.voicebot.tv.protocol.ResultCard
import dev.voicebot.tv.protocol.ServerReply
import dev.voicebot.tv.transport.HttpTransport
import dev.voicebot.tv.transport.HttpUrls
import dev.voicebot.tv.ui.AppSources
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * A short bridge lookup for watchlist badges. It does not use the shared
 * client, so it cannot stall the user's 75 second poll.
 */
internal class ProviderSearch(private val context: Context) {
    fun canSearch(): Boolean {
        val settings = SettingsStore.read(context)
        return settings.transport == TransportMode.HTTP && settings.httpBaseUrl.isNotBlank()
    }

    fun lookup(title: String, library: ClientContext? = null): List<String> {
        return lookupCards(title, library).mapNotNull { labelOf(it) }.distinct().take(3)
    }

    fun lookupCards(title: String, library: ClientContext? = null): List<ResultCard> {
        if (title.isBlank() || !canSearch()) return emptyList()
        val settings = SettingsStore.read(context)
        return try {
            val reply = exchange(settings.httpBaseUrl, settings.httpToken, title, library)
            if (reply.status != Protocol.STATUS_DONE) emptyList()
            else reply.cards.filter { labelOf(it) != null }.take(3)
        } catch (error: Exception) {
            Log.i(Logx.TAG, "Provider badge lookup skipped: ${error.javaClass.simpleName}")
            emptyList()
        }
    }

    private fun exchange(base: String, token: String, title: String, library: ClientContext?): ServerReply {
        val id = UUID.randomUUID().toString()
        val deadline = System.nanoTime() + BUDGET_NS
        val body = Protocol.encodeClient(
            ClientMessage(id, title, "ru-RU", System.currentTimeMillis(), library),
        )
        val posted = call("POST", HttpUrls.postUrl(base), body, token, deadline)
        var reply = interpret(posted, id)
        while (reply.status == Protocol.STATUS_PENDING && System.nanoTime() < deadline) {
            val pause = 400L.coerceAtMost(remainingMs(deadline))
            if (pause <= 0L) break
            Thread.sleep(pause)
            val polled = call("GET", HttpUrls.getUrl(base, id), null, token, deadline)
            reply = interpret(polled, id)
        }
        return reply
    }

    private fun call(method: String, url: String, body: String?, token: String, deadline: Long): Pair<Int, String> {
        val budget = remainingMs(deadline).toInt().coerceIn(250, 1_200)
        val payload = body?.toByteArray(Charsets.UTF_8)
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = budget
            readTimeout = budget
            instanceFollowRedirects = false
            useCaches = false
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Connection", "close")
            setRequestProperty("User-Agent", HttpTransport.USER_AGENT)
            if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer $token")
            if (payload != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (payload != null) connection.outputStream.use { it.write(payload) }
            val code = connection.responseCode
            val stream = if (code >= 400) connection.errorStream else connection.inputStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            return code to text
        } finally {
            connection.disconnect()
        }
    }

    private fun interpret(response: Pair<Int, String>, id: String): ServerReply {
        val (code, body) = response
        if (code == 204 || body.isBlank() || code == 404) {
            return ServerReply(id = id, status = Protocol.STATUS_PENDING)
        }
        if (code >= 400) throw ProtocolException("HTTP $code")
        return Protocol.parseReply(body)
    }

    private fun remainingMs(deadline: Long): Long {
        return ((deadline - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
    }

    private fun labelOf(card: ResultCard): String? {
        val pkg = AppSources.packageName(card)
        if (pkg == null && !card.type.equals(KIND_YOUTUBE, true)) return null
        return AppSources.shortName(card.type, pkg)
    }

    companion object {
        private const val BUDGET_NS = 4_000_000_000L
    }
}
