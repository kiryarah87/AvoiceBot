package dev.voicebot.tv.speech

/**
 * Numeric values match [android.speech.SpeechRecognizer]. Kept here so the
 * retry rule can be tested without the Android framework.
 */
internal object SpeechErrors {
    const val NETWORK_TIMEOUT = 1
    const val NETWORK = 2
    const val AUDIO = 3
    const val SERVER = 4
    const val CLIENT = 5
    const val SPEECH_TIMEOUT = 6
    const val NO_MATCH = 7
    const val RECOGNIZER_BUSY = 8
    const val INSUFFICIENT_PERMISSIONS = 9
    const val TOO_MANY_REQUESTS = 10
    const val SERVER_DISCONNECTED = 11
    const val LANGUAGE_NOT_SUPPORTED = 12
    const val LANGUAGE_UNAVAILABLE = 13
    const val CANNOT_CHECK_SUPPORT = 14

    fun shouldRetry(code: Int): Boolean = code == NETWORK || code == SERVER

    fun name(code: Int): String = when (code) {
        NETWORK_TIMEOUT -> "ERROR_NETWORK_TIMEOUT"
        NETWORK -> "ERROR_NETWORK"
        AUDIO -> "ERROR_AUDIO"
        SERVER -> "ERROR_SERVER"
        CLIENT -> "ERROR_CLIENT"
        SPEECH_TIMEOUT -> "ERROR_SPEECH_TIMEOUT"
        NO_MATCH -> "ERROR_NO_MATCH"
        RECOGNIZER_BUSY -> "ERROR_RECOGNIZER_BUSY"
        INSUFFICIENT_PERMISSIONS -> "ERROR_INSUFFICIENT_PERMISSIONS"
        TOO_MANY_REQUESTS -> "ERROR_TOO_MANY_REQUESTS"
        SERVER_DISCONNECTED -> "ERROR_SERVER_DISCONNECTED"
        LANGUAGE_NOT_SUPPORTED -> "ERROR_LANGUAGE_NOT_SUPPORTED"
        LANGUAGE_UNAVAILABLE -> "ERROR_LANGUAGE_UNAVAILABLE"
        CANNOT_CHECK_SUPPORT -> "ERROR_CANNOT_CHECK_SUPPORT"
        else -> "UNKNOWN"
    }
}
