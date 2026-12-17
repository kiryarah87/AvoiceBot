package dev.voicebot.tv.overlay

/** When the overlay service must stay running, and when a finished request should open the panel. */
internal object OverlayDuty {
    /** Long enough to cover the HTTP poll (75s) with some room before the CPU may sleep again. */
    const val REQUEST_WAKE_MS = 90_000L

    fun keepAlive(panelVisible: Boolean, pending: Boolean, warm: Boolean = false): Boolean {
        return panelVisible || pending || warm
    }

    /** Microphone type while the panel is open, speech is active, or a show is about to attach. */
    fun holdMicrophone(listening: Boolean, panelVisible: Boolean, armed: Boolean = false): Boolean {
        return listening || panelVisible || armed
    }

    fun showResult(panelVisible: Boolean, mainResumed: Boolean): Boolean = !panelVisible && !mainResumed

    /** About 520dp, kept on screen. */
    fun pillWidthPx(screenWidthPx: Int, density: Float): Int {
        val wanted = (520f * density).toInt()
        val margin = (48f * density).toInt()
        return wanted.coerceAtMost((screenWidthPx - margin).coerceAtLeast(1))
    }

    /** About a third of the screen, so the video stays visible on the left. */
    fun panelWidthPx(screenWidthPx: Int): Int {
        return (screenWidthPx * 0.33f).toInt().coerceIn(1, screenWidthPx.coerceAtLeast(1))
    }
}
