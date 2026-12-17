package dev.voicebot.tv.voice

/**
 * Same-process signal from [dev.voicebot.tv.overlay.ChatOverlayService] back to
 * [VoiceTriggerActivity]. The activity must still be alive when the service
 * enters the microphone foreground type.
 */
internal object MicHandoff {
    var microphoneForeground: Boolean = false
        private set
    var speechReady: Boolean = false
        private set

    private var generation = 0
    private var listener: (() -> Unit)? = null

    fun begin(onChanged: () -> Unit): Int {
        generation += 1
        microphoneForeground = false
        speechReady = false
        listener = onChanged
        return generation
    }

    fun end(token: Int) {
        if (token == generation) listener = null
    }

    fun markForeground() {
        microphoneForeground = true
        listener?.invoke()
    }

    fun markSpeechReady() {
        speechReady = true
        listener?.invoke()
    }
}
