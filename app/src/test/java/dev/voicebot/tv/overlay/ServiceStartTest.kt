package dev.voicebot.tv.overlay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceStartTest {
    @Test
    fun aRestartDoesNotReplayTheCommandThatWasInFlight() {
        assertFalse(ServiceStart.shouldReplay(hasIntent = false, redelivery = false))
        assertFalse(ServiceStart.shouldReplay(hasIntent = true, redelivery = true))
        assertTrue(ServiceStart.shouldReplay(hasIntent = true, redelivery = false))
    }
}
