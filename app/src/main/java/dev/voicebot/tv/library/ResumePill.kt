package dev.voicebot.tv.library

/**
 * A resume confirmation has to schedule its own hide. `confirm` advances the
 * pill generation, so the playback watcher must read the generation afterwards.
 * A zero hold skips the timer, and a watcher still holding the old generation
 * never reaches `hold`, which left «▶ Продолжаю» on screen.
 */
internal object ResumePill {
    const val HIDE_MS = 1_800L
    const val SETTLED_MS = 1_200L

    data class Shown(val text: String, val hideMs: Long, val generation: Int)

    fun shown(text: String, generationBefore: Int): Shown {
        return Shown(text, HIDE_MS, generationBefore + 1)
    }

    /** A hide is armed while playback is still starting, and again once it has settled. */
    fun nextHold(playing: Boolean, waiting: Boolean): Long {
        return if (playing || !waiting) SETTLED_MS else HIDE_MS
    }
}
