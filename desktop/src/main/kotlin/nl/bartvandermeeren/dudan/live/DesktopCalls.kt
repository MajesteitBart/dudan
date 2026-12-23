package nl.bartvandermeeren.dudan.live

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.placementAccount
import nl.bartvandermeeren.dudan.desktop.CallAudio
import nl.bartvandermeeren.dudan.desktop.DesktopSettings
import nl.bartvandermeeren.dudan.desktop.live.LivePrefs
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.MainViewModel
import okhttp3.OkHttpClient

/** A call that waits for the user to approve its cost. [session] opens its chat, so canceling leaves the user where they were. */
internal class CallOffer(val server: HermesApi.ServerConfig, val capability: LiveCapability, val session: () -> String)

/** Owned by the application so minimizing or changing chats never redials a paid call. */
internal class DesktopCalls(
    private val vm: MainViewModel,
    private val scope: CoroutineScope,
    private val http: OkHttpClient,
    private val media: (CallAudio, (MediaEvent) -> Unit) -> CallPeer = { audio, notify -> WindowsPeer(remembered = audio, notify = notify) },
) {
    var current by mutableStateOf<LiveCall?>(null)
        private set
    var ongoing by mutableStateOf(false)
        private set
    private var quitting = false
    var showWindow: (() -> Unit)? = null
    private var bound: HermesApi.ServerConfig? = null
    private var peer: CallPeer? = null
    var offer by mutableStateOf<CallOffer?>(null)
    /** Another app holds the keys for a call. */
    var shortcutTaken by mutableStateOf(false)
    private var found by mutableStateOf<Pair<HermesApi.ServerConfig, LiveCapability?>?>(null)
    private var dialing: Job? = null

    // The control service, including its hotkey and always-on listener, must never hear a call.
    fun controlPrefs(prefs: LivePrefs) = if (ongoing && prefs.enabled) prefs.copy(enabled = false) else prefs

    /** What [server] offered when it was last asked. */
    fun known(server: HermesApi.ServerConfig) = found?.takeIf { it.first == server }?.second

    suspend fun discover(server: HermesApi.ServerConfig) = LiveApi(http, server, "").discover().also { found = server to it }

    fun voice(server: HermesApi.ServerConfig, live: LiveCapability) =
        live.supportedVoice(vm.prefs.value.callVoices[server.placementAccount()])

    /** Calls from anywhere in the app. Asks first unless this connection is approved, and returns to a running call. */
    fun dial(showMain: () -> Unit, session: () -> String) {
        if (current != null) {
            showWindow?.invoke()
            return
        }
        if (dialing?.isActive == true || quitting) return
        val settings = vm.settings.value
        val server = settings.server
        dialing = scope.launch {
            val live = try {
                if (!settings.isConfigured || settings.harness != Harness.Booper) null else discover(server)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                showMain()
                vm.notify(Res.string.call_offline)
                return@launch
            }
            if (vm.settings.value.server != server) return@launch
            if (live == null) {
                showMain()
                vm.notify(Res.string.call_unavailable)
                return@launch
            }
            if (server.placementAccount() in vm.prefs.value.callApprovals) begin(server, session(), live, false)
            else {
                offer = CallOffer(server, live, session)
                showMain()
            }
        }
    }

    /** A call from the shortcut or the tray starts in a fresh chat. */
    fun dialNew(showMain: () -> Unit) = dial(showMain) {
        val here = vm.conversation.value
        if (!here.isNew || here.messages.isNotEmpty()) vm.openForCall()
        vm.currentId.value
    }

    val audioInUse get() = (peer as? WindowsPeer)?.active ?: CallAudio()
    fun useMicrophone(call: LiveCall, name: String) = useDevice(call, { it.useMicrophone(name) }) { setCallMicrophone(name) }
    fun useSpeaker(call: LiveCall, name: String) = useDevice(call, { it.useSpeaker(name) }) { setCallSpeaker(name) }

    private fun useDevice(call: LiveCall, move: suspend (WindowsPeer) -> Boolean, save: suspend DesktopSettings.() -> Unit) {
        val media = peer as? WindowsPeer ?: return
        scope.launch {
            if (current !== call || call.state.value.finished) return@launch
            if (move(media)) vm.update(save) else call.notice(CallNotice.AudioRoute)
        }
    }

    fun connectionChanged(server: HermesApi.ServerConfig?) {
        if (offer?.server != server) offer = null
        if (bound != server) {
            current?.end()
            current = null
            bound = null
        }
    }

    fun begin(server: HermesApi.ServerConfig, session: String, capability: LiveCapability, remember: Boolean) {
        val settings = vm.settings.value
        if (quitting || ongoing || current != null || settings.server != server || settings.harness != Harness.Booper ||
            vm.currentId.value != session) return
        val api = LiveApi(http, server, session, voice(server, capability))
        val chat = vm.api.forServer(server)
        val wasPaused = vm.live.state.value.alwaysOnPaused
        vm.stopSpeaking()
        lateinit var call: LiveCall
        val prefs = vm.prefs.value
        val peer = media(prefs.callAudio) { event -> scope.launch { if (current === call) call.event(event) } }
        this.peer = peer
        call = LiveCall(session, capability.agent.ifBlank { settings.assistantName }, capability,
            prefs.callLanguage.ifEmpty { "auto" }, scope, api, peer, now = { System.nanoTime() / 1_000_000 },
            prepare = {
                val conversation = vm.engine.conversation(session).value
                check(!conversation.loading && conversation.messages.lastOrNull()?.approval == null)
                if (conversation.isNew) {
                    chat.createSession(session, requireFresh = true)
                    check(current === call && vm.settings.value.server == server)
                    vm.engine.phoneSessionCreated(session)
                    vm.engine.refreshSessions()
                }
            },
            onClosed = { pending ->
                val controls = vm.prefs.value.live
                if (!quitting && controls.enabled && wasPaused) vm.live.setAlwaysOnPaused(true)
                ongoing = false
                this.peer = null
                if (!quitting && controls.enabled) vm.live.applyPrefs(controls)
                if (!quitting && current === call && vm.settings.value.server == server &&
                    !vm.engine.conversation(session).value.isNew) afterCall(session, server, api, pending)
            })
        ongoing = true
        if (vm.prefs.value.live.enabled) vm.live.stopService()
        bound = server
        current = call
        call.begin(object : CallResources {
            override fun foreground(kind: Sharing) = Unit
            override fun chooseOutput(id: Int) = false
            override fun release() = Unit
        })
        if (remember) vm.update { setCallApproval(server.placementAccount(), true) }
    }

    private fun afterCall(session: String, server: HermesApi.ServerConfig, api: LiveApi, pending: Boolean) {
        vm.engine.refreshSessions()
        vm.engine.load(session)
        scope.launch {
            var known = pending
            repeat(96) { attempt ->
                delay(if (attempt == 0) 1000 else if (attempt < 12) 3500 else 10_000)
                if (vm.settings.value.server != server || vm.settings.value.harness != Harness.Booper) return@launch
                val count = try { api.pending() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                if (vm.settings.value.server != server) return@launch
                if (known || attempt == 0 || count == 0) vm.engine.sync(session)
                if (count != null) known = count > 0
                if (count == 0) {
                    vm.engine.refreshSessions()
                    return@launch
                }
            }
        }
    }

    fun dismiss(call: LiveCall) {
        if (current === call && call.state.value.phase == CallPhase.Ended) current = null
    }

    /** From now on no call starts, not even one whose dial is still asking the server. Quitting does this first. */
    fun stopNewCalls() {
        quitting = true
    }

    suspend fun shutdown() {
        stopNewCalls()
        val call = current ?: return
        call.end()
        withTimeoutOrNull(SHUTDOWN_LIMIT_MS) { call.state.first { it.phase == CallPhase.Ended } }
    }

    companion object {
        /** How long [shutdown] waits for a call to end. */
        const val SHUTDOWN_LIMIT_MS = 10_000L
    }
}
