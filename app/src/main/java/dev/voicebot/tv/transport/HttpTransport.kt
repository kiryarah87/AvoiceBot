package dev.voicebot.tv.transport

import dev.voicebot.tv.protocol.ClientMessage
import dev.voicebot.tv.protocol.Protocol
import dev.voicebot.tv.protocol.ProtocolException
import dev.voicebot.tv.protocol.ServerReply
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

data class HttpConfig(
    val baseUrl: String,
    val bearerToken: String = "",
    val pollIntervalMs: Long = 1_500,
    val timeoutMs: Long = 75_000,
    val connectTimeoutMs: Int = 10_000,
    val readTimeoutMs: Int = 20_000,
)

object HttpUrls {
    fun postUrl(base: String): String {
        val trimmed = base.trim().trimEnd('/')
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            throw ProtocolException("Адрес voiceBot должен начинаться с http:// или https://")
        }
        if (trimmed.endsWith("/v1/messages")) return trimmed
        return "$trimmed/v1/messages"
    }

    fun getUrl(base: String, id: String): String {
        if (!id.matches(Regex("[A-Za-z0-9._:-]+"))) {
            throw ProtocolException("Недопустимый идентификатор сообщения")
        }
        return postUrl(base) + "/" + id
    }

    fun safeUrl(url: String): String {
        return try {
            val userInfo = URI(url).userInfo ?: return url
            url.replace(userInfo, "***")
        } catch (_: Exception) {
            "(некорректный адрес)"
        }
    }
}

class HttpTransport(
    private val configProvider: () -> HttpConfig,
    private val log: (String) -> Unit = {},
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
) : BotTransport {
    @Volatile
    private var running = false
    private var listener: BotTransport.Listener? = null
    private var executor: ExecutorService? = null

    override fun start(listener: BotTransport.Listener) {
        this.listener = listener
        running = true
        executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "voicebot-http").apply { isDaemon = true }
        }
    }

    override fun stop() {
        running = false
        listener = null
        executor?.shutdownNow()
        executor = null
    }

    override fun send(message: ClientMessage) {
        val exec = executor
        val current = listener
        if (exec == null || current == null) {
            listener?.onFailure(message.id, MISSING_TRANSPORT)
            return
        }
        exec.execute {
            try {
                val reply = execute(message, configProvider())
                listener?.onReply(reply)
            } catch (error: Exception) {
                if (error is InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                log("HTTP failure id=${message.id}: ${error.javaClass.simpleName}")
                listener?.onFailure(message.id, friendly(error))
            }
        }
    }

    private fun execute(message: ClientMessage, config: HttpConfig): ServerReply {
        if (config.baseUrl.isBlank()) throw ProtocolException(MISSING_URL)
        val post = request(
            method = "POST",
            url = HttpUrls.postUrl(config.baseUrl),
            body = Protocol.encodeClient(message),
            config = config,
        )
        if (post.code == 404) {
            throw ProtocolException("Адрес voiceBot не найден (HTTP 404)")
        }
        val first = interpret(post, message.id)
        if (first.status != Protocol.STATUS_PENDING) return first
        val deadline = System.nanoTime() + config.timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (!running) throw ProtocolException(CANCELLED)
            try {
                sleeper(config.pollIntervalMs)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw ProtocolException(CANCELLED)
            }
            if (!running) throw ProtocolException(CANCELLED)
            val polled = request(
                method = "GET",
                url = HttpUrls.getUrl(config.baseUrl, message.id),
                body = null,
                config = config,
            )
            val reply = interpret(polled, message.id)
            if (reply.status != Protocol.STATUS_PENDING) return reply
            val note = reply.text?.trim().orEmpty()
            if (note.isNotEmpty()) {
                log("PENDING id=${message.id} progress=${reply.progress ?: "-"}")
                listener?.onPending(reply)
            }
        }
        throw ProtocolException(TIMEOUT)
    }

    private fun interpret(response: HttpResult, fallbackId: String): ServerReply {
        if (response.code == 204 || response.body.isBlank()) {
            return ServerReply(id = fallbackId, status = Protocol.STATUS_PENDING)
        }
        if (response.code == 404) {
            return ServerReply(id = fallbackId, status = Protocol.STATUS_PENDING)
        }
        if (response.code >= 400) {
            val parsed = try {
                Protocol.parseReply(response.body)
            } catch (_: Exception) {
                null
            }
            val reason = parsed?.error ?: "HTTP ${response.code}"
            throw ProtocolException("voiceBot ответил ошибкой: $reason")
        }
        return Protocol.parseReply(response.body)
    }

    private fun request(method: String, url: String, body: String?, config: HttpConfig): HttpResult {
        log("$method ${HttpUrls.safeUrl(url)}")
        val payload = body?.toByteArray(Charsets.UTF_8)
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = config.connectTimeoutMs
            readTimeout = config.readTimeoutMs
            instanceFollowRedirects = false
            useCaches = false
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Connection", "close")
            setRequestProperty("User-Agent", USER_AGENT)
            if (config.bearerToken.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${config.bearerToken}")
            }
            if (payload != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (payload != null) {
                connection.outputStream.use { stream -> stream.write(payload) }
            }
            val code = connection.responseCode
            val stream = if (code >= 400) connection.errorStream else connection.inputStream
            val text = stream?.let { readLimited(it) }.orEmpty()
            log("$method ${HttpUrls.safeUrl(url)} -> $code (${text.length} bytes)")
            return HttpResult(code, text)
        } finally {
            connection.disconnect()
        }
    }

    private fun readLimited(stream: InputStream): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8_192)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            if (total > 1_000_000) throw ProtocolException("Ответ слишком большой")
            out.write(buffer, 0, read)
        }
        return out.toString(Charsets.UTF_8)
    }

    private fun friendly(error: Exception): String {
        return when (error) {
            is ProtocolException -> error.message ?: "Ошибка протокола"
            is SocketTimeoutException -> TIMEOUT
            is UnknownHostException -> "Не удалось найти адрес voiceBot"
            is ConnectException -> "Нет соединения с voiceBot"
            else -> "Ошибка связи с voiceBot"
        }
    }

    private data class HttpResult(val code: Int, val body: String)

    companion object {
        const val USER_AGENT = "voiceBot-tv/1.2.11"
        const val MISSING_URL = "Укажите адрес voiceBot в настройках"
        const val MISSING_TRANSPORT = "Транспорт не запущен"
        const val TIMEOUT = "voiceBot не ответил вовремя"
        const val CANCELLED = "Запрос отменён"
    }
}
