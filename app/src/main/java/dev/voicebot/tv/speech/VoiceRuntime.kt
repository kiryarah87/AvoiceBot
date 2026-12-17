package dev.voicebot.tv.speech

/** Process-wide snapshot the DIAG broadcast prints. Updated by the overlay service and recognizer. */
internal object VoiceRuntime {
    @Volatile var serviceRunning: Boolean = false
    @Volatile var foreground: Boolean = false
    @Volatile var microphoneType: Boolean = false
    @Volatile var types: String = "none"
    @Volatile var listening: Boolean = false
    @Volatile var recognizer: String = "none"

    fun describe(): String {
        return "running=$serviceRunning foreground=$foreground microphone=$microphoneType " +
            "types=$types listening=$listening recognizer=$recognizer"
    }
}
