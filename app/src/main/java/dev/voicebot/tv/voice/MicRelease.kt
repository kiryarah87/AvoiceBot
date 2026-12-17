package dev.voicebot.tv.voice

/**
 * The trampoline finishes as soon as the microphone foreground type is entered.
 * Waiting for speech keeps the activity in a transition that has not drawn a frame,
 * and SurfaceFlinger then blocks the overlay for about five seconds.
 * [TIMEOUT_MS] still releases it if the microphone type never starts.
 */
internal object MicRelease {
    const val TIMEOUT_MS = 1_500L

    fun shouldFinish(microphoneForeground: Boolean, speechReady: Boolean, elapsedMs: Long): Boolean {
        if (microphoneForeground || speechReady) return true
        return elapsedMs >= TIMEOUT_MS
    }
}
