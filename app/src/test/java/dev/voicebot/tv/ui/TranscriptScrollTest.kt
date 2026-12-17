package dev.voicebot.tv.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class TranscriptScrollTest {
    @Test
    fun shortTranscriptStaysAtTheTop() {
        assertEquals(0, TranscriptScroll.offset(viewport = 400, content = 180, latestTop = 90))
        assertEquals(0, TranscriptScroll.offset(viewport = 400, content = 400, latestTop = 200))
    }

    @Test
    fun longTranscriptOpensAtTheStartOfTheLatestMessage() {
        assertEquals(220, TranscriptScroll.offset(viewport = 400, content = 900, latestTop = 220))
        assertEquals(500, TranscriptScroll.offset(viewport = 400, content = 900, latestTop = 700))
    }
}
