package dev.voicebot.tv.session

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingRequestsTest {
    @Test
    fun firstBeginAndLastEndAreTheEdges() {
        val requests = PendingRequests()
        assertFalse(requests.isPending())
        assertTrue(requests.begin())
        assertFalse(requests.begin())
        assertTrue(requests.isPending())
        assertFalse(requests.end())
        assertTrue(requests.isPending())
        assertTrue(requests.end())
        assertFalse(requests.isPending())
        assertFalse(requests.end())
    }
}
