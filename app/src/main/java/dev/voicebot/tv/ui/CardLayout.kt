package dev.voicebot.tv.ui

/** Fixed poster slots for the vertical result list. Sizes are dp. */
internal object CardLayout {
    const val MAX_RESULTS = 12

    fun posterDp(type: String): Pair<Int, Int> {
        return if (type.trim().equals("film", ignoreCase = true)) 64 to 96 else 112 to 63
    }
}
