package dev.voicebot.tv.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayDutyTest {
    @Test
    fun serviceStaysUpWhileThePanelIsVisibleOrARequestIsPending() {
        assertFalse(OverlayDuty.keepAlive(panelVisible = false, pending = false))
        assertTrue(OverlayDuty.keepAlive(panelVisible = true, pending = false))
        assertTrue(OverlayDuty.keepAlive(panelVisible = false, pending = true))
        assertTrue(OverlayDuty.keepAlive(panelVisible = true, pending = true))
    }

    @Test
    fun keepWarmHoldsTheServiceWhenThePanelIsHidden() {
        assertTrue(OverlayDuty.keepAlive(panelVisible = false, pending = false, warm = true))
        assertFalse(OverlayDuty.keepAlive(panelVisible = false, pending = false, warm = false))
    }

    @Test
    fun microphoneTypeStaysWhileThePanelIsOpenOrSpeechIsActive() {
        assertFalse(OverlayDuty.holdMicrophone(listening = false, panelVisible = false))
        assertTrue(OverlayDuty.holdMicrophone(listening = true, panelVisible = false))
        assertTrue(OverlayDuty.holdMicrophone(listening = false, panelVisible = true))
        assertTrue(OverlayDuty.holdMicrophone(listening = true, panelVisible = true))
        assertTrue(OverlayDuty.holdMicrophone(listening = false, panelVisible = false, armed = true))
    }

    @Test
    fun hiddenRequestShowsThePanelWhenTheFullChatIsNotOnScreen() {
        assertTrue(OverlayDuty.showResult(panelVisible = false, mainResumed = false))
        assertFalse(OverlayDuty.showResult(panelVisible = true, mainResumed = false))
        assertFalse(OverlayDuty.showResult(panelVisible = false, mainResumed = true))
    }

    @Test
    fun pillIsAbout520DpWide() {
        assertEquals(520, OverlayDuty.pillWidthPx(1920, 1f))
        assertEquals(400, OverlayDuty.pillWidthPx(448, 1f))
    }

    @Test
    fun panelIsAboutAThirdOfA1080pScreen() {
        assertEquals(633, OverlayDuty.panelWidthPx(1920))
        assertEquals(1, OverlayDuty.panelWidthPx(1))
    }

    @Test
    fun wakeLockCoversTheHttpPoll() {
        assertEquals(90_000L, OverlayDuty.REQUEST_WAKE_MS)
        assertTrue(OverlayDuty.REQUEST_WAKE_MS > 75_000L)
    }
}
