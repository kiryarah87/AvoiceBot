package dev.voicebot.tv.voice

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import dev.voicebot.tv.Logx
import dev.voicebot.tv.speech.TriggerTrace

/**
 * Invisible trampoline for the remote microphone.
 * It draws a 1×1 transparent frame so the transition can finish, asks the
 * already-running service for the microphone foreground type, then finishes.
 * The overlay is added only after this activity pauses. Waiting here for speech
 * leaves an undrawn window in the BLAST sync group and blocks the panel.
 */
class VoiceTriggerActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val timeout = Runnable { tryFinish(MicRelease.TIMEOUT_MS.coerceAtLeast(elapsed())) }
    private var handoff = 0
    private var launchedAt = 0L
    private var resumed = false
    private var opened = false
    private var released = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
        val pixel = View(this)
        pixel.setBackgroundColor(Color.TRANSPARENT)
        setContentView(pixel, ViewGroup.LayoutParams(1, 1))
        window.setLayout(1, 1)
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        pixel.viewTreeObserver.addOnDrawListener(object : ViewTreeObserver.OnDrawListener {
            override fun onDraw() {
                TriggerTrace.mark("trigger frame drawn")
                pixel.post {
                    if (pixel.viewTreeObserver.isAlive) {
                        pixel.viewTreeObserver.removeOnDrawListener(this)
                    }
                }
            }
        })
        TriggerTrace.begin("trigger received")
        Log.i(Logx.TAG, "Voice trigger activity action=${intent?.action}")
    }

    override fun onResume() {
        super.onResume()
        markResumed()
        resumed = true
        if (!opened) {
            opened = true
            launch()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        TriggerTrace.begin("trigger received")
        Log.i(Logx.TAG, "Voice trigger activity onNewIntent action=${intent.action}")
        if (resumed) launch()
    }

    override fun onPause() {
        resumed = false
        markHidden()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(timeout)
        MicHandoff.end(handoff)
        if (isResumed()) markHidden()
        super.onDestroy()
    }

    override fun finish() {
        super.finish()
        overridePendingTransition(0, 0)
    }

    private fun launch() {
        if (intent?.action == Intent.ACTION_SEARCH_LONG_PRESS) {
            VoiceTriggers.openChat(this)
            if (!released) {
                released = true
                handler.removeCallbacks(timeout)
                finish()
            }
            return
        }
        released = false
        launchedAt = SystemClock.elapsedRealtime()
        handoff = MicHandoff.begin { tryFinish(elapsed()) }
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, MicRelease.TIMEOUT_MS)
        VoiceTriggers.startOverlayListening(this)
    }

    private fun tryFinish(elapsedMs: Long) {
        if (released || isFinishing) return
        val microphone = MicHandoff.microphoneForeground
        val ready = MicHandoff.speechReady
        if (!MicRelease.shouldFinish(microphone, ready, elapsedMs)) return
        released = true
        handler.removeCallbacks(timeout)
        Log.i(
            Logx.TAG,
            "Voice trigger finish elapsed=${elapsedMs}ms microphoneForeground=$microphone speechReady=$ready",
        )
        finish()
    }

    private fun elapsed(): Long {
        if (launchedAt == 0L) return 0L
        return SystemClock.elapsedRealtime() - launchedAt
    }

    companion object {
        @Volatile
        private var resumedNow = false
        private var whenHidden: (() -> Unit)? = null

        fun isResumed(): Boolean = resumedNow

        fun runWhenHidden(action: () -> Unit) {
            if (!resumedNow) action() else whenHidden = action
        }

        private fun markResumed() {
            resumedNow = true
        }

        private fun markHidden() {
            resumedNow = false
            val pending = whenHidden
            whenHidden = null
            pending?.invoke()
        }
    }
}
