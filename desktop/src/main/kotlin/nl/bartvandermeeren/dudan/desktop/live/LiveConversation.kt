package nl.bartvandermeeren.dudan.desktop.live

import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import nl.bartvandermeeren.dudan.desktop.liveText

data class ConversationState(
    val active: Boolean = false,
    val connected: Boolean = false,
    val sharing: Boolean = false,
    val preview: RecalledFrame? = null,
    val missed: Boolean = false,
    val notice: Notice? = null,
    val reply: String = "",
    val transcript: String = "",
) {
    enum class Notice { Funding, Connection, Protected, ShareFirst, Routing }
}

/** UI-scope owner of the microphone, the 1 Hz sample buffer and ordered final transcripts. */
internal class LiveConversation(
    private val scope: CoroutineScope,
    private val helper: LiveHelper,
    private val memory: LiveMemory,
    private val factory: (String, (SpeechEvent) -> Unit) -> RealtimeSpeech,
    private val route: suspend (String, String?) -> Unit,
    private val explain: (String, String?) -> Unit,
    private val release: () -> Unit,
) {
    private val mutable = MutableStateFlow(ConversationState())
    val state = mutable.asStateFlow()
    val active get() = state.value.active
    private var epoch = 0L
    @Volatile private var inputGeneration = 0L
    private var prefs: LivePrefs? = null
    private var client: RealtimeSpeech? = null
    private var watchdog: Job? = null
    private var sharing: Job? = null
    private val recall = ScreenRecall()
    private var finals: Channel<String>? = null
    private var routing: Job? = null

    fun matches(value: LivePrefs) = prefs?.let {
        it.enabled == value.enabled && it.activationMode == value.activationMode &&
            it.chatGpt.subject == value.chatGpt.subject && it.openAiApiKey == value.openAiApiKey &&
            it.meteredPlanner == value.meteredPlanner
    } == true

    fun indicator() = if (state.value.sharing) liveText("Mic and screen", "Microfoon en scherm")
        else liveText("Microphone on", "Microfoon aan")

    private suspend fun unlocked() = helper.isRunning &&
        runCatching { helper.isDesktopUnlocked() }.getOrDefault(false)

    fun start(value: LivePrefs) {
        if (active || !value.enabled || !helper.isRunning) return
        val id = ++epoch
        memory.clear()
        prefs = value
        mutable.value = ConversationState(active = true)
        watchdog = scope.launch {
            if (value.openAiApiKey.isBlank()) return@launch stop(ConversationState.Notice.Funding)
            try {
                while (isActive && epoch == id) {
                    val safe = unlocked()
                    if (epoch != id) return@launch
                    if (!safe) return@launch stop(ConversationState.Notice.Protected)
                    if (client == null) {
                        val speech = factory(value.openAiApiKey.trim()) { event ->
                            val generation = inputGeneration
                            scope.launch callback@{
                                if (epoch != id) return@callback
                                if (generation == inputGeneration || event is SpeechEvent.Error || event == SpeechEvent.Ready) {
                                    receive(event)
                                }
                            }
                        }
                        client = speech
                        speech.start()
                    }
                    delay(1000)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (epoch == id) stop(ConversationState.Notice.Connection)
            }
        }
    }

    private fun receive(event: SpeechEvent) {
        when (event) {
            SpeechEvent.Ready -> if (!state.value.connected) {
                mutable.update { it.copy(connected = true, notice = null) }
                share()
            }
            is SpeechEvent.Partial -> mutable.update { it.copy(transcript = event.text.takeLast(600)) }
            is SpeechEvent.Final -> text(event.text)
            is SpeechEvent.Error -> stop(ConversationState.Notice.Connection)
        }
    }

    fun invalidatePending() {
        // Drain callbacks under the transport lock before invalidating posted UI events.
        client?.discardPending()
        inputGeneration++
        mutable.update { it.copy(transcript = "") }
        finals?.cancel()
        finals = null
        routing?.cancel()
        routing = null
    }

    fun text(text: String) {
        if (!state.value.connected || text.isBlank()) return
        mutable.update { it.copy(transcript = text.takeLast(600), notice = null) }
        val queue = finals ?: Channel<String>(8).also { turns ->
            finals = turns
            routing = scope.launch {
                for (utterance in turns) {
                    // A queued utterance never carries an old screenshot across a capture gap.
                    val frame = if (state.value.sharing) recall.at(0) else null
                    route(utterance, frame?.let { Base64.getEncoder().encodeToString(it.jpeg) })
                }
            }
        }
        if (queue.trySend(text.trim()).isFailure) {
            release()
            notice(ConversationState.Notice.Routing)
        }
    }

    fun reply(text: String) { mutable.update { it.copy(reply = text.take(1200)) } }
    fun notice(value: ConversationState.Notice) { mutable.update { it.copy(notice = value) } }
    fun dismissNotice() { mutable.update { it.copy(notice = null) } }

    fun share() {
        if (!state.value.connected || state.value.sharing) return
        mutable.update { it.copy(sharing = true, preview = null, notice = null) }
        val id = epoch
        sharing = scope.launch {
            while (isActive && epoch == id && state.value.sharing) {
                val started = System.nanoTime()
                val jpeg = runCatching {
                    val frame = helper.snapshot(maxWidth = 1024, quality = 72, includeWindows = false)
                    Base64.getDecoder().decode(frame.jpegB64)
                }.getOrNull()
                ensureActive()
                if (id != epoch || !state.value.sharing) return@launch
                recall.changed(jpeg ?: byteArrayOf())
                val preview = state.value.preview
                if (preview != null && !recall.contains(preview)) dismissPreview()
                // Include native capture time in the interval. Never try to catch up with a burst.
                delay((1000 - (System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L))
            }
        }
    }

    fun stopSharing() {
        if (!state.value.sharing) return
        sharing?.cancel()
        sharing = null
        recall.clear()
        mutable.update { it.copy(sharing = false, preview = null, missed = false, notice = null) }
        release()
    }

    fun preview(secondsAgo: Int) {
        val frame = recall.at(secondsAgo)
        mutable.update { it.copy(preview = frame, missed = frame == null) }
    }

    fun dismissPreview() {
        mutable.update { it.copy(preview = null, missed = false) }
    }

    fun sendPreview(frame: RecalledFrame) {
        if (!state.value.sharing || state.value.preview !== frame || !recall.contains(frame)) return
        explain(liveText("What was shown in this earlier image?", "Wat was er op dit eerdere beeld te zien?"),
            Base64.getEncoder().encodeToString(frame.jpeg))
        dismissPreview()
    }

    fun stop(notice: ConversationState.Notice? = null) {
        if (!active) return
        epoch++
        watchdog?.cancel()
        sharing?.cancel()
        mutable.value = ConversationState(notice = notice)
        release()
        val previous = client
        client = null
        prefs = null
        recall.clear()
        memory.clear()
        runCatching { previous?.close() }
    }
}
