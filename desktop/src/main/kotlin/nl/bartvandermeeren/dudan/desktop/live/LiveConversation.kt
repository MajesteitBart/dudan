package nl.bartvandermeeren.dudan.desktop.live

import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class ConversationState(
    val active: Boolean = false,
    val connected: Boolean = false,
    val sharing: Boolean = false,
    val preview: RecalledFrame? = null,
    val missed: Boolean = false,
    val notice: Notice? = null,
    val reply: String = "",
) {
    enum class Notice { Idle, Funding, Connection, Protected, Expired, ShareFirst, Limit }
}

/** Lives on the controller's UI scope. A callback from any older socket loses its lease on close. */
internal class LiveConversation(
    private val scope: CoroutineScope,
    private val helper: LiveHelper,
    private val memory: LiveMemory,
    private val budget: LiveTokenBudget,
    private val factory: (String, (GeminiEvent) -> Unit) -> GeminiLiveClient,
    private val steer: (Steering) -> Unit,
    private val release: () -> Unit,
    private val usageChanged: () -> Unit,
) {
    private val mutable = MutableStateFlow(ConversationState())
    val state = mutable.asStateFlow()
    val active get() = state.value.active
    private var epoch = 0L
    private var prefs: LivePrefs? = null
    private var client: GeminiLiveClient? = null
    private var watchdog: Job? = null
    private var sharing: Job? = null
    private val recall = ScreenRecall()
    private var frames = 0
    private var userPausedSharing = false

    fun matches(value: LivePrefs) = prefs?.let {
        it.enabled == value.enabled && it.geminiApiKey == value.geminiApiKey &&
            it.geminiModel == value.geminiModel &&
            it.activationMode == value.activationMode && it.chatGpt.subject == value.chatGpt.subject &&
            it.openAiApiKey == value.openAiApiKey && it.meteredPlanner == value.meteredPlanner
    } == true

    fun indicator() = if (state.value.sharing) "Gemini Live • Mic + screen" else "Gemini Live • Mic"

    fun start(value: LivePrefs) {
        if (active || !value.enabled || !helper.isRunning) return
        val id = ++epoch
        memory.clear()
        prefs = value
        userPausedSharing = false
        mutable.value = ConversationState(active = true)
        watchdog = scope.launch {
            if (value.geminiApiKey.isBlank()) {
                stop(ConversationState.Notice.Funding)
                return@launch
            }
            if (!runCatching { helper.isDesktopUnlocked() }.getOrDefault(true)) {
                if (epoch == id) stop(ConversationState.Notice.Protected)
                return@launch
            }
            if (id != epoch) return@launch
            try {
                client = factory(value.geminiApiKey) { event ->
                    scope.launch { if (epoch == id) receive(event) }
                }
                client?.start()
                while (isActive && epoch == id) {
                    delay(2000)
                    val unlocked = runCatching { helper.isDesktopUnlocked() }.getOrDefault(true)
                    if (epoch != id) return@launch
                    if (!unlocked || !helper.isRunning) return@launch stop(ConversationState.Notice.Protected)
                }
            } catch (_: Exception) {
                if (epoch == id) stop(ConversationState.Notice.Connection)
            }
        }
    }

    private fun receive(event: GeminiEvent) {
        when (event) {
            is GeminiEvent.Ready -> {
                mutable.update { it.copy(connected = true, notice = null) }
                context()
                if (!userPausedSharing && !state.value.sharing) {
                    startSharingLoop()
                }
            }
            is GeminiEvent.User -> memory.add("user", event.text)
            is GeminiEvent.Reply -> {
                memory.add("assistant", event.text)
                mutable.update { it.copy(reply = (it.reply + event.text).takeLast(300)) }
            }
            is GeminiEvent.Directive -> {
                val change = memory.accept(event.json) ?: return
                steer(change)
                context()
            }
            is GeminiEvent.Recall -> preview(event.secondsAgo)
            is GeminiEvent.Usage -> {
                budget.recordPlannerTurn("", event.inputTokens, event.outputTokens, frames, isGeminiLive = true)
                frames = 0
                usageChanged()
            }
            is GeminiEvent.Error -> stop(if (event.idle) ConversationState.Notice.Idle else ConversationState.Notice.Connection)
        }
    }

    fun context() { if (state.value.connected) client?.sendContext(memory.context()) }
    fun text(text: String) {
        if (!state.value.connected || text.isBlank()) return
        memory.add("user", text)
        client?.sendText(text)
    }

    fun allows(frame: HelperFrame) = true

    fun share() {
        if (!state.value.connected) return
        userPausedSharing = false
        if (!state.value.sharing) startSharingLoop()
    }

    private fun startSharingLoop() {
        if (!state.value.connected || state.value.sharing) return
        sharing?.cancel()
        mutable.update { it.copy(sharing = true, preview = null, notice = null) }
        val id = epoch
        sharing = scope.launch {
            try {
                while (isActive && epoch == id && state.value.sharing) {
                    val frame = runCatching {
                        helper.snapshot(maxWidth = 1024, quality = 72, includeWindows = false)
                    }.getOrNull()
                    ensureActive()
                    if (id != epoch || !state.value.sharing) return@launch
                    if (frame != null && frame.jpegB64.isNotBlank()) {
                        val jpeg = Base64.getDecoder().decode(frame.jpegB64)
                        recall.changed(jpeg)
                        if (client?.sendFrame(jpeg) == true) frames++
                        val preview = state.value.preview
                        if (preview != null && !recall.contains(preview)) dismissPreview()
                    }
                    delay(1000)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            }
        }
    }

    fun confirmWindow(preview: RecalledFrame) {
        share()
    }

    fun stopSharing(notice: ConversationState.Notice? = null) {
        userPausedSharing = true
        sharing?.cancel()
        sharing = null
        recall.clear()
        mutable.update { it.copy(sharing = false, preview = null, missed = false, notice = notice) }
    }

    fun preview(secondsAgo: Int) {
        val frame = recall.at(secondsAgo)
        mutable.update { it.copy(preview = frame, missed = frame == null) }
    }

    fun dismissNotice() { mutable.update { it.copy(notice = null) } }

    fun dismissPreview() {
        mutable.update { it.copy(preview = null, missed = false) }
    }

    fun sendPreview(frame: RecalledFrame) {
        if (state.value.preview !== frame || !recall.contains(frame)) return
        if (client?.sendRecalledFrame(frame.jpeg) != true) return
        frames++
        client?.sendText("This is an earlier screen frame. Explain what was shown here.")
        dismissPreview()
    }

    fun stop(notice: ConversationState.Notice? = null) {
        if (!active) return
        epoch++
        watchdog?.cancel()
        sharing?.cancel()
        userPausedSharing = false
        mutable.value = ConversationState(notice = notice)
        release()
        val previous = client
        client = null
        prefs = null
        recall.clear()
        memory.clear()
        frames = 0
        runCatching { previous?.close() }
    }
}
