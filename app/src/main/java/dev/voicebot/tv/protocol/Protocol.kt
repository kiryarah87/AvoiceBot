package dev.voicebot.tv.protocol

data class ContextItem(
    val tmdbId: Long? = null,
    val kind: String,
    val title: String,
)

data class ClientContext(
    val watched: List<ContextItem> = emptyList(),
    val watchlist: List<ContextItem> = emptyList(),
    val recentTitles: List<String> = emptyList(),
)

data class ClientMessage(
    val id: String,
    val text: String,
    val locale: String,
    val timestamp: Long,
    val context: ClientContext? = null,
)

data class ResultCard(
    val type: String,
    val title: String,
    val subtitle: String? = null,
    val imageUrl: String? = null,
    val openUrl: String? = null,
    val videoId: String? = null,
    val sourcePackage: String? = null,
)

data class ServerReply(
    val id: String,
    val status: String,
    val text: String? = null,
    val cards: List<ResultCard> = emptyList(),
    val error: String? = null,
    val progress: String? = null,
)

data class TranscriptMessage(
    val id: String,
    val role: String,
    val text: String,
    val cards: List<ResultCard>,
    val timestamp: Long,
)

class ProtocolException(message: String) : Exception(message)

object Protocol {
    const val STATUS_PENDING = "pending"
    const val STATUS_DONE = "done"
    const val STATUS_ERROR = "error"

    fun encodeClient(message: ClientMessage): String {
        val map = linkedMapOf<String, Any?>(
            "id" to message.id,
            "text" to message.text,
            "locale" to message.locale,
            "timestamp" to message.timestamp,
        )
        if (message.context != null) map["context"] = encodeContext(message.context)
        return Json.encode(map)
    }

    private fun encodeContext(context: ClientContext): Map<String, Any?> {
        return linkedMapOf(
            "watched" to context.watched.map { encodeContextItem(it) },
            "watchlist" to context.watchlist.map { encodeContextItem(it) },
            "recent_titles" to context.recentTitles,
        )
    }

    private fun encodeContextItem(item: ContextItem): Map<String, Any?> {
        return linkedMapOf(
            "tmdb_id" to item.tmdbId,
            "kind" to item.kind,
            "title" to item.title,
        )
    }

    fun parseClient(json: String): ClientMessage {
        val obj = asObject(parseRoot(json), "Сообщение")
        val id = requiredString(obj, "id")
        val text = requiredString(obj, "text")
        val locale = optionalString(obj, "locale") ?: "ru-RU"
        val timestamp = requiredLong(obj, "timestamp")
        return ClientMessage(id = id, text = text, locale = locale, timestamp = timestamp)
    }

    fun encodeReply(reply: ServerReply): String {
        val map = linkedMapOf<String, Any?>(
            "id" to reply.id,
            "status" to reply.status,
        )
        if (reply.text != null) map["text"] = reply.text
        if (reply.error != null) map["error"] = reply.error
        if (reply.progress != null) map["progress"] = reply.progress
        map["cards"] = reply.cards.map { encodeCard(it) }
        return Json.encode(map)
    }

    fun parseReply(json: String): ServerReply {
        if (json.length > 1_000_000) throw ProtocolException("Ответ слишком большой")
        val obj = asObject(parseRoot(json), "Ответ")
        val id = requiredString(obj, "id")
        val text = optionalString(obj, "text")
        val error = optionalString(obj, "error")
        val progress = optionalProgress(obj["progress"])
        val cards = parseCardsValue(obj["cards"])
        val status = when (val raw = optionalString(obj, "status")) {
            null -> if (text != null || cards.isNotEmpty() || error != null) STATUS_DONE else STATUS_PENDING
            STATUS_PENDING, STATUS_DONE, STATUS_ERROR -> raw
            else -> throw ProtocolException("Неизвестный status: $raw")
        }
        return ServerReply(
            id = id,
            status = status,
            text = text,
            cards = cards,
            error = error,
            progress = progress,
        )
    }

    fun parseCards(json: String): List<ResultCard> {
        val root = parseRoot(json)
        if (root !is List<*>) throw ProtocolException("Поле cards должно быть массивом")
        return root.map { parseCard(it) }
    }

    fun encodeTranscript(messages: List<TranscriptMessage>): String {
        return Json.encode(mapOf("messages" to messages.map { encodeTranscriptMessage(it) }))
    }

    fun parseTranscript(json: String): List<TranscriptMessage> {
        if (json.isBlank()) return emptyList()
        val obj = asObject(parseRoot(json), "Переписка")
        val raw = obj["messages"] ?: return emptyList()
        if (raw !is List<*>) throw ProtocolException("Поле messages должно быть массивом")
        return raw.map { parseTranscriptMessage(it) }
    }

    private fun encodeCard(card: ResultCard): Map<String, Any?> {
        val map = linkedMapOf<String, Any?>(
            "type" to card.type,
            "title" to card.title,
        )
        if (card.subtitle != null) map["subtitle"] = card.subtitle
        if (card.imageUrl != null) map["imageUrl"] = card.imageUrl
        if (card.openUrl != null) map["openUrl"] = card.openUrl
        if (card.videoId != null) map["videoId"] = card.videoId
        if (card.sourcePackage != null) map["sourcePackage"] = card.sourcePackage
        return map
    }

    private fun encodeTranscriptMessage(message: TranscriptMessage): Map<String, Any?> {
        return linkedMapOf(
            "id" to message.id,
            "role" to message.role,
            "text" to message.text,
            "timestamp" to message.timestamp,
            "cards" to message.cards.map { encodeCard(it) },
        )
    }

    private fun parseTranscriptMessage(value: Any?): TranscriptMessage {
        val obj = asObject(value, "Сообщение переписки")
        val role = requiredString(obj, "role")
        if (role != "user" && role != "bot") throw ProtocolException("Неизвестная роль: $role")
        return TranscriptMessage(
            id = requiredString(obj, "id"),
            role = role,
            text = optionalString(obj, "text") ?: "",
            cards = parseCardsValue(obj["cards"]),
            timestamp = requiredLong(obj, "timestamp"),
        )
    }

    private fun parseCardsValue(value: Any?): List<ResultCard> {
        return when (value) {
            null -> emptyList()
            is List<*> -> value.map { parseCard(it) }
            else -> throw ProtocolException("Поле cards должно быть массивом")
        }
    }

    private fun parseCard(value: Any?): ResultCard {
        val obj = asObject(value, "Карточка")
        val title = requiredString(obj, "title")
        return ResultCard(
            type = optionalString(obj, "type") ?: "generic",
            title = title,
            subtitle = optionalString(obj, "subtitle"),
            imageUrl = optionalString(obj, "imageUrl"),
            openUrl = optionalString(obj, "openUrl"),
            videoId = optionalString(obj, "videoId"),
            sourcePackage = optionalString(obj, "sourcePackage") ?: optionalString(obj, "package"),
        )
    }

    private fun parseRoot(json: String): Any? {
        return try {
            Json.parse(json)
        } catch (error: ProtocolException) {
            throw error
        } catch (error: Exception) {
            throw ProtocolException(error.message ?: "Ответ не JSON")
        }
    }

    private fun asObject(value: Any?, what: String): Map<String, Any?> {
        if (value !is Map<*, *>) throw ProtocolException("$what должен быть объектом")
        val map = linkedMapOf<String, Any?>()
        for ((key, item) in value) {
            if (key !is String) throw ProtocolException("Ключ JSON не строка")
            map[key] = item
        }
        return map
    }

    private fun optionalString(obj: Map<String, Any?>, key: String): String? {
        if (!obj.containsKey(key) || obj[key] == null) return null
        val value = obj[key]
        if (value !is String) throw ProtocolException("Поле $key должно быть строкой")
        return value.trim().ifEmpty { null }
    }

    private fun optionalProgress(value: Any?): String? {
        return when (value) {
            null -> null
            is String -> value.trim().ifEmpty { null }
            is Long -> value.toString()
            is Int -> value.toString()
            is Double -> if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()
            is Boolean -> value.toString()
            else -> null
        }
    }

    private fun requiredString(obj: Map<String, Any?>, key: String): String {
        return optionalString(obj, key) ?: throw ProtocolException("Нет поля $key")
    }

    private fun requiredLong(obj: Map<String, Any?>, key: String): Long {
        return when (val value = obj[key]) {
            is Long -> value
            is Int -> value.toLong()
            null -> throw ProtocolException("Нет поля $key")
            else -> throw ProtocolException("Поле $key должно быть числом")
        }
    }
}
