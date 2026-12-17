package dev.voicebot.tv.apps

import dev.voicebot.tv.protocol.Json
import dev.voicebot.tv.protocol.ProtocolException

/** `GET /apps` from the on-box root helper. Launcher queries do not see every TV app. */
internal object SearchApps {
    fun parse(text: String): List<KnownApp> {
        val root = try {
            Json.parse(text) as? Map<*, *>
        } catch (_: ProtocolException) {
            return emptyList()
        } ?: return emptyList()
        val apps = root["apps"] as? List<*> ?: return emptyList()
        val out = LinkedHashMap<String, KnownApp>()
        for (item in apps) {
            val map = item as? Map<*, *> ?: continue
            val pkg = (map["package"] as? String)?.trim().orEmpty()
            if (pkg.isEmpty()) continue
            val label = (map["label"] as? String)?.trim().orEmpty().ifBlank { pkg }
            out.putIfAbsent(pkg, KnownApp(pkg, label, leanback = true))
        }
        return out.values.toList()
    }
}
