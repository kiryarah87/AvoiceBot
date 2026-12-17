package dev.voicebot.tv.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelBindTest {
    @Test
    fun showTurnBindsNoCards() {
        assertFalse(PanelBind.bindsOnShowTurn())
        assertEquals("panel firstFrame ms=842", PanelTiming.firstFrameLine(842))
        assertEquals("panel firstFrame ms=0", PanelTiming.firstFrameLine(0))
    }

    @Test
    fun newestMessageIsSlicedFirstAndHistoryFollows() {
        val counts = listOf(0, 1, 5)
        val slices = PanelBind.slices(counts)
        assertEquals(
            listOf(
                PanelBind.Slice(2, 0, 2),
                PanelBind.Slice(2, 2, 4),
                PanelBind.Slice(2, 4, 5),
                PanelBind.Slice(1, 0, 1),
                PanelBind.Slice(0, 0, 0),
            ),
            slices,
        )
        assertTrue(slices.first().cardUntil - slices.first().cardFrom <= PanelBind.CARDS_PER_TURN)
    }

    @Test
    fun aWatchlistDoesNotLandInOneTurn() {
        val slices = PanelBind.slices(listOf(40))
        assertEquals(20, slices.size)
        assertEquals(PanelBind.Slice(0, 0, 2), slices.first())
        assertEquals(PanelBind.Slice(0, 38, 40), slices.last())
        val covered = slices.sumOf { it.cardUntil - it.cardFrom }
        assertEquals(40, covered)
        assertTrue(slices.all { it.cardUntil - it.cardFrom <= PanelBind.CARDS_PER_TURN })
    }

    @Test
    fun anAppendKeepsTranscriptOrder() {
        val tail = PanelBind.chronological(listOf(0, 3), indexOffset = 4)
        assertEquals(
            listOf(
                PanelBind.Slice(4, 0, 0),
                PanelBind.Slice(5, 0, 2),
                PanelBind.Slice(5, 2, 3),
            ),
            tail,
        )
    }

    @Test
    fun theWarmPoolIsBuiltALittleAtATime() {
        assertTrue(PanelBind.POOL_TARGET > PanelBind.CARDS_PER_TURN)
        assertTrue(PanelBind.WARM_PER_TURN <= PanelBind.CARDS_PER_TURN)
        assertEquals(2, PanelBind.WARM_PER_TURN)
    }
}
