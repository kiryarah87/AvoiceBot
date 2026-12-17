package dev.voicebot.tv.power

/** When «после серии / после фильма» should start the shutdown warning. */
internal data class AfterWatch(
    val startedAt: Long,
    val packageName: String? = null,
    val sawNearEnd: Boolean = false,
    val leftPlayingAt: Long? = null,
)

internal sealed class AfterSignal {
    data class Keep(val watch: AfterWatch) : AfterSignal()
    data object Fire : AfterSignal()
}

internal object AfterMedia {
    const val CAP_MS = 4L * 60L * 60L * 1000L
    const val NEAR_MS = 90_000L
    const val END_MS = 20_000L
    const val GONE_MS = 60_000L

    fun tick(
        watch: AfterWatch,
        now: Long,
        state: String?,
        packageName: String?,
        positionMs: Long,
        durationMs: Long,
    ): AfterSignal {
        if (now - watch.startedAt >= CAP_MS) return AfterSignal.Fire
        if (state.isNullOrBlank()) return AfterSignal.Keep(watch)
        val remaining = if (durationMs > 0L) durationMs - positionMs else Long.MAX_VALUE
        val near = durationMs > 0L && (remaining <= NEAR_MS || positionMs * 100L >= durationMs * 92L)
        val pkg = packageName?.takeIf { it.isNotBlank() }
        if (pkg != null && watch.packageName != null && !pkg.equals(watch.packageName, ignoreCase = true)) {
            return AfterSignal.Fire
        }
        if (durationMs > 0L && remaining < END_MS) return AfterSignal.Fire
        val latched = pkg ?: watch.packageName
        val saw = watch.sawNearEnd || near
        if (state == "playing") {
            return AfterSignal.Keep(
                watch.copy(packageName = latched, sawNearEnd = saw, leftPlayingAt = null),
            )
        }
        if (state == "paused" || state == "none") {
            if (!saw) {
                return AfterSignal.Keep(
                    watch.copy(packageName = latched, sawNearEnd = false, leftPlayingAt = null),
                )
            }
            val since = watch.leftPlayingAt ?: now
            if (now - since > GONE_MS) return AfterSignal.Fire
            return AfterSignal.Keep(
                watch.copy(packageName = latched, sawNearEnd = true, leftPlayingAt = since),
            )
        }
        return AfterSignal.Keep(watch.copy(packageName = latched, sawNearEnd = saw))
    }
}
