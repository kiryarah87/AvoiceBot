package dev.voicebot.tv.ui

/** Where the transcript should sit so the latest request is what opens on screen. */
internal object TranscriptScroll {
    enum class Motion { JUMP, SMOOTH }

    fun offset(viewport: Int, content: Int, latestTop: Int): Int {
        if (viewport <= 0 || content <= viewport) return 0
        val max = content - viewport
        return latestTop.coerceIn(0, max)
    }

    /** The user line that opens the latest exchange, or the last row when the board has no user line. */
    fun anchorIndex(roles: List<String>): Int {
        val user = roles.indexOfLast { it == "user" }
        if (user >= 0) return user
        return (roles.size - 1).coerceAtLeast(0)
    }

    /** First row whose top is still at or above the scroll position. */
    fun firstVisible(tops: List<Int>, scrollY: Int): Int {
        if (tops.isEmpty()) return 0
        var visible = 0
        for (index in tops.indices) {
            if (tops[index] <= scrollY) visible = index else break
        }
        return visible
    }

    /** Keep [top] under the same pixel when rows are inserted above it. */
    fun keepAnchor(scrollY: Int, previousTop: Int, top: Int): Int {
        return (scrollY + (top - previousTop)).coerceAtLeast(0)
    }

    /**
     * Smooth only for a short follow while the panel is already open and the user is at the bottom.
     * Anything larger, and every open, jumps. A jump never travels through older requests.
     */
    fun motion(delta: Int, viewport: Int, panelSettled: Boolean, atBottom: Boolean): Motion {
        if (viewport <= 0) return Motion.JUMP
        val distance = if (delta < 0) -delta else delta
        if (panelSettled && atBottom && distance <= viewport) return Motion.SMOOTH
        return Motion.JUMP
    }
}
