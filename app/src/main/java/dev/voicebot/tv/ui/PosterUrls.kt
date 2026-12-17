package dev.voicebot.tv.ui

import java.net.URI

/** Turns bridge poster fields into one http(s) URL, or null when there is nothing to fetch. */
internal object PosterUrls {
    private const val TMDB_HOST = "image.tmdb.org"
    private val imageExt = Regex("""\.(jpg|jpeg|png|webp)$""", RegexOption.IGNORE_CASE)
    private val leadingSize = Regex("""^(?:w\d+|h\d+|original)/""", RegexOption.IGNORE_CASE)
    private val tmdbSize = Regex("""(image\.tmdb\.org/t/p/)([^/]+)(/)""")

    fun resolve(raw: String?, targetPx: Int): String? {
        var text = raw?.trim().orEmpty()
        if (text.isEmpty() || text.equals("null", ignoreCase = true) || text.equals("undefined", ignoreCase = true)) {
            return null
        }
        if (text.startsWith("//")) text = "https:$text"
        if (!text.contains("://")) {
            text = when {
                text.startsWith("$TMDB_HOST/") || text.startsWith("www.$TMDB_HOST/") -> "https://$text"
                imageExt.containsMatchIn(text.substringAfterLast('/')) -> {
                    val path = text.trimStart('/').replace(leadingSize, "")
                    "https://$TMDB_HOST/t/p/${sizeToken(targetPx)}/$path"
                }
                else -> return null
            }
        }
        text = text.replace(" ", "%20")
        val uri = try {
            URI(text)
        } catch (_: Exception) {
            return null
        }
        val host = uri.host ?: return null
        var scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (host.equals(TMDB_HOST, ignoreCase = true)) {
            scheme = "https"
            text = rebuild(scheme, uri)
            text = tmdbSize.replace(text) { match ->
                match.groupValues[1] + sizeToken(targetPx) + match.groupValues[3]
            }
        } else {
            text = rebuild(scheme, uri)
        }
        return text
    }

    fun sizeToken(targetPx: Int): String {
        return when {
            targetPx <= 120 -> "w154"
            targetPx <= 220 -> "w185"
            targetPx <= 400 -> "w342"
            else -> "w500"
        }
    }

    private fun rebuild(scheme: String, uri: URI): String {
        val port = if (uri.port > 0) ":${uri.port}" else ""
        val path = uri.rawPath ?: ""
        val query = if (uri.rawQuery != null) "?${uri.rawQuery}" else ""
        return "$scheme://${uri.host}$port$path$query"
    }
}

/**
 * image.tmdb.org is blocked from Russia, and nmtmdb.duckdns.org answers 400
 * for the posters this box asks for. Lampa/cub mirrors serve the same `/t/p/` path.
 */
internal object PosterMirrors {
    private val preferred = listOf("imagetmdb.cub.red", "imagetmdb.com")
    private val skipOriginal = setOf("image.tmdb.org", "nmtmdb.duckdns.org")
    private val tmdbPath = Regex("""/t/p/([^/]+)/(.+)$""", RegexOption.IGNORE_CASE)

    fun candidates(resolved: String): List<String> {
        val uri = try {
            URI(resolved)
        } catch (_: Exception) {
            return listOf(resolved)
        }
        val path = uri.rawPath ?: return listOf(resolved)
        val match = tmdbPath.find(path) ?: return listOf(resolved)
        val size = match.groupValues[1]
        val file = match.groupValues[2]
        val ordered = LinkedHashSet<String>()
        for (host in preferred) ordered += "https://$host/t/p/$size/$file"
        val host = uri.host?.lowercase()
        if (host != null && host !in skipOriginal && host !in preferred) ordered += resolved
        ordered += "https://image.tmdb.org/t/p/$size/$file"
        return ordered.toList()
    }
}
