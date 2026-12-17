package dev.voicebot.tv.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class CardLayoutTest {
    @Test
    fun filmPosterIsPortraitAndOtherCardsAreWide() {
        assertEquals(64 to 96, CardLayout.posterDp("film"))
        assertEquals(64 to 96, CardLayout.posterDp(" Film "))
        assertEquals(112 to 63, CardLayout.posterDp("youtube"))
        assertEquals(112 to 63, CardLayout.posterDp("generic"))
    }

    @Test
    fun resultListStopsAtTwelve() {
        assertEquals(12, CardLayout.MAX_RESULTS)
    }
}
