package dev.voicebot.tv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import dev.voicebot.tv.R

/**
 * Watch progress drawn as one rectangle. The framework [android.widget.ProgressBar]
 * constructor loads animated drawables and stalls the main thread on this box.
 */
class ThinProgress @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0,
) : View(context, attrs, defStyle) {
    var progress: Int = 0
        set(value) {
            field = value.coerceIn(0, 100)
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.section)
    }

    override fun onDraw(canvas: Canvas) {
        val widthPx = width * progress / 100f
        if (widthPx <= 0f) return
        canvas.drawRect(0f, 0f, widthPx, height.toFloat(), paint)
    }
}
