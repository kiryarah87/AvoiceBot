package dev.voicebot.tv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.sin

/** Compact bar meter shown in place of the command field while speech is live. */
class LevelMeter @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF4F1EA.toInt() }
    private var level = 0.2f
    private var phase = 0f
    private var running = false
    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            phase += 0.45f
            invalidate()
            postOnAnimation(this)
        }
    }

    fun setLevel(value: Float) {
        level = value.coerceIn(0.08f, 1f)
        invalidate()
    }

    fun start() {
        if (running) return
        running = true
        postOnAnimation(tick)
    }

    fun stop() {
        running = false
        removeCallbacks(tick)
        level = 0.2f
        phase = 0f
        invalidate()
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val bars = 7
        val gap = dp(3).toFloat()
        val bar = ((width - gap * (bars - 1)) / bars).coerceAtLeast(1f)
        val radius = bar / 2f
        for (index in 0 until bars) {
            val wave = (0.42f + 0.58f * ((sin(index * 0.95 + phase) + 1.0) / 2.0)).toFloat()
            val heightPx = height * (0.22f + 0.78f * level * wave)
            val left = index * (bar + gap)
            val top = (height - heightPx) / 2f
            canvas.drawRoundRect(left, top, left + bar, top + heightPx, radius, radius, paint)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
