package dev.voicebot.tv.session

import dev.voicebot.tv.protocol.ServerReply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class InterimUpdateTest {
    @Test
    fun pendingTextBecomesTheInterimLineAndReplacesItWhenTheTextChanges() {
        val silent = ServerReply(id = "1", status = "pending")
        assertNull(InterimUpdate.apply(null, silent))

        val recall = ServerReply(
            id = "1",
            status = "pending",
            text = "Вспоминаю название…",
            progress = "recall",
        )
        val first = InterimUpdate.apply(null, recall)
        assertEquals("Вспоминаю название…", first?.text)
        assertEquals("recall", first?.progress)

        assertEquals(first, InterimUpdate.apply(first, recall))

        val year = ServerReply(id = "1", status = "pending", text = "Сверяю год…", progress = "2")
        val second = InterimUpdate.apply(first, year)
        assertEquals("Сверяю год…", second?.text)
        assertEquals("2", second?.progress)

        val dropped = InterimUpdate.apply(second, silent)
        assertSame(second, dropped)

        val done = ServerReply(id = "1", status = "done", text = "Нашёл")
        assertSame(second, InterimUpdate.apply(second, done))
    }
}
