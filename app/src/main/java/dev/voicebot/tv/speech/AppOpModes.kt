package dev.voicebot.tv.speech

/** Names for [android.app.AppOpsManager] modes. 4 is MODE_FOREGROUND. */
internal object AppOpModes {
    const val ALLOWED = 0
    const val IGNORED = 1
    const val ERRORED = 2
    const val DEFAULT = 3
    const val FOREGROUND = 4

    fun name(mode: Int): String = when (mode) {
        ALLOWED -> "allowed"
        IGNORED -> "ignored"
        ERRORED -> "errored"
        DEFAULT -> "default"
        FOREGROUND -> "foreground"
        else -> "mode=$mode"
    }
}
