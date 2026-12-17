package dev.voicebot.tv.ui

import dev.voicebot.tv.open.OpenPlanner
import dev.voicebot.tv.protocol.ResultCard

/** Which installed app a result row should credit, and the short name if it has no icon. */
internal object AppSources {
    private val GENERIC = setOf("android", "app", "stable", "release", "com", "org", "net", "tv")

    fun packageName(card: ResultCard): String? {
        card.sourcePackage?.takeIf { it.isNotBlank() }?.let { return it }
        if (card.type.trim().equals("youtube", ignoreCase = true)) return OpenPlanner.SMARTTUBE_PACKAGE
        return packageFromIntent(card.openUrl)
    }

    fun packageFromIntent(openUrl: String?): String? {
        val value = openUrl?.trim()?.takeIf { it.startsWith("intent:") } ?: return null
        val match = Regex("(?:^|;)package=([^;]+)").find(value) ?: return null
        return match.groupValues[1].trim().takeIf { it.isNotEmpty() }
    }

    fun shortName(type: String, packageName: String?): String {
        if (packageName != null) {
            if (packageName.contains("smarttube", ignoreCase = true)) return "SmartTube"
            val parts = packageName.split('.').filter { it.isNotBlank() && it.lowercase() !in GENERIC }
            val raw = parts.lastOrNull() ?: packageName.substringAfterLast('.')
            return raw.replaceFirstChar { char ->
                if (char.isLowerCase()) char.titlecase() else char.toString()
            }
        }
        return when (type.trim().lowercase()) {
            "youtube" -> "SmartTube"
            "film" -> "Фильм"
            else -> "Ссылка"
        }
    }
}
