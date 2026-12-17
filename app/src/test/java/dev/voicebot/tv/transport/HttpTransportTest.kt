package dev.voicebot.tv.transport

import dev.voicebot.tv.protocol.ClientMessage
import dev.voicebot.tv.protocol.Protocol
import dev.voicebot.tv.protocol.ResultCard
import dev.voicebot.tv.protocol.ServerReply
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpTransportTest {
    @Test
    fun postThenPollReturnsCards() {
        FakeBot(FakeBot.Mode.POLL).use { server ->
            server.start()
            val reply = send(server, token = "")
            assertEquals("done", reply.status)
            assertEquals("Нашёл", reply.text)
            assertEquals("abcdefghijk", reply.cards.single().videoId)
            assertEquals(1, server.gets.get())
            assertTrue(server.bodies.single().contains("котики"))
            assertTrue(server.auths.all { it == null })
        }
    }

    @Test
    fun pendingTextIsReportedAndTheFinalReplyReplacesIt() {
        FakeBot(FakeBot.Mode.PROGRESS).use { server ->
            server.start()
            val pending = CopyOnWriteArrayList<ServerReply>()
            val reply = send(server, token = "", reportPending = { pending += it })
            assertEquals(listOf("Вспоминаю название…", "Сверяю год…"), pending.map { it.text })
            assertEquals(listOf("recall", "2"), pending.map { it.progress })
            assertEquals("done", reply.status)
            assertEquals("Нашёл", reply.text)
            assertNull(reply.progress)
        }
    }

    @Test
    fun clientWaitsSeventyFiveSeconds() {
        assertEquals(75_000L, HttpConfig(baseUrl = "http://127.0.0.1").timeoutMs)
    }

    @Test
    fun immediateDoneSkipsPolling() {
        FakeBot(FakeBot.Mode.IMMEDIATE).use { server ->
            server.start()
            val reply = send(server, token = "test-token")
            assertEquals("done", reply.status)
            assertEquals(0, server.gets.get())
            assertEquals("Bearer test-token", server.auths.single())
        }
    }

    @Test
    fun errorStatusIsAReply() {
        FakeBot(FakeBot.Mode.ERROR).use { server ->
            server.start()
            val reply = send(server, token = "")
            assertEquals("error", reply.status)
            assertEquals("занято", reply.error)
        }
    }

    @Test
    fun refusedConnectionFailsFast() {
        val closed = ServerSocket(0)
        val port = closed.localPort
        closed.close()
        val transport = transport(port, connectTimeoutMs = 400, timeoutMs = 800)
        val failure = CountDownLatch(1)
        var reason = ""
        transport.start(object : BotTransport.Listener {
            override fun onReply(reply: ServerReply) = Unit
            override fun onFailure(messageId: String, reported: String) {
                reason = reported
                failure.countDown()
            }
        })
        transport.send(sampleMessage())
        assertTrue(failure.await(3, TimeUnit.SECONDS))
        assertTrue(reason.contains("соединения") || reason.contains("вовремя") || reason.contains("связи"))
        transport.stop()
    }

    @Test
    fun urls() {
        assertEquals("http://127.0.0.1:9/v1/messages", HttpUrls.postUrl("http://127.0.0.1:9/"))
        assertEquals("http://127.0.0.1:9/v1/messages", HttpUrls.postUrl("http://127.0.0.1:9/v1/messages"))
        assertEquals(
            "http://127.0.0.1:9/v1/messages/abc",
            HttpUrls.getUrl("http://127.0.0.1:9", "abc"),
        )
        assertEquals("http://***@host/v1", HttpUrls.safeUrl("http://user:pass@host/v1"))
    }

    private fun send(
        server: FakeBot,
        token: String,
        reportPending: (ServerReply) -> Unit = {},
    ): ServerReply {
        val transport = transport(server.port, token = token)
        val done = CountDownLatch(1)
        var reply: ServerReply? = null
        var failure: String? = null
        transport.start(object : BotTransport.Listener {
            override fun onReply(value: ServerReply) {
                reply = value
                done.countDown()
            }

            override fun onPending(value: ServerReply) {
                reportPending(value)
            }

            override fun onFailure(messageId: String, reason: String) {
                failure = reason
                done.countDown()
            }
        })
        try {
            transport.send(sampleMessage())
            assertTrue(failure ?: "timeout", done.await(4, TimeUnit.SECONDS))
            return reply ?: error(failure ?: "no reply")
        } finally {
            transport.stop()
        }
    }

    private fun transport(
        port: Int,
        token: String = "",
        connectTimeoutMs: Int = 2_000,
        timeoutMs: Long = 3_000,
    ): HttpTransport {
        return HttpTransport(
            configProvider = {
                HttpConfig(
                    baseUrl = "http://127.0.0.1:$port",
                    bearerToken = token,
                    pollIntervalMs = 20,
                    timeoutMs = timeoutMs,
                    connectTimeoutMs = connectTimeoutMs,
                    readTimeoutMs = 2_000,
                )
            },
        )
    }

    private fun sampleMessage(): ClientMessage {
        return ClientMessage(
            id = "msg-1",
            text = "котики",
            locale = "ru-RU",
            timestamp = 20L,
        )
    }

    private class FakeBot(private val mode: Mode) : AutoCloseable {
        enum class Mode { POLL, IMMEDIATE, ERROR, PROGRESS }

        private val server = ServerSocket(0)
        val port: Int = server.localPort
        val bodies = CopyOnWriteArrayList<String>()
        val auths = CopyOnWriteArrayList<String?>()
        val gets = AtomicInteger()
        private val thread = Thread(::serve).apply { isDaemon = true; name = "fake-bot" }

        fun start() = thread.start()

        private fun serve() {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: Exception) {
                    return
                }
                Thread {
                    try {
                        handle(socket)
                    } catch (_: Exception) {
                    }
                }.apply { isDaemon = true }.start()
            }
        }

        private fun handle(socket: Socket) {
            socket.use { client ->
                client.soTimeout = 3_000
                val input = client.getInputStream()
                val header = ByteArrayOutputStream()
                while (true) {
                    val current = header.toByteArray()
                    if (current.size >= 4 &&
                        current[current.size - 4] == '\r'.code.toByte() &&
                        current[current.size - 3] == '\n'.code.toByte() &&
                        current[current.size - 2] == '\r'.code.toByte() &&
                        current[current.size - 1] == '\n'.code.toByte()
                    ) {
                        break
                    }
                    val next = input.read()
                    if (next < 0) return
                    header.write(next)
                    if (header.size() > 65_536) return
                }
                val head = header.toString(Charsets.UTF_8.name()).substringBefore("\r\n\r\n")
                val lines = head.split("\r\n")
                val request = lines.first().split(" ")
                val method = request[0]
                var length = 0
                var auth: String? = null
                for (line in lines.drop(1)) {
                    val colon = line.indexOf(':')
                    if (colon <= 0) continue
                    val name = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    if (name == "content-length") length = value.toInt()
                    if (name == "authorization") auth = value
                }
                val bodyBytes = ByteArray(length)
                var offset = 0
                while (offset < length) {
                    val read = input.read(bodyBytes, offset, length - offset)
                    if (read < 0) break
                    offset += read
                }
                val body = String(bodyBytes, 0, offset, Charsets.UTF_8)
                auths += auth
                val response = when {
                    method == "POST" && mode == Mode.IMMEDIATE -> doneBody(body)
                    method == "POST" -> {
                        bodies += body
                        """{"id":"${Protocol.parseClient(body).id}","status":"pending"}"""
                    }
                    method == "GET" && mode == Mode.PROGRESS -> {
                        when (gets.incrementAndGet()) {
                            1 -> """{"id":"msg-1","status":"pending"}"""
                            2 -> """{"id":"msg-1","status":"pending","text":"Вспоминаю название…","progress":"recall"}"""
                            3 -> """{"id":"msg-1","status":"pending","text":"Сверяю год…","progress":2}"""
                            else -> doneBody("""{"id":"msg-1","text":"","locale":"ru-RU","timestamp":1}""")
                        }
                    }
                    method == "GET" && mode == Mode.ERROR -> {
                        gets.incrementAndGet()
                        """{"id":"msg-1","status":"error","error":"занято"}"""
                    }
                    method == "GET" -> {
                        gets.incrementAndGet()
                        doneBody("""{"id":"msg-1","text":"","locale":"ru-RU","timestamp":1}""")
                    }
                    else -> """{"id":"x","status":"error","error":"bad method"}"""
                }
                val bytes = response.toByteArray(Charsets.UTF_8)
                val status = if (method == "POST" && mode != Mode.IMMEDIATE) "202 Accepted" else "200 OK"
                val raw = "HTTP/1.1 $status\r\nContent-Type: application/json; charset=utf-8\r\n" +
                    "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                val output = client.getOutputStream()
                output.write(raw.toByteArray(Charsets.US_ASCII))
                output.write(bytes)
                output.flush()
            }
        }

        private fun doneBody(requestJson: String): String {
            val id = try {
                Protocol.parseClient(requestJson).id
            } catch (_: Exception) {
                "msg-1"
            }
            return Protocol.encodeReply(
                ServerReply(
                    id = id,
                    status = "done",
                    text = "Нашёл",
                    cards = listOf(
                        ResultCard(
                            type = "youtube",
                            title = "Котики",
                            videoId = "abcdefghijk",
                            openUrl = "https://www.youtube.com/watch?v=abcdefghijk",
                        ),
                    ),
                ),
            )
        }

        override fun close() {
            server.close()
        }
    }
}
