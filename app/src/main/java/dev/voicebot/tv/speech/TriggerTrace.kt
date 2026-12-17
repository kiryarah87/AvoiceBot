package dev.voicebot.tv.speech

import android.os.SystemClock
import android.util.Log
import dev.voicebot.tv.Logx

/** One timeline per mic press: trigger received, service started, foreground, window attached, recognizer ready. */
internal object TriggerTrace {
    private var origin = 0L

    fun begin(stage: String) {
        origin = SystemClock.elapsedRealtime()
        log(stage, 0L)
    }

    fun mark(stage: String) {
        log(stage, elapsed())
    }

    fun elapsed(): Long {
        if (origin == 0L) return -1L
        return SystemClock.elapsedRealtime() - origin
    }

    private fun log(stage: String, deltaMs: Long) {
        Log.i(
            Logx.TAG,
            "trigger stage=$stage elapsedRealtime=${SystemClock.elapsedRealtime()}ms +${deltaMs}ms",
        )
    }
}
