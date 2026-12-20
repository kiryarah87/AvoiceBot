package dev.voicebot.tv.library

import android.os.Looper
import android.util.Log
import dev.voicebot.tv.Logx
import dev.voicebot.tv.player.PlayerControl
import dev.voicebot.tv.protocol.Json
import dev.voicebot.tv.protocol.ProtocolException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** A video SmartTube already has in its own watch history, found by title. */
internal data class ResolvedVideo(
    val videoId: String,
    val title: String? = null,
    val positionMs: Long? = null,
    val durationMs: Long? = null,
)

/**
 * Asks the local VbSearch daemon which YouTube video a SmartTube title was.
 * The box keeps that history; voiceBot only needs the 11-character id.
 */
internal object HistoryResolve {
    const val PATH = "/history/resolve"
    const val TIMEOUT_MS = 2_000

    fun lookup(
        title: String,
        base: String = PlayerControl.DEFAULT_BASE,
        fetch: ((String) -> String?)? = null,
    ): ResolvedVideo? {
        val named = title.trim()
        if (named.isEmpty()) return null
        return request(endpoint(base, named), fetch)
    }

    fun lookupVideo(
        videoId: String,
        base: String = PlayerControl.DEFAULT_BASE,
        fetch: ((String) -> String?)? = null,
    ): ResolvedVideo? {
        if (LibraryRules.youtubeId(videoId) == null) return null
        return request(endpointVideo(base, videoId.trim()), fetch)
    }

    fun endpoint(base: String, title: String): String {
        val query = URLEncoder.encode(title, StandardCharsets.UTF_8.name()).replace("+", "%20")
        return base.trimEnd('/') + PATH + "?title=" + query
    }

    fun endpointVideo(base: String, videoId: String): String {
        val query = URLEncoder.encode(videoId, StandardCharsets.UTF_8.name()).replace("+", "%20")
        return base.trimEnd('/') + PATH + "?video_id=" + query
    }

    private fun request(url: String, fetch: ((String) -> String?)?): ResolvedVideo? {
        val body = try {
            if (fetch != null) {
                fetch(url)
            } else {
                if (onMainThread()) {
                    Log.i(Logx.TAG, "History resolve skipped on the main thread")
                    return null
                }
                http(url)
            }
        } catch (error: Exception) {
            Log.i(Logx.TAG, "History resolve failed: ${error.message}")
            null
        } ?: return null
        return parse(body)
    }

    fun parse(json: String): ResolvedVideo? {
        val root = try {
            Json.parse(json)
        } catch (_: ProtocolException) {
            return null
        }
        val map = (root as? Map<*, *>)?.entries
            ?.associate { (it.key as? String).orEmpty() to it.value }
            ?: return null
        if (map["ok"] != true) return null
        val id = (map["video_id"] as? String)?.trim() ?: return null
        val watch = LibraryRules.youtubeWatch(id) ?: return null
        val videoId = watch.substringAfter("v=")
        return ResolvedVideo(
            videoId = videoId,
            title = (map["title"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
            positionMs = longValue(map["position_ms"]),
            durationMs = longValue(map["duration_ms"]),
        )
    }

    private fun http(url: String): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Accept", "application/json")
        }
        return try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                Log.i(Logx.TAG, "History resolve HTTP $code")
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

    private fun longValue(value: Any?): Long? = when (value) {
        is Long -> value
        is Int -> value.toLong()
        is Double -> value.toLong()
        is String -> value.toLongOrNull()
        else -> null
    }
}
