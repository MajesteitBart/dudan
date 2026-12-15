package nl.bartvandermeeren.dudan.voice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import nl.bartvandermeeren.dudan.appContainer
import nl.bartvandermeeren.dudan.data.SttEngine

/**
 * One-utterance speech capture with live level and partial transcript. Main thread only. Uses
 * Orukeet on the phone when it's switched on and downloaded, and Android's recognizer otherwise.
 */
class SpeechInput(private val context: Context) {
    enum class Phase { Idle, Starting, Listening, Processing }

    private val _phase = MutableStateFlow(Phase.Idle)
    val phase: StateFlow<Phase> = _phase.asStateFlow()

    /** Input level from 0 to 1, for the waveform. */
    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level.asStateFlow()

    private val _partial = MutableStateFlow("")
    val partial: StateFlow<String> = _partial.asStateFlow()

    private var recognizer: SpeechRecognizer? = null
    private var local: LocalSpeechSession? = null
    private var onResult: ((String) -> Unit)? = null
    private var onError: ((Int) -> Unit)? = null
    private var onListening: (() -> Unit)? = null

    val isActive: Boolean get() = _phase.value != Phase.Idle

    /**
     * This voice input went to the phone's recognizer; stays set after it ended, until the next start.
     * That recognizer records in its own process, so it doesn't get the audio after a wake word: it
     * only hears what's said once it listens.
     */
    var usesPhoneRecognizer = false
        private set

    private var language: String? = null
    private var pauseMs = Endpointer.DEFAULT_END_SILENCE_MS
    private var candidates: List<android.content.ComponentName> = emptyList()
    private var attempt = 0

    /**
     * Starts listening in [language], the speech language setting; see [SpeechLanguage]. When Orukeet
     * can't start (microphone busy, detector broken), the phone's recognizer takes over. [onListening]
     * runs once recording has started.
     */
    fun start(language: String?, onResult: (String) -> Unit, onError: (Int) -> Unit = {}, onListening: () -> Unit = {}) {
        release()
        this.language = SpeechLanguage.normalize(language)
        this.onResult = onResult
        this.onError = onError
        this.onListening = onListening
        usesPhoneRecognizer = false
        val container = context.appContainer
        val settings = container.settingsSnapshot.value
        pauseMs = settings.speechPauseMs
        if (settings.sttEngine == SttEngine.Orukeet && container.orukeet.isReady) {
            startLocal(container.orukeet)
            return
        }
        startSystem()
    }

    private fun startSystem() {
        usesPhoneRecognizer = true
        candidates = SpeechRecognizers.candidates(context)
        attempt = 0
        // The phone's recognizer records in its own process, so the wake word listener lets go of the
        // microphone, and of the audio after a wake word: only Orukeet can take that.
        if (!pausedWakeWord) {
            pausedWakeWord = true
            WakeMic.pause()
        }
        launch()
    }

    private var pausedWakeWord = false

    private fun startLocal(engine: OrukeetEngine) {
        _partial.value = ""
        _phase.value = Phase.Starting
        lateinit var session: LocalSpeechSession
        session = LocalSpeechSession(
            context,
            engine,
            object : LocalSpeechSession.Listener {
                private val current get() = local === session

                override fun onListening() {
                    // After a stop() that came while starting, the phase stays Processing.
                    if (current && _phase.value == Phase.Starting) {
                        _phase.value = Phase.Listening
                        onListening?.invoke()
                    }
                }

                override fun onLevel(level: Float) {
                    if (current && _phase.value == Phase.Listening) _level.value = level
                }

                override fun onPartial(text: String) {
                    if (current) _partial.value = text
                }

                override fun onProcessing() {
                    if (!current) return
                    _phase.value = Phase.Processing
                    _level.value = 0f
                }

                override fun onResult(text: String) {
                    if (!current) return
                    val callback = onResult
                    onResult = null
                    onError = null
                    release()
                    callback?.invoke(text)
                }

                override fun onError(code: Int) {
                    if (!current) return
                    Log.w("DudanSpeech", "Orukeet input error $code")
                    fail(code)
                }

                override fun onStartFailed(failure: LocalSpeechSession.StartFailure) {
                    if (!current) return
                    Log.w("DudanSpeech", "Orukeet could not start: $failure")
                    // Before onListening, only stop() sets Processing.
                    when (val outcome = startOutcome(failure, stopped = _phase.value == Phase.Processing)) {
                        is StartOutcome.End -> fail(outcome.code)
                        StartOutcome.PhoneRecognizer -> {
                            local?.cancel()
                            local = null
                            startSystem()
                        }
                    }
                }
            },
            endSilenceMs = pauseMs,
            language = language,
        )
        local = session
        session.start()
    }

    /** Ends this voice input with [code]. */
    private fun fail(code: Int) {
        val callback = onError
        onResult = null
        onError = null
        release()
        callback?.invoke(code)
    }

    /** Starts the current candidate recognizer; falls back to the on-device one when none is installed. */
    private fun launch() {
        val created = SpeechRecognizers.create(context, candidates.getOrNull(attempt))
        if (created == null) {
            fail(ERROR_UNAVAILABLE)
            return
        }
        recognizer = created
        // Each attempt owns its listener. A late callback from a cancelled request must never
        // close the new microphone or submit speech to a different opening of the assistant.
        val listener = listenerFor(created)
        created.setRecognitionListener(listener)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            // Only a request: Android's docs warn that a recognizer may ignore these and keep its own timing.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, pauseMs.toLong())
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, pauseMs.toLong())
            language?.let { tag ->
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, tag)
                // Recognizers that detect or switch languages on their own stay with this one.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, false)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES, arrayListOf(tag))
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES, arrayListOf(tag))
                }
            }
        }
        _partial.value = ""
        _phase.value = Phase.Starting
        created.startListening(intent)
        main.postDelayed({
            if (recognizer === created && _phase.value == Phase.Starting) {
                listener.onError(SpeechRecognizer.ERROR_CLIENT)
            }
        }, START_TIMEOUT_MS)
    }

    /**
     * Stop capturing; the final transcript still arrives through the start() callback. Some
     * recognizers never answer after a silent stop, so fall back to the partial transcript.
     */
    fun stop() {
        if (_phase.value == Phase.Idle) return
        local?.let {
            it.finish()
            _phase.value = Phase.Processing
            _level.value = 0f
            return
        }
        // Always ask for the final transcript: some recognizers never send partial results.
        recognizer?.stopListening()
        _phase.value = Phase.Processing
        _level.value = 0f
        val stopped = recognizer
        main.postDelayed({
            if (recognizer === stopped && _phase.value == Phase.Processing) {
                val resultCallback = onResult
                val errorCallback = onError
                val partial = _partial.value
                onResult = null
                onError = null
                release()
                if (partial.isNotBlank()) resultCallback?.invoke(partial) else errorCallback?.invoke(SpeechRecognizer.ERROR_NO_MATCH)
            }
        }, STOP_TIMEOUT_MS)
    }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    fun cancel() {
        onResult = null
        onError = null
        release()
    }

    private fun release() {
        onListening = null
        local?.cancel()
        local = null
        val previous = recognizer
        recognizer = null
        previous?.runCatching { cancel(); destroy() }
        if (pausedWakeWord) {
            pausedWakeWord = false
            WakeMic.release()
        }
        _phase.value = Phase.Idle
        _level.value = 0f
    }

    private fun listenerFor(owner: SpeechRecognizer) = object : RecognitionListener {
        private val current get() = recognizer === owner

        override fun onReadyForSpeech(params: Bundle?) {
            // After a stop() that came while starting, the phase stays Processing.
            if (!current || _phase.value != Phase.Starting) return
            _phase.value = Phase.Listening
            onListening?.invoke()
        }

        override fun onBeginningOfSpeech() = onReadyForSpeech(null)

        override fun onRmsChanged(rmsdB: Float) {
            if (!current) return
            _level.value = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            if (!current) return
            _phase.value = Phase.Processing
            _level.value = 0f
        }

        override fun onError(error: Int) {
            if (!current) return
            android.util.Log.w("DudanSpeech", "recognizer ${candidates.getOrNull(attempt)} error $error in phase ${_phase.value}")
            val code = recognitionError(error, _phase.value, _partial.value.isNotBlank())
            if (attempt + 1 < candidates.size && canTryNext(code, _phase.value, _partial.value.isNotBlank())) {
                _phase.value = Phase.Starting
                recognizer = null
                owner.runCatching { destroy() }
                attempt++
                val request = onResult
                main.post { if (request != null && request === onResult && _phase.value == Phase.Starting) launch() }
                return
            }
            val callback = onError
            val partial = _partial.value
            val resultCallback = onResult
            onResult = null
            onError = null
            release()
            // Some recognizers report "no match" after already streaming a usable partial.
            if (partial.isNotBlank() && (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) {
                resultCallback?.invoke(partial)
            } else {
                callback?.invoke(code)
            }
        }

        override fun onResults(results: Bundle?) {
            if (!current) return
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                ?.takeIf { it.isNotBlank() } ?: _partial.value
            if (text.isBlank()) return onError(SpeechRecognizer.ERROR_NO_MATCH)
            val callback = onResult
            onResult = null
            onError = null
            release()
            callback?.invoke(text)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (!current) return
            partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let {
                    onReadyForSpeech(null)
                    _partial.value = it
                }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    companion object {
        const val ERROR_UNAVAILABLE = -1
        private const val START_TIMEOUT_MS = 6_000L
        private const val STOP_TIMEOUT_MS = 2_500L

        // Some recognizers return NO_MATCH before ever becoming ready. That is a startup
        // failure, not a reason to end the assistant's listening attempt as user silence.
        internal fun recognitionError(error: Int, phase: Phase, hasPartial: Boolean): Int =
            if (phase == Phase.Starting && !hasPartial && isSilence(error)) SpeechRecognizer.ERROR_CLIENT else error

        // Some Android providers announce readiness before discovering the language is missing.
        // Never switch providers after Stop or discard a partial transcript.
        internal fun canTryNext(code: Int, phase: Phase, hasPartial: Boolean): Boolean {
            if (hasPartial) return false
            return when (phase) {
                Phase.Starting -> code in fallbackErrors
                Phase.Listening -> code == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                    code == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                Phase.Processing, Phase.Idle -> false
            }
        }

        private val fallbackErrors = setOf(
            SpeechRecognizer.ERROR_AUDIO,
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
            SpeechRecognizer.ERROR_SERVER,
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
            SpeechRecognizer.ERROR_CLIENT,
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS,
        )

        fun isSilence(error: Int) = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT

        /**
         * What follows when Orukeet couldn't start recording. The phone's recognizer records in its own
         * process, so it can still try after a busy microphone or a broken detector. A stop that came
         * while Orukeet was starting ends voice input as silence: nothing was recorded, and the
         * overlay doesn't retry after silence.
         */
        internal fun startOutcome(failure: LocalSpeechSession.StartFailure, stopped: Boolean): StartOutcome = when {
            stopped -> StartOutcome.End(SpeechRecognizer.ERROR_NO_MATCH)
            failure.phoneRecognizerCanTry -> StartOutcome.PhoneRecognizer
            else -> StartOutcome.End(failure.code)
        }
    }

    internal sealed interface StartOutcome {
        /** The phone's recognizer takes over. */
        data object PhoneRecognizer : StartOutcome

        /** Voice input ends with [code]. */
        data class End(val code: Int) : StartOutcome
    }
}
