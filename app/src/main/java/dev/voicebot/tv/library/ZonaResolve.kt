package dev.voicebot.tv.library

import android.os.Looper
import android.util.Log
import dev.voicebot.tv.Logx
import dev.voicebot.tv.open.OpenPlanner
import dev.voicebot.tv.player.PlayerControl
import dev.voicebot.tv.protocol.Json
import dev.voicebot.tv.protocol.ProtocolException
import dev.voicebot.tv.transport.HttpTransport
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Asks the local helper for a Zona movie page when a saved row has no open URL.
 * A hit is `https://mobi.zona/movie/<id>`, opened with ACTION_VIEW in mobi.zona.
 */
internal object ZonaResolve {
    const val PATH = "/zona/resolve"
    const val TIMEOUT_MS = 1_500

    fun lookup(
        title: String,
        base: String = PlayerControl.DEFAULT_BASE,
        fetch: ((String) -> String?)? = null,
    ): String? {
        val named = title.trim()
        if (named.isEmpty()) return null
        val body = try {
            if (fetch != null) {
                fetch(endpoint(base, named))
            } else {
                if (onMainThread()) {
                    Log.i(Logx.TAG, "Zona resolve skipped on the main thread")
                    return null
                }
                http(endpoint(base, named))
            }
        } catch (error: Exception) {
            Log.i(Logx.TAG, "Zona resolve failed: ${error.message}")
            null
        } ?: return null
        return parse(body)
    }

    fun endpoint(base: String, title: String): String {
        val query = URLEncoder.encode(title, StandardCharsets.UTF_8.name()).replace("+", "%20")
        return base.trimEnd('/') + PATH + "?title=" + query
    }

    fun parse(json: String): String? {
        val root = try {
            Json.parse(json)
        } catch (_: ProtocolException) {
            return null
        }
        val map = (root as? Map<*, *>)?.entries
            ?.associate { (it.key as? String).orEmpty() to it.value }
            ?: return null
        if (map.containsKey("ok") && map["ok"] != true) return null
        val raw = (map["url"] as? String) ?: (map["open_url"] as? String) ?: return null
        return OpenPlanner.zonaMovie(raw)
    }

    private fun http(url: String): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", HttpTransport.USER_AGENT)
        }
        return try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                Log.i(Logx.TAG, "Zona resolve HTTP $code")
                null
            } else {
                text
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun onMainThread(): Boolean {
        return try {
            Looper.myLooper() != null && Looper.myLooper() == Looper.getMainLooper()
        } catch (_: Exception) {
            false
        }
    }
}
