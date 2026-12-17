package dev.voicebot.tv.library

import android.util.Log
import dev.voicebot.tv.Logx

/** Records a title voiceBot itself opened. The application installs the sink. */
internal object OpenLog {
    var sink: ((OpenedMedia) -> Unit)? = null

    fun record(media: OpenedMedia) {
        if (media.title.isBlank()) return
        try {
            sink?.invoke(media)
        } catch (error: Exception) {
            Log.w(Logx.TAG, "History record failed", error)
        }
    }
}
