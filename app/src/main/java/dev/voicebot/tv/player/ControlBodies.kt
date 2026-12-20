package dev.voicebot.tv.player

import dev.voicebot.tv.protocol.Json
import dev.voicebot.tv.protocol.ProtocolException

internal data class ControlBody(
    val ok: Boolean,
    val method: String? = null,
    val packageName: String? = null,
    val positionMs: Long? = null,
    val durationMs: Long? = null,
    val state: String? = null,
    val title: String? = null,
    val reason: String? = null,
    val url: String? = null,
    val videoId: String? = null,
    val approx: Boolean = false,
    val capped: Boolean = false,
    val actualDeltaMs: Long? = null,
    val requestedDeltaMs: Long? = null,
)

internal object ControlBodies {
    fun parse(json: String): ControlBody? {
        val root = try {
            Json.parse(json)
        } catch (_: ProtocolException) {
            return null
        }
        if (root !is Map<*, *>) return null
        val map = root.entries.associate { it.key?.toString().orEmpty() to it.value }
        return ControlBody(
            ok = map["ok"] == true,
            method = map["method"] as? String,
            packageName = (map["package"] as? String) ?: (map["packageName"] as? String),
            positionMs = longValue(map["position_ms"]),
            durationMs = longValue(map["duration_ms"]),
            state = map["state"] as? String,
            title = map["title"] as? String,
            reason = map["reason"] as? String,
            url = (map["url"] as? String)
                ?: (map["open_url"] as? String)
                ?: (map["history_url"] as? String)
                ?: (map["watch_url"] as? String),
            videoId = (map["video_id"] as? String) ?: (map["videoId"] as? String),
            approx = map["approx"] == true,
            capped = map["capped"] == true,
            actualDeltaMs = longValue(map["actual_delta_ms"]),
            requestedDeltaMs = longValue(map["requested_delta_ms"]),
        )
    }

    private fun longValue(value: Any?): Long? {
        return when (value) {
            is Long -> value
            is Int -> value.toLong()
            is Double -> value.toLong()
            is String -> value.toLongOrNull()
            else -> null
        }
    }
}
