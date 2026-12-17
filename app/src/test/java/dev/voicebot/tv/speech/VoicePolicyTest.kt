package dev.voicebot.tv.speech

import dev.voicebot.tv.overlay.OverlayWindow
import dev.voicebot.tv.voice.MicRelease
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicePolicyTest {
    @Test
    fun trampolineFinishesWhenTheMicrophoneServiceIsUp() {
        assertFalse(MicRelease.shouldFinish(microphoneForeground = false, speechReady = false, elapsedMs = 0))
        assertTrue(MicRelease.shouldFinish(microphoneForeground = true, speechReady = false, elapsedMs = 10))
        assertTrue(MicRelease.shouldFinish(microphoneForeground = false, speechReady = true, elapsedMs = 10))
        assertTrue(MicRelease.shouldFinish(microphoneForeground = true, speechReady = true, elapsedMs = 10))
        assertTrue(MicRelease.shouldFinish(microphoneForeground = true, speechReady = false, elapsedMs = 1_499))
        assertTrue(MicRelease.shouldFinish(microphoneForeground = false, speechReady = false, elapsedMs = 1_500))
        assertEquals(1_500L, MicRelease.TIMEOUT_MS)
    }

    @Test
    fun automaticRecognizerTriesKatnissThenGoogleThenOnDevice() {
        val katniss = "com.google.android.katniss/com.google.android.katniss.KatnissRecognitionService"
        val google = RecognizerRoute.GOOGLE_COMPONENT
        val auto = RecognizerRoute.attempts("", onDeviceAvailable = true, knownIds = listOf(katniss, google))
        assertEquals(listOf(katniss, google, RecognizerRoute.ON_DEVICE), auto.map { it.id })
        assertEquals(listOf(0L, 300L, 1_000L), auto.map { it.delayBeforeMs })
        assertTrue(auto[0].preferOffline)
        assertFalse(auto[1].preferOffline)
        assertTrue(auto[2].preferOffline)

        val offline = RecognizerRoute.attempts("", onDeviceAvailable = false, knownIds = emptyList())
        assertEquals(listOf(RecognizerRoute.SYSTEM, RecognizerRoute.GOOGLE_COMPONENT), offline.map { it.id })

        val googleFirst = RecognizerRoute.attempts(RecognizerRoute.GOOGLE, onDeviceAvailable = true, knownIds = listOf(katniss, google))
        assertEquals(google, googleFirst.first().id)
        val deviceFirst = RecognizerRoute.attempts(RecognizerRoute.ON_DEVICE, onDeviceAvailable = true, knownIds = listOf(katniss))
        assertEquals(RecognizerRoute.ON_DEVICE, deviceFirst.first().id)
    }

    @Test
    fun networkFailuresAdvanceAndPermissionErrorsDoNot() {
        assertTrue(RecognizerRoute.shouldAdvance(SpeechErrors.NETWORK))
        assertTrue(RecognizerRoute.shouldAdvance(SpeechErrors.NETWORK_TIMEOUT))
        assertTrue(RecognizerRoute.shouldAdvance(SpeechErrors.SERVER))
        assertTrue(RecognizerRoute.shouldAdvance(SpeechErrors.SERVER_DISCONNECTED))
        assertFalse(RecognizerRoute.shouldAdvance(SpeechErrors.INSUFFICIENT_PERMISSIONS))
        assertFalse(RecognizerRoute.shouldAdvance(SpeechErrors.AUDIO))
        assertFalse(RecognizerRoute.shouldAdvance(SpeechErrors.NO_MATCH))
        assertFalse(RecognizerRoute.shouldAdvance(SpeechErrors.SPEECH_TIMEOUT))
        assertEquals(9, SpeechErrors.INSUFFICIENT_PERMISSIONS)
        assertEquals("ERROR_INSUFFICIENT_PERMISSIONS", SpeechErrors.name(9))
        assertEquals(RecognizerRoute.KATNISS, RecognizerRoute.normalizeSetting("com.google.android.katniss/.KatnissRecognitionService"))
        assertEquals(RecognizerRoute.GOOGLE, RecognizerRoute.normalizeSetting(RecognizerRoute.GOOGLE_COMPONENT))
        assertEquals("", RecognizerRoute.normalizeSetting("com.example/.Other"))
        assertEquals(RecognizerRoute.ON_DEVICE, RecognizerRoute.normalizeSetting(RecognizerRoute.ON_DEVICE))
    }

    @Test
    fun appOpForegroundModeIsNamed() {
        assertEquals("foreground", AppOpModes.name(AppOpModes.FOREGROUND))
        assertEquals("allowed", AppOpModes.name(AppOpModes.ALLOWED))
        assertEquals(4, AppOpModes.FOREGROUND)
    }

    @Test
    fun overlayWindowStaysFocusable() {
        val flags = OverlayWindow.flags()
        assertEquals(0, flags and android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        assertTrue(flags and android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL != 0)
    }
}
