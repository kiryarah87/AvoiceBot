package dev.voicebot.tv.transport

import dev.voicebot.tv.data.TranscriptStore
import dev.voicebot.tv.protocol.ClientMessage
import dev.voicebot.tv.protocol.Protocol
import dev.voicebot.tv.protocol.ResultCard
import dev.voicebot.tv.protocol.ServerReply
import dev.voicebot.tv.protocol.TranscriptMessage
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DebugMailboxTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun outboxIsJsonLinesAndInboxIsDeliveredOnce() {
        val internal = folder.newFolder("internal")
        val external = folder.newFolder("external")
        val logs = mutableListOf<String>()
        val mailbox = DebugMailbox(internal, external) { logs += it }
        mailbox.ensure()
        mailbox.appendOutbox(
            ClientMessage(id = "u1", text = "привет", locale = "ru-RU", timestamp = 10L),
        )
        mailbox.appendOutbox(
            ClientMessage(id = "u2", text = "ещё", locale = "ru-RU", timestamp = 11L),
        )
        val lines = File(internal, "outbox.jsonl").readLines()
        assertEquals(2, lines.size)
        assertEquals("привет", Protocol.parseClient(lines[0]).text)
        assertEquals(lines, File(external, "outbox.jsonl").readLines())
        assertTrue(logs.any { it.startsWith("OUTBOX ") && it.contains("привет") })

        assertNull(mailbox.pollInbox())
        val reply = ServerReply(
            id = "u2",
            status = "done",
            text = "вот",
            cards = listOf(ResultCard(type = "youtube", title = "Ролик", videoId = "abcdefghijk")),
        )
        File(external, "inbox.json").writeText(Protocol.encodeReply(reply))
        val got = mailbox.pollInbox()
        assertEquals(reply, got)
        assertNull(mailbox.pollInbox())

        val again = reply.copy(text = "ещё раз")
        File(internal, "inbox.json").writeText(Protocol.encodeReply(again))
        assertEquals("ещё раз", mailbox.pollInbox()?.text)
    }

    @Test
    fun stampSkipsTheSameInboxAfterRestart() {
        val internal = folder.newFolder("internal")
        val mailbox = DebugMailbox(internal, null)
        mailbox.ensure()
        val reply = ServerReply(id = "u1", status = "done", text = "ок")
        File(internal, "inbox.json").writeText(Protocol.encodeReply(reply))
        assertEquals("ок", mailbox.pollInbox()?.text)
        val restarted = DebugMailbox(internal, null)
        restarted.ensure()
        assertNull(restarted.pollInbox())
    }

    @Test
    fun transcriptSurvivesANewStore() {
        val file = File(folder.newFolder("data"), "transcript.json")
        val store = TranscriptStore(file)
        store.add(
            TranscriptMessage(
                id = "u1",
                role = "user",
                text = "найди",
                cards = emptyList(),
                timestamp = 1L,
            ),
        )
        store.add(
            TranscriptMessage(
                id = "u1",
                role = "bot",
                text = "нашёл",
                cards = listOf(ResultCard(type = "film", title = "Фильм", openUrl = "https://example.com")),
                timestamp = 2L,
            ),
        )
        val loaded = TranscriptStore(file).snapshot()
        assertEquals(2, loaded.size)
        assertEquals("film", loaded[1].cards.single().type)
        assertEquals("нашёл", loaded[1].text)
    }
}
