package dev.voicebot.tv.ui

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import android.widget.ScrollView

/**
 * The transcript scrolls by jumping, except for a short follow while the user is
 * already watching the bottom of an open panel. A focus change must not animate
 * through older requests: that was the multi-second glide after the panel opened.
 */
class TranscriptList @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ScrollView(context, attrs, defStyleAttr) {
    private var anchor: View? = null
    private var pinning = false
    private var placed = false
    private var settled = false
    private var anchorTop = 0
    private var lastMax = -1

    fun isPinning(): Boolean = pinning

    fun isSettled(): Boolean = settled

    fun isNearBottom(): Boolean {
        val content = getChildAt(0)?.height ?: return true
        if (height <= 0) return true
        val max = (content - height).coerceAtLeast(0)
        return scrollY >= max - SLACK
    }

    /** The next layout jumps to [view] instead of continuing from the top of history. */
    fun prepareForOpen() {
        anchor = null
        pinning = true
        placed = false
        settled = false
        anchorTop = 0
        lastMax = -1
    }

    fun pin(view: View) {
        anchor = view
        pinning = true
        placed = false
        anchorTop = 0
        requestLayout()
    }

    /** The layout that follows applies the last correction, then normal follows are allowed. */
    fun settle() {
        settled = true
    }

    /**
     * Streaming text grew. Follow only when this panel is already open and the user
     * is parked at the bottom, and never animate more than one viewport.
     */
    fun followGrowth() {
        val content = getChildAt(0)?.height ?: return
        if (height <= 0) return
        val max = (content - height).coerceAtLeast(0)
        val previous = lastMax
        lastMax = max
        if (!settled || previous < 0) return
        val growth = max - previous
        if (growth <= 0) return
        val wasAtBottom = scrollY >= previous - SLACK
        if (!wasAtBottom) return
        val motion = TranscriptScroll.motion(growth, height, panelSettled = true, atBottom = true)
        if (motion == TranscriptScroll.Motion.SMOOTH) {
            smoothScrollBy(0, growth.coerceAtMost(height))
        } else {
            scrollTo(0, max)
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val view = anchor
        if (!pinning || view == null || view.parent == null) return
        if (height <= 0) return
        val content = getChildAt(0)?.height ?: return
        if (content <= 0) return
        val viewTop = view.top
        if (!placed) {
            val target = TranscriptScroll.offset(height, content, viewTop)
            if (scrollY != target) scrollTo(0, target)
            placed = true
        } else if (viewTop != anchorTop) {
            val target = TranscriptScroll.keepAnchor(scrollY, anchorTop, viewTop)
            if (scrollY != target) scrollTo(0, target)
        }
        anchorTop = view.top
        lastMax = (content - height).coerceAtLeast(0)
    }

    override fun computeScroll() {
        if (pinning) return
        super.computeScroll()
    }

    override fun requestChildRectangleOnScreen(child: View, rectangle: Rect, immediate: Boolean): Boolean {
        val pinned = anchor
        if (pinning && pinned != null && pinned.parent != null) {
            val childTop = topInContent(child)
            val inExchange = childTop + child.height > pinned.top
            if (inExchange && !settled) return false
            pinning = false
        }
        val delta = revealDelta(child)
        val atBottom = isNearBottom()
        val smooth = !immediate &&
            TranscriptScroll.motion(delta, height, settled, atBottom) == TranscriptScroll.Motion.SMOOTH
        if (smooth) {
            val capped = delta.coerceIn(-height, height)
            if (capped == 0) return false
            smoothScrollBy(0, capped)
            return true
        }
        return super.requestChildRectangleOnScreen(child, rectangle, true)
    }

    private fun revealDelta(child: View): Int {
        val childTop = topInContent(child)
        val childBottom = childTop + child.height
        val viewportTop = scrollY
        val viewportBottom = scrollY + height
        return when {
            childBottom > viewportBottom -> childBottom - viewportBottom
            childTop < viewportTop -> childTop - viewportTop
            else -> 0
        }
    }

    private fun topInContent(view: View): Int {
        val content = getChildAt(0) ?: return view.top
        var y = 0
        var current: View? = view
        while (current != null && current !== content && current !== this) {
            y += current.top
            current = current.parent as? View
        }
        return y
    }

    private companion object {
        const val SLACK = 48
    }
}
