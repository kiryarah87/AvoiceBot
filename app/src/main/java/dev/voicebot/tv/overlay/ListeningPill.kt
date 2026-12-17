package dev.voicebot.tv.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import dev.voicebot.tv.Logx
import dev.voicebot.tv.R
import dev.voicebot.tv.speech.TriggerTrace
import dev.voicebot.tv.ui.LevelMeter

/**
 * Small bottom-centre overlay. It is not focusable, so the player keeps D-pad
 * focus and is not paused by a new window. BACK closes it when the key arrives.
 */
class ListeningPill(service: Context) {
    private val themed = ContextThemeWrapper(service, R.style.Theme_VoiceBot)
    private var root: View? = null
    private var meter: LevelMeter? = null
    private var label: TextView? = null
    private var windowManager: WindowManager? = null
    var onBack: (() -> Unit)? = null
    var isShown: Boolean = false
        private set

    fun warm() {
        ensure()
    }

    fun content(): View = ensure()

    fun show(): Boolean {
        val view = ensure()
        if (isShown) return true
        if (!android.provider.Settings.canDrawOverlays(themed)) {
            Log.w(Logx.TAG, "SYSTEM_ALERT_WINDOW is not granted. The listening pill was not shown.")
            return false
        }
        return try {
            val wm = themed.getSystemService(WindowManager::class.java)
            if (view.parent != null) wm.removeView(view)
            val metrics = themed.resources.displayMetrics
            val width = OverlayDuty.pillWidthPx(metrics.widthPixels, metrics.density)
            val height = (72f * metrics.density).toInt().coerceAtLeast(1)
            val params = WindowManager.LayoutParams(
                width,
                height,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                OverlayWindow.pillFlags(),
                PixelFormat.TRANSLUCENT,
            )
            params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            params.y = (48f * metrics.density).toInt()
            if (Build.VERSION.SDK_INT >= 28) {
                params.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            val started = SystemClock.elapsedRealtime()
            wm.addView(view, params)
            TriggerTrace.mark("addView")
            Log.i(
                Logx.TAG,
                "addView returned in ${SystemClock.elapsedRealtime() - started}ms. " +
                    "Listening pill ${width}x$height is not focusable, so the player keeps D-pad focus.",
            )
            windowManager = wm
            isShown = true
            TriggerTrace.mark("window attached")
            true
        } catch (error: Exception) {
            Log.e(Logx.TAG, "Failed to add the listening pill", error)
            isShown = false
            false
        }
    }

    fun hide() {
        if (!isShown) return
        val view = root
        isShown = false
        meter?.stop()
        if (view == null) return
        try {
            windowManager?.removeView(view)
        } catch (error: Exception) {
            Log.w(Logx.TAG, "removeView failed for the pill", error)
        }
    }

    fun listening() {
        meter?.visibility = View.VISIBLE
        meter?.start()
        label?.text = themed.getString(R.string.pill_listening)
    }

    fun partial(text: String) {
        if (text.isBlank()) return
        meter?.visibility = View.VISIBLE
        label?.text = text
    }

    fun recognizing() {
        meter?.visibility = View.VISIBLE
        label?.text = themed.getString(R.string.pill_recognizing)
    }

    fun message(text: String) {
        meter?.stop()
        meter?.visibility = View.GONE
        label?.text = text
    }

    fun level(value: Float) {
        meter?.setLevel(value)
    }

    private fun ensure(): View {
        root?.let { return it }
        val view = LayoutInflater.from(themed).inflate(R.layout.view_listening_pill, null)
        view.isFocusable = false
        view.isFocusableInTouchMode = false
        view.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                onBack?.invoke()
                true
            } else {
                false
            }
        }
        meter = view.findViewById(R.id.pill_meter)
        label = view.findViewById(R.id.pill_text)
        root = view
        return view
    }
}
