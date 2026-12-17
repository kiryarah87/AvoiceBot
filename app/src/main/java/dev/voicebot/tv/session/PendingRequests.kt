package dev.voicebot.tv.session

import java.util.concurrent.atomic.AtomicInteger

/** Counts user messages whose reply has not arrived yet. */
internal class PendingRequests {
    private val count = AtomicInteger(0)

    /** @return true when this call starts the only in-flight request */
    fun begin(): Boolean = count.incrementAndGet() == 1

    /**
     * @return true when this call finishes the last in-flight request.
     * Extra calls with nothing in flight do nothing.
     */
    fun end(): Boolean {
        while (true) {
            val current = count.get()
            if (current == 0) return false
            if (count.compareAndSet(current, current - 1)) return current == 1
        }
    }

    fun isPending(): Boolean = count.get() > 0
}
