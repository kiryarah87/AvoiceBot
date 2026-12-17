package dev.voicebot.tv.speech

/**
 * Order of recognition services. Automatic starts at Katniss, then the Google
 * voice-search service, then on-device when the device has it. A listening
 * session uses the first service only. Silence ([SpeechErrors.NO_MATCH],
 * [SpeechErrors.SPEECH_TIMEOUT], or the no-result cap) does not walk the list.
 * [shouldAdvance] is a broken binding, and that hops once. The gaps are
 * [DELAY_SHORT_MS] and [DELAY_LONG_MS]. Only the on-device engine asks for
 * offline recognition. Katniss with EXTRA_PREFER_OFFLINE returns ERROR_NETWORK
 * on this box instead of using the network path that 1.1.4 used.
 */
internal object RecognizerRoute {
    const val AUTO = ""
    const val ON_DEVICE = "on-device"
    const val KATNISS = "katniss"
    const val GOOGLE = "google"
    const val SYSTEM = "system"

    const val GOOGLE_COMPONENT =
        "com.google.android.katniss/com.google.android.voicesearch.serviceapi.GoogleRecognitionService"

    const val DELAY_SHORT_MS = 300L
    const val DELAY_LONG_MS = 1_000L

    data class Attempt(
        val id: String,
        val preferOffline: Boolean,
        val delayBeforeMs: Long,
    )

    fun katnissId(knownIds: Collection<String>): String {
        return knownIds.firstOrNull { className(it).endsWith("KatnissRecognitionService") } ?: SYSTEM
    }

    fun googleId(knownIds: Collection<String>): String {
        return knownIds.firstOrNull { className(it).endsWith("GoogleRecognitionService") } ?: GOOGLE_COMPONENT
    }

    fun attempts(setting: String, onDeviceAvailable: Boolean, knownIds: Collection<String>): List<Attempt> {
        val katniss = katnissId(knownIds)
        val google = googleId(knownIds)
        val onDevice = if (onDeviceAvailable) ON_DEVICE else null
        val ordered = when (setting) {
            ON_DEVICE -> listOfNotNull(onDevice ?: katniss, katniss, google, onDevice)
            KATNISS -> listOfNotNull(katniss, google, onDevice)
            GOOGLE -> listOfNotNull(google, katniss, onDevice)
            else -> listOfNotNull(katniss, google, onDevice)
        }.distinct()
        val delays = longArrayOf(0L, DELAY_SHORT_MS, DELAY_LONG_MS)
        return ordered.mapIndexed { index, id ->
            Attempt(
                id = id,
                preferOffline = id == ON_DEVICE,
                delayBeforeMs = delays.getOrElse(index) { DELAY_LONG_MS },
            )
        }
    }

    /**
     * A broken recognizer may try the next service once.
     * Silence, network errors, and permission errors stay put.
     */
    fun shouldAdvance(code: Int): Boolean {
        return code == SpeechErrors.CLIENT || code == SpeechErrors.RECOGNIZER_BUSY
    }

    fun normalizeSetting(saved: String): String {
        return when (saved) {
            ON_DEVICE, KATNISS, GOOGLE, AUTO -> saved
            else -> when {
                className(saved).endsWith("KatnissRecognitionService") -> KATNISS
                className(saved).endsWith("GoogleRecognitionService") -> GOOGLE
                else -> AUTO
            }
        }
    }

    private fun className(id: String): String = id.substringAfter('/')
}
