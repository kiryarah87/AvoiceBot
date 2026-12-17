package dev.voicebot.tv.speech

/**
 * Silence stays on the recognizer that is already listening and ends there.
 * A warm binder that returns a real network or server error is destroyed and
 * tried once more, still on that same service. A broken binding hops once.
 */
internal object SpeechRetry {
    const val ATTEMPT_LIMIT_MS = 6_000L
    const val RESULT_GRACE_MS = 1_500L
    const val FRESH_DELAY_MS = 150L
    const val ERROR_HOLD_MS = 3_000L
    const val SILENCE_HOLD_MS = 1_600L

    fun silence(code: Int): Boolean {
        return code == SpeechErrors.NO_MATCH || code == SpeechErrors.SPEECH_TIMEOUT
    }

    fun recreate(code: Int, alreadyRecreated: Boolean): Boolean {
        if (alreadyRecreated || silence(code)) return false
        return code == SpeechErrors.NETWORK ||
            code == SpeechErrors.NETWORK_TIMEOUT ||
            code == SpeechErrors.SERVER ||
            code == SpeechErrors.SERVER_DISCONNECTED
    }

    fun hop(code: Int): Boolean = RecognizerRoute.shouldAdvance(code)
}
