package dev.voicebot.tv.session

import dev.voicebot.tv.protocol.Protocol
import dev.voicebot.tv.protocol.ServerReply

/** What the assistant line should show after one pending poll. */
internal object InterimUpdate {
    fun apply(current: InterimReply?, reply: ServerReply): InterimReply? {
        if (reply.status != Protocol.STATUS_PENDING) return current
        val text = reply.text?.trim().orEmpty()
        if (text.isEmpty()) return current
        return InterimReply(
            id = reply.id,
            text = text,
            progress = reply.progress?.trim()?.ifEmpty { null },
        )
    }
}
