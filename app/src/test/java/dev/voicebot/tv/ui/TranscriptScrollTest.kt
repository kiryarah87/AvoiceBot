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

    @Test
    fun theOpenPositionShowsTheLatestRequestFirst() {
        val roles = listOf("user", "bot", "user", "bot", "user", "bot", "user", "bot")
        val anchor = TranscriptScroll.anchorIndex(roles)
        assertEquals(6, anchor)
        val row = 300
        var scroll = TranscriptScroll.offset(viewport = 400, content = row * 2, latestTop = 0)
        assertEquals(0, scroll)
        val top = 6 * row
        scroll = TranscriptScroll.keepAnchor(scroll, previousTop = 0, top = top)
        val tops = List(roles.size) { index -> index * row }
        assertEquals(anchor, TranscriptScroll.firstVisible(tops, scroll))
    }

    @Test
    fun aLongMoveJumpsAndAShortFollowWhileOpenMaySmooth() {
        assertEquals(
            TranscriptScroll.Motion.JUMP,
            TranscriptScroll.motion(delta = 40, viewport = 400, panelSettled = false, atBottom = true),
        )
        assertEquals(
            TranscriptScroll.Motion.SMOOTH,
            TranscriptScroll.motion(delta = 40, viewport = 400, panelSettled = true, atBottom = true),
        )
        assertEquals(
            TranscriptScroll.Motion.JUMP,
            TranscriptScroll.motion(delta = 900, viewport = 400, panelSettled = true, atBottom = true),
        )
        assertEquals(
            TranscriptScroll.Motion.JUMP,
            TranscriptScroll.motion(delta = 20, viewport = 400, panelSettled = true, atBottom = false),
        )
    }
}
