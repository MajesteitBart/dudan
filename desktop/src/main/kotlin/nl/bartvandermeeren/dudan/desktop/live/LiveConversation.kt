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
    private val charges = mutableListOf<LiveReservation>()
    private var watchdog: Job? = null
    private var sharing: Job? = null
    private var window: Long? = null
    private val recall = ScreenRecall()
    private var frames = 0
    private var input = 0L
    private var output = 0L

    fun matches(value: LivePrefs) = prefs?.let {
        it.enabled == value.enabled && it.geminiApiKey == value.geminiApiKey &&
            it.billing == value.billing && it.geminiModel == value.geminiModel &&
            it.activationMode == value.activationMode && it.chatGpt.subject == value.chatGpt.subject &&
            it.openAiApiKey == value.openAiApiKey
    } == true

    fun indicator() = if (state.value.sharing) "Gemini Live • Mic + screen" else "Gemini Live • Mic"

    fun start(value: LivePrefs) {
        if (active || !value.enabled || !helper.isRunning) return
        val id = ++epoch
        memory.clear()
        prefs = value
        mutable.value = ConversationState(active = true)
        watchdog = scope.launch {
            if (!runCatching { helper.isDesktopUnlocked() }.getOrDefault(false)) {
                if (epoch == id) stop(ConversationState.Notice.Protected)
                return@launch
            }
            if (id != epoch) return@launch
            val ledger = LiveCostLedger()
            val first = runCatching { ledger.reserveGemini(value, GeminiProtocol.MODEL) }.getOrNull()
            if (first == null) {
                stop(ConversationState.Notice.Funding)
                return@launch
            }
            try {
                client = factory(value.geminiApiKey) { event ->
                    scope.launch { if (epoch == id) receive(event) }
                }
                client?.beforeReconnect = {
                    // Called under the socket lock, before any media can leave on a new connection.
                    charges.add(ledger.reserveGemini(value, GeminiProtocol.MODEL))
                }
                charges.add(first)
                client?.start()
                val started = System.nanoTime()
                while (isActive && epoch == id) {
                    delay(1000)
                    val unlocked = helper.isDesktopUnlocked()
                    if (epoch != id) return@launch
                    if (!unlocked || !helper.isRunning) return@launch stop(ConversationState.Notice.Protected)
                    if (System.nanoTime() - started >= 595_000_000_000L) return@launch stop(ConversationState.Notice.Expired)
                }
            } catch (failure: Exception) {
                if (client == null && epoch == id) runCatching { first.cancelBeforeDispatch() }
                if (epoch == id) stop(ConversationState.Notice.Connection)
            }
        }
    }

    private fun receive(event: GeminiEvent) {
        when (event) {
            is GeminiEvent.Ready -> {
                mutable.update { it.copy(connected = true) }
                context()
            }
            is GeminiEvent.User -> memory.add("user", event.text)
            is GeminiEvent.Reply -> {
                memory.add("assistant", event.text)
                mutable.update { it.copy(reply = (it.reply + event.text).takeLast(300)) }
            }
            is GeminiEvent.Directive -> {
                val change = memory.accept(event.json) ?: return
                if (change.kind in setOf("start", "correct") && !state.value.sharing) {
                    memory.operator("No window shared. Ask the user to share a window first.")
                    mutable.update { it.copy(notice = ConversationState.Notice.ShareFirst) }
                } else steer(change)
                context()
            }
            is GeminiEvent.Recall -> preview(event.secondsAgo)
            is GeminiEvent.Usage -> {
                input += event.inputTokens
                output += event.outputTokens
                val rotate = budget.recordPlannerTurn("", event.inputTokens, event.outputTokens, frames, isGeminiLive = true)
                frames = 0
                usageChanged()
                if (rotate || budget.snapshot().alertLevel == BudgetAlertLevel.HardCapReached)
                    stop(ConversationState.Notice.Limit)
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

    fun allows(frame: HelperFrame) = !active ||
        (state.value.sharing && window != null && window == frame.foregroundHwnd)

    fun share() {
        if (!state.value.connected || state.value.sharing || sharing?.isActive == true) return
        val id = epoch
        sharing = scope.launch {
            try {
                val frame = helper.snapshot(maxWidth = 1024, quality = 72, includeWindows = false)
                ensureActive()
                if (id != epoch) return@launch
                check(frame.foregroundHwnd != 0L)
                window = frame.foregroundHwnd
                val preview = RecalledFrame(System.nanoTime() / 1_000_000L, Base64.getDecoder().decode(frame.jpegB64))
                mutable.update { it.copy(preview = preview, notice = null, missed = false) }
                delay(30_000)
                if (id == epoch && state.value.preview === preview) dismissPreview()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (id == epoch) mutable.update { it.copy(notice = ConversationState.Notice.Protected) }
            }
        }
    }

    fun confirmWindow(preview: RecalledFrame) {
        if (!state.value.connected || state.value.sharing || state.value.preview !== preview || window == null) return
        sharing?.cancel()
        mutable.update { it.copy(sharing = true, preview = null, notice = null) }
        val id = epoch
        sharing = scope.launch {
            try {
                while (isActive && epoch == id) {
                    val frame = helper.snapshot(maxWidth = 1024, quality = 72, includeWindows = false)
                    ensureActive()
                    if (id != epoch || !state.value.sharing) return@launch
                    check(frame.foregroundHwnd != 0L && allows(frame))
                    val jpeg = Base64.getDecoder().decode(frame.jpegB64)
                    recall.changed(jpeg)
                    // The client compares against the last queued image. A congested socket must
                    // not permanently lose a new view that stays unchanged after the queue drains.
                    if (client?.sendFrame(jpeg) == true) frames++
                    val preview = state.value.preview
                    if (preview != null && !recall.contains(preview)) dismissPreview()
                    delay(1000)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (id == epoch) stopSharing(ConversationState.Notice.Protected)
            }
        }
    }

    fun stopSharing(notice: ConversationState.Notice? = null) {
        sharing?.cancel()
        sharing = null
        window = null
        recall.clear()
        mutable.update { it.copy(sharing = false, preview = null, missed = false, notice = notice) }
        release()
    }

    fun preview(secondsAgo: Int) {
        if (!state.value.sharing && state.value.preview != null) return
        val frame = recall.at(secondsAgo)
        mutable.update { it.copy(preview = frame, missed = frame == null) }
    }

    fun dismissNotice() { mutable.update { it.copy(notice = null) } }

    fun dismissPreview() {
        if (!state.value.sharing) {
            sharing?.cancel()
            window = null
        }
        mutable.update { it.copy(preview = null, missed = false) }
    }

    fun sendPreview(frame: RecalledFrame) {
        if (state.value.preview !== frame || !state.value.sharing || !recall.contains(frame)) return
        if (client?.sendRecalledFrame(frame.jpeg) != true) return
        frames++
        client?.sendText("This is an approved earlier frame. Explain the earlier event. Do not act on this image.")
        dismissPreview()
    }

    fun stop(notice: ConversationState.Notice? = null) {
        if (!active) return
        epoch++
        watchdog?.cancel()
        sharing?.cancel()
        window = null
        mutable.value = ConversationState(notice = notice)
        release()
        val previous = client
        client = null
        prefs = null
        recall.clear()
        memory.clear()
        val usedIn = input
        val usedOut = output
        frames = 0
        input = 0
        output = 0
        runCatching { previous?.close() }
        // close() synchronizes with beforeReconnect. Record aggregate usage only once.
        charges.forEachIndexed { index, charge ->
            runCatching {
                if (index == 0) charge.settle(inputTokens = usedIn, outputTokens = usedOut)
                else charge.close()
            }
        }
        charges.clear()
    }
}
