package dev.voicebot.tv.apps

/** How long a VbSearch `/apps` response may be reused. The caller never waits on the network. */
internal object ProviderCache {
    const val OK_MS = 10 * 60_000L
    const val MISS_MS = 30_000L

    fun fresh(storedAt: Long, now: Long, ok: Boolean): Boolean {
        if (storedAt == 0L) return false
        val window = if (ok) OK_MS else MISS_MS
        return now - storedAt < window
    }
}
