package dev.voicebot.tv.transport

import dev.voicebot.tv.protocol.ClientMessage
import dev.voicebot.tv.protocol.ServerReply

interface BotTransport {
    fun start(listener: Listener)
    fun stop()
    fun send(message: ClientMessage)

    interface Listener {
        fun onReply(reply: ServerReply)
        fun onFailure(messageId: String, reason: String)

        /** A pending GET that carried assistant text. Absent text does not call this. */
        fun onPending(reply: ServerReply) {}
    }
}
