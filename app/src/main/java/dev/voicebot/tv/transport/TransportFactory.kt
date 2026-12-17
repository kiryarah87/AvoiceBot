package dev.voicebot.tv.transport

import dev.voicebot.tv.data.AppSettings
import dev.voicebot.tv.data.TransportMode

object TransportFactory {
    fun create(settings: AppSettings, mailbox: DebugMailbox, log: (String) -> Unit): BotTransport {
        return if (settings.transport == TransportMode.HTTP) {
            HttpTransport(configProvider = { settings.toHttpConfig() }, log = log)
        } else {
            DebugFileTransport(mailbox)
        }
    }
}
