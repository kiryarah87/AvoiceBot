package dev.voicebot.tv.open

import dev.voicebot.tv.protocol.ResultCard
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

data class OpenAttempt(
    val uri: String,
    val packageName: String?,
)

data class OpenPlan(
    val attempts: List<OpenAttempt>,
)

sealed class CardLaunch {
    data class IntentUri(val uri: String) : CardLaunch()
    data class Views(val plan: OpenPlan) : CardLaunch()
}

object OpenPlanner {
    const val SMARTTUBE_PACKAGE = "org.smarttube.stable"
    private val SAFE_VIDEO_ID = Regex("^[A-Za-z0-9_-]{1,64}$")

    /**
     * An openUrl that starts with "intent:" is launched with Intent.parseUri.
     * http(s) and custom schemes stay on the view plan, including SmartTube.
     */
    fun launch(card: ResultCard): CardLaunch? {
        val intent = intentUri(card.openUrl)
        if (intent != null) return CardLaunch.IntentUri(intent)
        val plan = plan(card) ?: return null
        return CardLaunch.Views(plan)
    }

    fun intentUri(openUrl: String?): String? {
        val value = openUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return value.takeIf { it.startsWith("intent:") }
    }

    fun plan(card: ResultCard): OpenPlan? {
        val type = card.type.trim().lowercase()
        if (type == "film") {
            return viewOnly(card.openUrl)
        }
        val videoId = card.videoId?.trim()?.takeIf { it.isNotEmpty() }
            ?: card.openUrl?.let(::extractYoutubeId)
        if (type == "youtube" || videoId != null) {
            val watch = if (videoId != null) {
                "https://www.youtube.com/watch?v=${encode(videoId)}"
            } else {
                card.openUrl?.trim()?.takeIf { it.isNotEmpty() }
            } ?: return null
            val attempts = mutableListOf<OpenAttempt>()
            attempts += OpenAttempt(watch, SMARTTUBE_PACKAGE)
            if (videoId != null && SAFE_VIDEO_ID.matches(videoId)) {
                attempts += OpenAttempt("vnd.youtube:$videoId", SMARTTUBE_PACKAGE)
            }
            attempts += OpenAttempt(watch, null)
            return OpenPlan(attempts)
        }
        return viewOnly(card.openUrl)
    }

    fun extractYoutubeId(url: String): String? {
        val uri = try {
            URI(url.trim())
        } catch (_: Exception) {
            return null
        }
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
        if (host == "youtu.be") {
            val id = uri.path.orEmpty().trim('/').substringBefore('/').substringBefore('?')
            return id.takeIf { it.isNotEmpty() }
        }
        val youtube = host == "youtube.com" ||
            host == "youtube-nocookie.com" ||
            host.endsWith(".youtube.com")
        if (!youtube) return null
        val parts = uri.path.orEmpty().split('/').filter { it.isNotEmpty() }
        if (parts.size >= 2 && parts[0] in setOf("shorts", "embed", "live", "v")) {
            return parts[1].takeIf { it.isNotEmpty() }
        }
        val query = uri.rawQuery ?: return null
        for (piece in query.split('&')) {
            val eq = piece.indexOf('=')
            if (eq <= 0) continue
            if (piece.substring(0, eq) != "v") continue
            val decoded = URLDecoder.decode(piece.substring(eq + 1), StandardCharsets.UTF_8)
            return decoded.takeIf { it.isNotEmpty() }
        }
        return null
    }

    private fun viewOnly(url: String?): OpenPlan? {
        val value = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return OpenPlan(listOf(OpenAttempt(value, null)))
    }

    private fun encode(id: String): String {
        return URLEncoder.encode(id, StandardCharsets.UTF_8).replace("+", "%20")
    }
}
