package dev.voicebot.tv.overlay

import android.view.WindowManager

/**
 * The overlay has to be focusable and on screen. A non-focusable window does not
 * count as a visible window for the RECORD_AUDIO app-op, so listening from the
 * panel button would still look like a background capture.
 */
internal object OverlayWindow {
    fun flags(): Int {
        return WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
    }

    /** Not focusable, so a listening chip does not take the D-pad or pause playback. */
    fun pillFlags(): Int {
        return WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
    }
}
