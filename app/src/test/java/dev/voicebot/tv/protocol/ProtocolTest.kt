package dev.voicebot.tv.protocol

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    @Test
    fun clientRoundTripKeepsRussianAndEscapes() {
        val message = ClientMessage(
            id = "abc-1",
            text = "скажи \"привет\"\nвторая",
            locale = "ru-RU",
            timestamp = 1_734_000_000_000L,
        )
        val parsed = Protocol.parseClient(Protocol.encodeClient(message))
        assertEquals(message, parsed)
    }

    @Test
    fun replyWithCardsRoundTrip() {
        val reply = ServerReply(
            id = "abc-1",
            status = "done",
            text = "Нашёл",
            cards = listOf(
                ResultCard(
                    type = "youtube",
                    title = "Ролик",
                    subtitle = "канал · 3:10",
                    imageUrl = "https://i.ytimg.com/vi/abcdefghijk/hqdefault.jpg",
                    openUrl = "https://www.youtube.com/watch?v=abcdefghijk",
                    videoId = "abcdefghijk",
                ),
                ResultCard(
                    type = "film",
                    title = "Фильм",
                    openUrl = "https://example.com/film",
                ),
            ),
        )
        val parsed = Protocol.parseReply(Protocol.encodeReply(reply))
        assertEquals(reply, parsed)
        assertNull(parsed.cards[1].imageUrl)
        assertNull(parsed.cards[1].videoId)
        assertNull(parsed.cards[0].sourcePackage)
    }

    @Test
    fun sourcePackageRoundTripAndPackageAlias() {
        val reply = Protocol.parseReply(
            """{"id":"1","status":"done","cards":[{"type":"film","title":"Фильм","package":"com.kino.app"}]}""",
        )
        assertEquals("com.kino.app", reply.cards.single().sourcePackage)
        val encoded = Protocol.parseReply(Protocol.encodeReply(reply))
        assertEquals("com.kino.app", encoded.cards.single().sourcePackage)
    }

    @Test
    fun missingStatusWithTextIsDone() {
        val parsed = Protocol.parseReply("""{"id":"1","text":"ок"}""")
        assertEquals("done", parsed.status)
        assertEquals("ок", parsed.text)
    }

    @Test
    fun pendingAndError() {
        val pending = Protocol.parseReply("""{"id":"1","status":"pending"}""")
        assertEquals("pending", pending.status)
        assertNull(pending.text)
        assertNull(pending.progress)
        val error = Protocol.parseReply("""{"id":"1","status":"error","error":"таймаут"}""")
        assertEquals("error", error.status)
        assertEquals("таймаут", error.error)
    }

    @Test
    fun pendingTextAndProgressAreKept() {
        val parsed = Protocol.parseReply(
            """{"id":"1","status":"pending","text":"Вспоминаю название…","progress":"recall"}""",
        )
        assertEquals("pending", parsed.status)
        assertEquals("Вспоминаю название…", parsed.text)
        assertEquals("recall", parsed.progress)
        assertEquals(parsed, Protocol.parseReply(Protocol.encodeReply(parsed)))
        val numbered = Protocol.parseReply(
            """{"id":"1","status":"pending","text":"Сверяю год…","progress":2}""",
        )
        assertEquals("2", numbered.progress)
        val fraction = Protocol.parseReply(
            """{"id":"1","status":"pending","text":"Ищу","progress":0.5}""",
        )
        assertEquals("0.5", fraction.progress)
    }

    @Test(expected = ProtocolException::class)
    fun unknownStatusIsRejected() {
        Protocol.parseReply("""{"id":"1","status":"later"}""")
    }

    @Test(expected = ProtocolException::class)
    fun cardWithoutTitleIsRejected() {
        Protocol.parseReply("""{"id":"1","status":"done","cards":[{"type":"youtube"}]}""")
    }

    @Test
    fun blankOptionalFieldsBecomeNull() {
        val parsed = Protocol.parseReply(
            """{"id":"1","status":"done","text":"","cards":[{"type":"generic","title":"A","subtitle":"","imageUrl":""}]}""",
        )
        assertNull(parsed.text)
        assertEquals("A", parsed.cards.single().title)
        assertNull(parsed.cards.single().subtitle)
        assertNull(parsed.cards.single().imageUrl)
    }

    @Test
    fun sampleAssetMatchesTheDocumentedShape() {
        val file = sampleFile()
        val reply = Protocol.parseReply(file.readText(Charsets.UTF_8))
        assertEquals("done", reply.status)
        assertEquals(3, reply.cards.size)
        assertEquals("youtube", reply.cards[0].type)
        assertEquals("aqz-KE-bpKQ", reply.cards[0].videoId)
        assertEquals("film", reply.cards[1].type)
        assertEquals("Прибытие", reply.cards[1].title)
        assertEquals("generic", reply.cards[2].type)
        assertTrue(reply.text!!.contains("voiceBot"))
    }

    @Test
    fun resumeCardKeepsSourcePackageAndOpenUrl() {
        val samples = listOf(
            "mobi.zona" to "https://mobi.zona/movie/5927239",
            "org.smarttube.stable" to "https://www.youtube.com/watch?v=abcdefghijk",
            "ru.yourok.num" to "intent://play#Intent;package=ru.yourok.num;end",
            "com.seena.app" to "seena://play/12",
            "ru.astroapps.hdrezka" to "https://example.com/hdrezka/1",
            "net.gtvbox.videoplayer" to "intent://file#Intent;package=net.gtvbox.videoplayer;end",
            "com.lazycatsoftware.lmd" to "https://example.com/lmd/1",
        )
        samples.forEach { (pkg, url) ->
            val reply = ServerReply(
                id = "1",
                status = "done",
                cards = listOf(
                    ResultCard(type = "film", title = "Фильм", openUrl = url, sourcePackage = pkg),
                ),
            )
            val parsed = Protocol.parseReply(Protocol.encodeReply(reply))
            assertEquals(pkg, parsed.cards.single().sourcePackage)
            assertEquals(url, parsed.cards.single().openUrl)
        }
    }

    private fun sampleFile(): File {
        val candidates = listOf(
            File("src/main/assets/sample-reply.json"),
            File("app/src/main/assets/sample-reply.json"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("sample-reply.json missing, cwd=${File(".").absolutePath}")
    }
}
