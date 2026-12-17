package dev.voicebot.tv.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelScrollTest {
    @Test
    fun aPostedScrollRunsOnlyWhileThatRowIsStillInTheWindow() {
        val gate = PanelScroll()
        val token = gate.token()
        assertTrue(gate.allow(token, attachedToWindow = true, descendant = true))
        assertFalse(gate.allow(token, attachedToWindow = false, descendant = true))
        assertFalse(gate.allow(token, attachedToWindow = true, descendant = false))
    }

    @Test
    fun rebindCancelsAScrollThatWasAlreadyPosted() {
        val gate = PanelScroll()
        val token = gate.token()
        gate.cancel()
        assertFalse(gate.allow(token, attachedToWindow = true, descendant = true))
        assertTrue(gate.allow(gate.token(), attachedToWindow = true, descendant = true))
    }
}
