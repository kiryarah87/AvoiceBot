package dev.voicebot.tv.speech

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import dev.voicebot.tv.Logx
import dev.voicebot.tv.R
import dev.voicebot.tv.data.SettingsStore

/**
 * @param context an activity or the overlay view context. Recognition is attributed
 * to that context. Do not pass the application context.
 */
class SpeechInput(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var boundChoice: String? = null
    private var generation = 0
    private var needsFresh = false
    private var runningListener: ((Boolean) -> Unit)? = null
    private var attempts = emptyList<RecognizerRoute.Attempt>()
    private var attemptIndex = 0
    private var sessionGen = 0
    private var liveToken = 0
    private var onPartialCb: (String) -> Unit = {}
    private var onFinalCb: (String) -> Unit = {}
    private var onErrorCb: (String) -> Unit = {}
    private var onLevelCb: (Float) -> Unit = {}
    private var onReadyCb: () -> Unit = {}
    private var onEndCb: () -> Unit = {}
    private var freshUsed = false
    private var hopped = false
    private var lastPartial = ""
    private val retry = Runnable { runAttempt(attemptIndex) }
    private val attemptCap = Runnable { onAttemptCap() }
    private val resultGrace = Runnable { onSpeechEndedWithoutResult() }

    var isListening: Boolean = false
        private set

    fun setRunningListener(listener: ((Boolean) -> Unit)?) {
        runningListener = listener
    }

    /** Binds the first recognizer ahead of the mic press. Does not open the microphone. */
    fun warm() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { warm() }
            return
        }
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.i(Logx.TAG, "Speech recognizer not warmed: RECORD_AUDIO is not granted yet")
            return
        }
        val plan = plan()
        val first = plan.firstOrNull() ?: return
        Log.i(Logx.TAG, "Speech recognizer warm choice=${first.id} steps=${plan.joinToString { it.id }}")
        ensureRecognizer(first.id)
    }

    fun start(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        reportError: (String) -> Unit,
        onLevel: (Float) -> Unit = {},
        onReady: () -> Unit = {},
        onEnd: () -> Unit = {},
    ) {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "SpeechRecognizer must be used on the main thread"
        }
        main.removeCallbacks(retry)
        main.removeCallbacks(attemptCap)
        main.removeCallbacks(resultGrace)
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(
                Logx.TAG,
                "RECORD_AUDIO is not granted. Speech recognition cannot start. Text input remains available.",
            )
            setListening(false)
            reportError(context.getString(R.string.speech_error_permission))
            return
        }
        onPartialCb = onPartial
        onFinalCb = onFinal
        onErrorCb = reportError
        onLevelCb = onLevel
        onReadyCb = onReady
        onEndCb = onEnd
        if (needsFresh || isListening) retire()
        freshUsed = false
        hopped = false
        lastPartial = ""
        attempts = plan()
        attemptIndex = 0
        sessionGen = ++generation
        if (attempts.isEmpty()) {
            reportError(context.getString(R.string.speech_unavailable))
            return
        }
        runAttempt(0)
    }

    /** Stops the current session and keeps the recognizer bound for the next press. */
    fun stop() {
        if (!isListening && attemptIndex == 0) {
            main.removeCallbacks(retry)
            main.removeCallbacks(attemptCap)
            main.removeCallbacks(resultGrace)
            return
        }
        main.removeCallbacks(retry)
        main.removeCallbacks(attemptCap)
        main.removeCallbacks(resultGrace)
        generation += 1
        liveToken += 1
        needsFresh = recognizer != null
        setListening(false)
        val current = recognizer ?: return
        try {
            current.cancel()
        } catch (_: Exception) {
        }
    }

    fun destroy() {
        main.removeCallbacks(retry)
        main.removeCallbacks(attemptCap)
        main.removeCallbacks(resultGrace)
        generation += 1
        setListening(false)
        val current = recognizer ?: return
        recognizer = null
        boundChoice = null
        try {
            current.cancel()
        } catch (_: Exception) {
        }
        try {
            current.destroy()
        } catch (_: Exception) {
        }
    }

    private fun plan(): List<RecognizerRoute.Attempt> {
        val services = RecognitionCatalog.query(context.packageManager)
        val onDevice = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        val saved = RecognizerRoute.normalizeSetting(SettingsStore.read(context).recognizerId)
        val steps = RecognizerRoute.attempts(saved, onDevice, services.map { it.id })
        Log.i(
            Logx.TAG,
            "Recognition onDevice=$onDevice setting=${saved.ifEmpty { "auto" }} " +
                "steps=${steps.joinToString { it.id }} " +
                "services=${services.joinToString { "${it.label}=${it.id}" }.ifEmpty { "none" }}",
        )
        return steps
    }

    private fun runAttempt(index: Int) {
        if (index != attemptIndex || sessionGen != generation) return
        val attempt = attempts.getOrNull(index) ?: return
        val token = ++liveToken
        val created = ensureRecognizer(attempt.id)
        if (created == null) {
            Log.w(Logx.TAG, "SpeechRecognizer create failed component=${attempt.id}")
            advance(attempt, token, SpeechErrors.CLIENT, "create failed")
            return
        }
        created.setRecognitionListener(listener(attempt, sessionGen, token))
        if (!listen(created, recognizeIntent(attempt.preferOffline))) {
            advance(attempt, token, SpeechErrors.CLIENT, "startListening failed")
            return
        }
        main.removeCallbacks(attemptCap)
        main.postDelayed(attemptCap, SpeechRetry.ATTEMPT_LIMIT_MS)
    }

    private fun listener(attempt: RecognizerRoute.Attempt, session: Int, token: Int) = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (session != generation) return
            Log.i(
                Logx.TAG,
                "SpeechRecognizer ready component=${attempt.id} preferOffline=${attempt.preferOffline}",
            )
            TriggerTrace.mark("recognizer ready")
            onReadyCb()
        }

        override fun onBeginningOfSpeech() = Unit

        override fun onRmsChanged(rmsdB: Float) {
            if (session != generation) return
            onLevelCb(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            if (session != generation) return
            onEndCb()
            main.removeCallbacks(attemptCap)
            main.removeCallbacks(resultGrace)
            main.postDelayed(resultGrace, SpeechRetry.RESULT_GRACE_MS)
        }

        override fun onError(error: Int) {
            if (session != generation || token != liveToken) return
            val name = SpeechErrors.name(error)
            Log.w(
                Logx.TAG,
                "SpeechRecognizer error code=$error ($name) component=${attempt.id}: ${messageFor(error)}",
            )
            if (error == SpeechErrors.INSUFFICIENT_PERMISSIONS) {
                Log.w(Logx.TAG, "RECORD_AUDIO app-op at failure: ${VoiceDiagnostics.appOpSummary(context)}")
            }
            advance(attempt, token, error, name)
        }

        override fun onResults(results: Bundle?) {
            if (session != generation) return
            main.removeCallbacks(attemptCap)
            main.removeCallbacks(resultGrace)
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            setListening(false)
            if (text.isEmpty()) {
                val heard = lastPartial.trim()
                if (heard.isNotEmpty()) {
                    Log.i(Logx.TAG, "SpeechRecognizer final from partial length=${heard.length} component=${attempt.id}")
                    onFinalCb(heard)
                } else {
                    Log.w(Logx.TAG, "SpeechRecognizer returned an empty result. Text input remains available.")
                    onErrorCb(context.getString(R.string.speech_missed))
                }
            } else {
                Log.i(Logx.TAG, "SpeechRecognizer final length=${text.length} component=${attempt.id}")
                onFinalCb(text)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (session != generation) return
            val text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (text.isNotEmpty()) {
                lastPartial = text
                onPartialCb(text)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun advance(failed: RecognizerRoute.Attempt, token: Int, error: Int, name: String) {
        if (token != liveToken || sessionGen != generation) return
        liveToken += 1
        main.removeCallbacks(attemptCap)
        main.removeCallbacks(retry)
        main.removeCallbacks(resultGrace)
        if (SpeechRetry.silence(error)) {
            cancelListening()
            setListening(false)
            onErrorCb(context.getString(R.string.speech_missed))
            return
        }
        if (SpeechRetry.recreate(error, freshUsed)) {
            freshUsed = true
            discardRecognizer()
            Log.w(Logx.TAG, "SpeechRecognizer recreating after $name on ${failed.id}")
            main.postDelayed(retry, SpeechRetry.FRESH_DELAY_MS)
            return
        }
        val next = attemptIndex + 1
        if (SpeechRetry.hop(error) && !hopped && next < attempts.size) {
            hopped = true
            val upcoming = attempts[next]
            attemptIndex = next
            discardRecognizer()
            Log.w(
                Logx.TAG,
                "SpeechRecognizer retry in ${upcoming.delayBeforeMs}ms " +
                    "after $name on ${failed.id} -> ${upcoming.id}",
            )
            main.postDelayed(retry, upcoming.delayBeforeMs)
            return
        }
        discardRecognizer()
        setListening(false)
        onErrorCb(messageFor(error))
    }

    private fun onAttemptCap() {
        if (sessionGen != generation || !isListening) return
        val attempt = attempts.getOrNull(attemptIndex) ?: return
        Log.w(
            Logx.TAG,
            "SpeechRecognizer no result in ${SpeechRetry.ATTEMPT_LIMIT_MS}ms component=${attempt.id}",
        )
        val heard = lastPartial.trim()
        if (heard.isNotEmpty()) {
            deliverHeard(heard)
            return
        }
        advance(attempt, liveToken, SpeechErrors.SPEECH_TIMEOUT, "attempt-cap")
    }

    private fun onSpeechEndedWithoutResult() {
        if (sessionGen != generation || !isListening) return
        val attempt = attempts.getOrNull(attemptIndex) ?: return
        Log.i(Logx.TAG, "SpeechRecognizer end of speech without a result component=${attempt.id}")
        val heard = lastPartial.trim()
        if (heard.isNotEmpty()) {
            deliverHeard(heard)
            return
        }
        advance(attempt, liveToken, SpeechErrors.NO_MATCH, "end-of-speech")
    }

    /** Keeps the bound recognizer and submits the words already heard. */
    private fun deliverHeard(text: String) {
        liveToken += 1
        main.removeCallbacks(attemptCap)
        main.removeCallbacks(retry)
        main.removeCallbacks(resultGrace)
        cancelListening()
        setListening(false)
        onFinalCb(text)
    }

    private fun cancelListening() {
        val current = recognizer ?: return
        try {
            current.cancel()
        } catch (_: Exception) {
        }
    }

    private fun discardRecognizer() {
        val current = recognizer ?: return
        recognizer = null
        boundChoice = null
        try {
            current.cancel()
        } catch (_: Exception) {
        }
        try {
            current.destroy()
        } catch (_: Exception) {
        }
    }

    private fun listen(created: SpeechRecognizer, intent: Intent): Boolean {
        return try {
            created.startListening(intent)
            setListening(true)
            Log.i(
                Logx.TAG,
                "SpeechRecognizer startListening language=ru-RU component=${VoiceRuntime.recognizer} " +
                    "preferOffline=${intent.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)}",
            )
            true
        } catch (error: SecurityException) {
            Log.w(Logx.TAG, "SpeechRecognizer startListening SecurityException component=${VoiceRuntime.recognizer}", error)
            false
        } catch (error: Exception) {
            Log.e(Logx.TAG, "SpeechRecognizer startListening failed component=${VoiceRuntime.recognizer}", error)
            false
        }
    }

    private fun ensureRecognizer(choice: String): SpeechRecognizer? {
        recognizer?.let { existing ->
            if (boundChoice == choice) return existing
            try {
                existing.destroy()
            } catch (_: Exception) {
            }
            recognizer = null
            boundChoice = null
        }
        val created = try {
            openRecognizer(choice)
        } catch (error: Exception) {
            Log.e(Logx.TAG, "SpeechRecognizer create failed for $choice", error)
            null
        } ?: return null
        recognizer = created
        boundChoice = choice
        VoiceRuntime.recognizer = choice
        Log.i(Logx.TAG, "Speech recognizer bound: $choice")
        return created
    }

    private fun openRecognizer(choice: String): SpeechRecognizer {
        return when (choice) {
            RecognizerRoute.ON_DEVICE -> {
                if (Build.VERSION.SDK_INT >= 31) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(context)
                }
            }
            RecognizerRoute.SYSTEM -> SpeechRecognizer.createSpeechRecognizer(context)
            else -> {
                val component = ComponentName.unflattenFromString(choice)
                    ?: return SpeechRecognizer.createSpeechRecognizer(context)
                SpeechRecognizer.createSpeechRecognizer(context, component)
            }
        }
    }

    private fun recognizeIntent(preferOffline: Boolean): Intent {
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ru-RU")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PROMPT, context.getString(R.string.mic_listening))
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, preferOffline)
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                SpeechRetry.COMPLETE_SILENCE_MS,
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                SpeechRetry.POSSIBLY_COMPLETE_SILENCE_MS,
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS,
                SpeechRetry.MINIMUM_UTTERANCE_MS,
            )
        }
    }

    private fun retire() {
        main.removeCallbacks(retry)
        main.removeCallbacks(attemptCap)
        main.removeCallbacks(resultGrace)
        generation += 1
        needsFresh = false
        setListening(false)
        val current = recognizer ?: return
        recognizer = null
        boundChoice = null
        try {
            current.cancel()
        } catch (_: Exception) {
        }
        try {
            current.destroy()
        } catch (_: Exception) {
        }
    }

    private fun setListening(value: Boolean) {
        if (isListening == value) return
        isListening = value
        runningListener?.invoke(value)
    }

    private fun messageFor(error: Int): String {
        return when (error) {
            SpeechErrors.INSUFFICIENT_PERMISSIONS -> context.getString(R.string.speech_error_insufficient)
            SpeechErrors.AUDIO -> context.getString(R.string.speech_error_audio)
            SpeechErrors.NETWORK,
            SpeechErrors.NETWORK_TIMEOUT,
            SpeechErrors.SERVER_DISCONNECTED,
            -> context.getString(R.string.speech_error_network)
            SpeechErrors.SERVER -> context.getString(R.string.speech_error_server)
            SpeechErrors.CLIENT -> context.getString(R.string.speech_error_client)
            SpeechErrors.SPEECH_TIMEOUT -> context.getString(R.string.speech_error_timeout)
            SpeechErrors.NO_MATCH -> context.getString(R.string.speech_error_nomatch)
            SpeechErrors.RECOGNIZER_BUSY -> context.getString(R.string.speech_error_busy)
            SpeechErrors.TOO_MANY_REQUESTS -> context.getString(R.string.speech_error_many)
            SpeechErrors.LANGUAGE_NOT_SUPPORTED,
            SpeechErrors.LANGUAGE_UNAVAILABLE,
            -> context.getString(R.string.speech_error_language)
            else -> context.getString(R.string.speech_error_generic, error)
        }
    }

    companion object {
        fun probe(context: Context) {
            val service = Settings.Secure.getString(context.contentResolver, "voice_recognition_service")
            val available = SpeechRecognizer.isRecognitionAvailable(context)
            val onDevice = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
            val granted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            val services = RecognitionCatalog.query(context.packageManager)
                .joinToString { "${it.label}=${it.id}" }
                .ifEmpty { "none" }
            Log.i(
                Logx.TAG,
                "Speech probe available=$available onDevice=$onDevice recordAudioGranted=$granted " +
                    "voice_recognition_service=$service services=$services. " +
                    "The app does not replace or disable the system recognition service.",
            )
        }
    }
}
