package dev.voicebot.tv.library

import dev.voicebot.tv.player.PlayerCommands
import dev.voicebot.tv.power.PowerCommands

/**
 * A mood, genre, length, or «как X» request. These stay on the bridge.
 * Exact «что посмотреть» and the existing list phrases are not mood.
 */
internal object MoodPhrases {
    fun isMood(raw: String): Boolean {
        if (LibraryCommands.parse(raw) != null) return false
        if (PowerCommands.parse(raw) != null) return false
        if (PlayerCommands.parse(raw) != null) return false
        val text = LibraryCommands.normalize(raw)
        if (text.isEmpty() || text == "что посмотреть") return false
        if (text.startsWith("что посмотреть ")) return true
        if (text.startsWith("что нибудь")) return true
        if (text.startsWith("посоветуй ")) return true
        if (text.startsWith("подбери ")) return true
        if (text.startsWith("хочу что то как") || text.startsWith("хочу что нибудь как")) return true
        if (text.contains(" на вечер")) return true
        if (text.contains("мрачн")) return true
        return false
    }
}
