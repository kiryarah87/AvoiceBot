package dev.voicebot.tv.overlay

/**
 * A process restart must not run the command that was in flight when the process died.
 * Sticky restart passes no intent. A redelivered intent is the old command, not a new one.
 */
internal object ServiceStart {
    fun shouldReplay(hasIntent: Boolean, redelivery: Boolean): Boolean {
        return hasIntent && !redelivery
    }
}
