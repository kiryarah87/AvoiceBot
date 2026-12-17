package dev.voicebot.tv.library

import dev.voicebot.tv.transport.HttpTransport
import java.net.HttpURLConnection
import java.net.URL

/** GET http://127.0.0.1:8787/v1/tv/status?ids=… on the local bridge, not the player helper. */
internal object TvStatusClient {
    const val BASE = "http://127.0.0.1:8787/v1/tv/status"

    fun fetch(ids: List<String>): List<TvStatusItem> {
        val clean = ids.filter { id -> id.isNotEmpty() && id.all { it.isDigit() } }.distinct()
        if (clean.isEmpty()) return emptyList()
        val connection = (URL("$BASE?ids=${clean.joinToString(",")}").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", HttpTransport.USER_AGENT)
        }
        try {
            val code = connection.responseCode
            val stream = if (code >= 400) connection.errorStream else connection.inputStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code >= 400) throw java.io.IOException("TV status HTTP $code")
            return TvStatus.parse(text)
        } finally {
            connection.disconnect()
        }
    }

    private const val TIMEOUT_MS = 8_000
}
