package nl.bartvandermeeren.dudan.assist

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.speech.SpeechRecognizer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.chat.TurnOrigin
import nl.bartvandermeeren.dudan.data.AppContainer
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.AppVisibility
import nl.bartvandermeeren.dudan.data.ModelProfile
import nl.bartvandermeeren.dudan.ui.components.ImageCodec
import nl.bartvandermeeren.dudan.voice.ListeningTone
import nl.bartvandermeeren.dudan.voice.SpeechInput
import nl.bartvandermeeren.dudan.voice.WakePhrase

enum class OpenMode { Chat, Voice, Live, ConfirmLive }

/** What opened the overlay. */
enum class Opener {
    /** The side button, the assist gesture or another app asking for the assistant. */
    Assist,

    /** The wake word. The phrase may lead the transcript. */
    WakeWord,

    /** Clark in the app list, tapped or opened by Bixby. */
    ListenEntry;

    /**
     * Whether the overlay listens as it opens: always for the wake word and Clark, else with Listen right
     * away on. The permission check belongs to listen(), which can ask the app for microphone access.
     */
    fun listens(listenOnInvoke: Boolean) = this != Assist || listenOnInvoke

    internal fun liveMode(settings: AppSettings, trusted: Boolean): OpenMode? {
        if (!settings.useLiveAssistant) return null
        return if (trusted && this != ListenEntry) OpenMode.Live else OpenMode.ConfirmLive
    }

    companion object {
        /** The opener named in the session's show arguments; the side button names none. */
        fun from(name: String?) = entries.firstOrNull { it.name == name } ?: Assist
    }
}

/**
 * The overlay's openings, so work started for one of them, such as loading the settings or listening
 * again after a microphone hiccup, doesn't run after the overlay closed or in a later opening.
 */
internal class Openings {
    /** The newest opening. */
    var latest = 0
        private set
    private var open = false

    /** The overlay opened, or was opened again while it was open; returns this opening. */
    fun open(): Int {
        open = true
        return ++latest
    }

    fun close() {
        open = false
    }

    /** Whether work started for [opening] may still run: the overlay is open and wasn't opened again since. */
    fun isCurrent(opening: Int) = open && opening == latest
}

/** State and behavior of one assistant overlay, shared by every show/hide cycle of the session. */
class AssistState(
    private val context: Context,
    private val container: AppContainer,
    private val scope: CoroutineScope,
    private val openInApp: (sessionId: String?, mode: OpenMode) -> Unit,
    val dismiss: () -> Unit,
    /** Blurs (true) or stops blurring the app behind the overlay window. */
    val setBackdropBlur: (Boolean) -> Unit,
) {
    val engine: ChatEngine = container.engine
    val speaker = container.speaker
    val skillCatalog = container.skillCatalog
    val speech = SpeechInput(context)

    var settings by mutableStateOf<AppSettings?>(null)
        private set
    var sessionId by mutableStateOf<String?>(null)
        private set
    var text by mutableStateOf("")
    var screenshot by mutableStateOf<Bitmap?>(null)
    var attachScreenshot by mutableStateOf(false)
    var shown by mutableStateOf(false)
        private set

    var voiceNotice by mutableStateOf<Int?>(null)
        private set
    private var speakNextReply = false
    private var seenTurnSeq = 0L

    init {
        scope.launch {
            engine.completedTurns.collect { turn ->
                if (turn == null || turn.seq <= seenTurnSeq) return@collect
                seenTurnSeq = turn.seq
                if (shown && speakNextReply && turn.sessionId == sessionId && settings?.speakReplies == true) {
                    speakNextReply = false
                    // An answer with only files has nothing to read, and the overlay doesn't show files.
                    if (turn.text.isNotBlank()) speaker.speak(turn.messageId, turn.text, settings?.speechLanguage)
                }
            }
        }
        // The agent opened an app or link on the phone: get out of the way so the user sees it.
        scope.launch {
            container.phoneControl.launches.collect { if (shown) dismiss() }
        }
    }

    private val openings = Openings()

    /**
     * The overlay opened, or was opened again while it was open. Either way a new chat starts: what the
     * overlay showed, heard or read aloud belongs to the last question. The wake word and Clark in the
     * app list always listen, also with Listen right away off.
     */
    fun onShown(opener: Opener = Opener.Assist, trusted: Boolean = false) {
        val opening = openings.open()
        shown = true
        AppVisibility.overlaySessionId = null
        AppVisibility.overlayShown = true
        container.phoneControl.ensureRunning()
        cancelListening()
        speaker.stop()
        sessionId = null
        text = ""
        attachScreenshot = false
        speakNextReply = false
        seenTurnSeq = engine.completedTurns.value?.seq ?: 0L
        scope.launch {
            val current = container.settings.current()
            // Hidden, or opened once more, while the settings loaded: that opening does the listening.
            if (!openings.isCurrent(opening)) return@launch
            settings = current
            // Hand off before starting a second recorder or loading the overlay's speech models.
            if (sessionId == null && text.isBlank() && !attachScreenshot && !speech.isActive) {
                opener.liveMode(current, trusted)?.let { mode ->
                    openInApp(null, mode)
                    return@launch
                }
            }
            // Listening comes first: the user may already be talking. Without the microphone, listening
            // opens the app to ask for it, as when the overlay is already open.
            if (current.isConfigured && opener.listens(current.listenOnInvoke) &&
                text.isBlank() && !attachScreenshot && !speech.isActive
            ) {
                startListening(wakeWord = opener == Opener.WakeWord)
            }
            // Load the voice model now, so a spoken reply doesn't wait for it.
            if (current.speakReplies) speaker.warmUp()
            // The overlay can open without the app ever running, so load the skills for the $ list here too.
            if (current.isConfigured) skillCatalog.ensureLoaded()
        }
    }

    fun onHidden() {
        openings.close()
        shown = false
        AppVisibility.overlayShown = false
        AppVisibility.overlaySessionId = null
        cancelListening()
        speaker.stop()
        screenshot = null
    }

    fun hasMic() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Listens for a question. [wakeWord] says the wake word asked for it, so nobody may be looking. */
    fun startListening(wakeWord: Boolean = false) {
        pendingRetry?.cancel()
        stopped = false
        heardWakeWord = wakeWord
        handsFree = wakeWord
        retries = 0
        listen()
    }

    /** The wake word opened this recording, so its last word may lead the transcript. */
    private var heardWakeWord = false

    /**
     * The wake word started this listening and nobody stopped it by hand. The phone's recognizer then
     * plays a tone once it listens, since it doesn't get what was said right after the phrase.
     */
    private var handsFree = false
    private var retries = 0
    private var pendingRetry: Job? = null
    private var stopped = false

    /** Stop any delayed attempt too, including when switching to typing or attaching a screenshot. */
    fun cancelListening() {
        pendingRetry?.cancel()
        voiceNotice = null
        stopped = true
        speech.cancel()
    }

    private fun listen() {
        voiceNotice = null
        if (!hasMic()) {
            // The overlay can't show a permission prompt; the app can.
            openInApp(null, OpenMode.Voice)
            return
        }
        speaker.stop()
        speech.start(
            settings?.speechLanguage,
            onListening = {
                if (handsFree && speech.usesPhoneRecognizer) ListeningTone.play()
            },
            onResult = { result ->
                val wake = heardWakeWord
                val heard = if (wake) WakePhrase.stripLeading(result, settings?.wakePhrase.orEmpty()) else result
                heardWakeWord = false
                if (wake && heard.isBlank() && shown && !stopped) {
                    // Only the wake phrase, then a pause long enough to end the recording: now the question.
                    listen()
                    return@start
                }
                if (heard.isNotBlank()) {
                    text = listOf(text.trim(), heard.trim()).filter { it.isNotEmpty() }.joinToString(" ")
                    send(spoken = true)
                } else if (shown) {
                    voiceNotice = R.string.assist_no_speech
                }
            },
            onError = { code ->
                if (stopped) return@start
                val next = if (shown && text.isBlank()) {
                    afterError(code, retries, wakeWord = heardWakeWord && handsFree, phoneRecognizer = speech.usesPhoneRecognizer)
                } else {
                    AfterError.End
                }
                when (next) {
                    AfterError.End -> {
                        heardWakeWord = false
                        voiceNotice = voiceError(code)
                    }
                    AfterError.ListenAgain -> {
                        // Only once: the next silence ends listening.
                        heardWakeWord = false
                        listen()
                    }
                    AfterError.Retry -> {
                        retries++
                        val opening = openings.latest
                        pendingRetry = scope.launch {
                            delay(RETRY_DELAY_MS * retries)
                            if (openings.isCurrent(opening) && !speech.isActive && text.isBlank()) listen()
                        }
                    }
                }
            },
        )
    }

    internal enum class AfterError {
        /** Listening ends; the keyboard and the mic button are there. */
        End,

        /** Listens again after a short wait. */
        Retry,

        /** Listens again right away, for a question the phone's recognizer missed after the wake word. */
        ListenAgain,
    }

    internal companion object {
        fun voiceError(code: Int): Int = when {
            SpeechInput.isSilence(code) -> R.string.assist_no_speech
            code == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> R.string.assist_mic_blocked
            code == SpeechInput.ERROR_UNAVAILABLE -> R.string.assist_no_recognizer
            else -> R.string.assist_voice_failed
        }

        const val MAX_RETRIES = 2
        private const val RETRY_DELAY_MS = 300L

        /**
         * What follows when voice input in the overlay ended with [error] and nothing was typed. Anything
         * but silence (microphone busy, recognizer not ready) gets [MAX_RETRIES] more tries, so the overlay
         * doesn't drop into typing on a hiccup. Silence ends listening, except right after the [wakeWord]
         * on the [phoneRecognizer]: that recognizer doesn't get the audio after the phrase and starts a
         * moment later, so a question asked straight away can be over before it listens. It listens once
         * more then, with its tone.
         */
        fun afterError(error: Int, retries: Int, wakeWord: Boolean, phoneRecognizer: Boolean): AfterError = when {
            SpeechInput.isSilence(error) -> if (wakeWord && phoneRecognizer) AfterError.ListenAgain else AfterError.End
            retries < MAX_RETRIES -> AfterError.Retry
            else -> AfterError.End
        }
    }

    fun stopListening() {
        // Someone touched the phone: silence after this means there's nothing to ask.
        handsFree = false
        stopped = true
        pendingRetry?.cancel()
        speech.stop()
    }

    /**
     * Sends the question. [spoken] says it was asked out loud, so its reply is read aloud. Each send
     * sets that afresh: a spoken question that failed or was stopped doesn't make the next typed one spoken.
     */
    fun send(spoken: Boolean = false) {
        val message = text.trim()
        val shot = screenshot.takeIf { attachScreenshot }
        if (message.isEmpty() && shot == null) return
        val id = sessionId ?: engine.startNew(ModelProfile.Assistant).also { sessionId = it; AppVisibility.overlaySessionId = it }
        if (engine.conversation(id).value.isBusy) return
        text = ""
        attachScreenshot = false
        cancelListening()
        speakNextReply = spoken
        if (shot == null) {
            engine.send(id, message, origin = origin())
        } else {
            scope.launch {
                val image = withContext(Dispatchers.Default) { ImageCodec.prepare(shot) }
                engine.send(id, message, listOf(image), origin = origin(screenshot = true))
            }
        }
    }

    /** Sends what an OpenUI button or follow-up asks for; false while a reply is still running. Its reply is shown, not read aloud. */
    fun sendFromReply(message: String): Boolean {
        val id = sessionId ?: return false
        cancelListening()
        if (engine.conversation(id).value.isBusy) return false
        speakNextReply = false
        return engine.send(id, message, origin = origin())
    }

    /** Tells Hermes the question came from the overlay, and whether its answer will be read aloud. */
    private fun origin(screenshot: Boolean = false) =
        TurnOrigin(TurnOrigin.Surface.Assistant, spoken = speakNextReply && settings?.speakReplies == true, screenshot = screenshot)

    fun stop() {
        sessionId?.let(engine::stop)
    }

    fun reviewBackground() {
        sessionId?.let { engine.reviewBackground(it, context.getString(R.string.background_review_prompt)) }
    }

    fun openFullChat() = openInApp(sessionId, OpenMode.Chat)

    fun openLive() = openInApp(sessionId, OpenMode.Live)
}
