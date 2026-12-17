package dev.voicebot.tv

object Actions {
    const val INJECT_USER = "dev.voicebot.tv.action.INJECT_USER"
    const val INJECT_REPLY = "dev.voicebot.tv.action.INJECT_REPLY"
    const val INJECT_SAMPLE = "dev.voicebot.tv.action.INJECT_SAMPLE"
    const val SHOW = "dev.voicebot.tv.action.SHOW"
    const val HIDE = "dev.voicebot.tv.action.HIDE"
    /** A user message typed in the full-screen chat. The overlay service sends it. */
    const val SUBMIT = "dev.voicebot.tv.action.SUBMIT"
    const val VOICE = "dev.voicebot.tv.action.VOICE"
    /** Start or keep the warm foreground service. Does not open the panel or the microphone. */
    const val WARM = "dev.voicebot.tv.action.WARM"
    /** Re-read the keep-warm setting and recognizer choice. */
    const val APPLY_KEEP = "dev.voicebot.tv.action.APPLY_KEEP"
    /** Log recognition services, the RECORD_AUDIO app-op, and the foreground state. */
    const val DIAG = "dev.voicebot.tv.action.DIAG"

    /** SHOW extra. When true, the panel starts speech recognition immediately. */
    const val EXTRA_LISTEN = "listen"

    /** SHOW extra. Open the chat panel and do not start the listening pill. */
    const val EXTRA_OPEN_CHAT = "open_chat"

    /** SHOW extra. `watch` opens the list, `history` opens this week. */
    const val EXTRA_BOARD = "board"

    const val LIBRARY = "dev.voicebot.tv.action.LIBRARY"
    /** Exact-alarm backup for the sleep timer. Does not open the panel. */
    const val SLEEP = "dev.voicebot.tv.action.SLEEP"
    /** Show a queued new-episode pill after the daily check. */
    const val EPISODES = "dev.voicebot.tv.action.EPISODES"
    const val EXTRA_URL = "url"

    const val EXTRA_TEXT = "text"
    const val EXTRA_ID = "id"
    const val EXTRA_REPLY_JSON = "reply_json"
    const val EXTRA_REPLY_B64 = "reply_b64"
    const val EXTRA_CARDS_JSON = "cards_json"
    const val EXTRA_FILE = "file"
}
