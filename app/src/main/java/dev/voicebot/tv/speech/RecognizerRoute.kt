package dev.voicebot.tv.speech

/**
 * Order of recognition services. Automatic starts at Katniss, then the Google
 * voice-search service, then on-device when the device has it. A network failure
 * waits [DELAY_SHORT_MS] before the second try and [DELAY_LONG_MS] before the third.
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
                preferOffline = id == ON_DEVICE || index == 0,
                delayBeforeMs = delays.getOrElse(index) { DELAY_LONG_MS },
            )
        }
    }

    /** Network and server failures try the next service. Silence and permission errors do not. */
    fun shouldAdvance(code: Int): Boolean {
        return code == SpeechErrors.NETWORK_TIMEOUT ||
            code == SpeechErrors.NETWORK ||
            code == SpeechErrors.SERVER ||
            code == SpeechErrors.SERVER_DISCONNECTED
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
