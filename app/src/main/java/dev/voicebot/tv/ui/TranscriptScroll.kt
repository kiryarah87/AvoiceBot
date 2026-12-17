package dev.voicebot.tv.ui

/** Where the transcript should sit so the first visible line is not cut off. */
internal object TranscriptScroll {
    fun offset(viewport: Int, content: Int, latestTop: Int): Int {
        if (viewport <= 0 || content <= viewport) return 0
        val max = content - viewport
        return latestTop.coerceIn(0, max)
    }
}
