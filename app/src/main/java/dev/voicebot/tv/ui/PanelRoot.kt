package dev.voicebot.tv.ui

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout

class PanelRoot @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {
    var onBack: (() -> Boolean)? = null
    var onVoiceKey: (() -> Unit)? = null

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
            val ime = context.getSystemService(InputMethodManager::class.java)
            if (ime?.isAcceptingText == true) return super.dispatchKeyEvent(event)
            if (event.action == KeyEvent.ACTION_UP) {
                if (onBack?.invoke() == true) return true
            } else {
                return true
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN &&
            (code == KeyEvent.KEYCODE_VOICE_ASSIST || code == KeyEvent.KEYCODE_SEARCH)
        ) {
            onVoiceKey?.invoke()
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
