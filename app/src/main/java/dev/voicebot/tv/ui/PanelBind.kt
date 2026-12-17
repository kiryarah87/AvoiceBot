package dev.voicebot.tv.ui

/**
 * How the result panel fills its transcript.
 *
 * The show turn itself binds nothing. The shell is already inflated in the warm
 * service, so the window can draw before any card exists. Cards then land a few
 * per main-thread turn, newest message first.
 */
internal object PanelBind {
    /** Cards created or rebound on one main-thread turn. */
    const val CARDS_PER_TURN = 2

    /** Card views inflated while the service is warm, before a result arrives. */
    const val POOL_TARGET = 16

    /** Pool inflations per warm turn, so boot does not stall the main thread either. */
    const val WARM_PER_TURN = 2

    enum class Mode { REBUILD, APPEND }

    data class Slice(val messageIndex: Int, val cardFrom: Int, val cardUntil: Int)

    /** The show message must return without binding cards. The first frame is the shell. */
    fun bindsOnShowTurn(): Boolean = false

    /**
     * Newest message first, so the result is on screen before older history.
     * A message with no cards still gets one slice so its text row is created.
     */
    fun slices(cardCounts: List<Int>, cardsPerTurn: Int = CARDS_PER_TURN): List<Slice> {
        if (cardCounts.isEmpty()) return emptyList()
        val order = ArrayList<Int>(cardCounts.size)
        order += cardCounts.lastIndex
        for (index in cardCounts.lastIndex - 1 downTo 0) order += index
        return build(order, cardCounts, cardsPerTurn, indexBase = 0)
    }

    /** New messages only, in transcript order, appended under the rows already on screen. */
    fun chronological(tailCounts: List<Int>, indexOffset: Int, cardsPerTurn: Int = CARDS_PER_TURN): List<Slice> {
        if (tailCounts.isEmpty()) return emptyList()
        return build(tailCounts.indices.toList(), tailCounts, cardsPerTurn, indexOffset)
    }

    private fun build(
        order: List<Int>,
        counts: List<Int>,
        cardsPerTurn: Int,
        indexBase: Int,
    ): List<Slice> {
        val step = cardsPerTurn.coerceAtLeast(1)
        val out = ArrayList<Slice>()
        for (slot in order) {
            val messageIndex = if (indexBase == 0) slot else indexBase + slot
            val count = counts[slot]
            if (count <= 0) {
                out += Slice(messageIndex, 0, 0)
                continue
            }
            var from = 0
            while (from < count) {
                val until = minOf(count, from + step)
                out += Slice(messageIndex, from, until)
                from = until
            }
        }
        return out
    }
}

/** Log line the overlay writes when the result panel has actually drawn. */
internal object PanelTiming {
    fun firstFrameLine(elapsedMs: Long): String = "panel firstFrame ms=$elapsedMs"
}

/**
 * A scroll posted for a pooled card must not run after that row is rebound or detached.
 * [cancel] drops every token already handed out.
 */
internal class PanelScroll {
    private var generation = 0

    fun cancel() {
        generation += 1
    }

    fun token(): Int = generation

    fun allow(token: Int, attachedToWindow: Boolean, descendant: Boolean): Boolean {
        return token == generation && attachedToWindow && descendant
    }
}
