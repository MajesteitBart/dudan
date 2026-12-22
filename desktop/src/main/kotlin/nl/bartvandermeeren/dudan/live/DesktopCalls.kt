package nl.bartvandermeeren.dudan.live

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.placementAccount
import nl.bartvandermeeren.dudan.desktop.live.LivePrefs
import nl.bartvandermeeren.dudan.ui.MainViewModel
import okhttp3.OkHttpClient

/** Owned by the application so minimizing or changing chats never redials a paid call. */
internal class DesktopCalls(
    private val vm: MainViewModel,
    private val scope: CoroutineScope,
    private val http: OkHttpClient,
    private val media: ((MediaEvent) -> Unit) -> CallPeer = { WindowsPeer(notify = it) },
) {
    var current by mutableStateOf<LiveCall?>(null)
        private set
    var ongoing by mutableStateOf(false)
        private set
    private var quitting = false
    var showWindow: (() -> Unit)? = null
    private var bound: HermesApi.ServerConfig? = null

    // The control service, including its hotkey and always-on listener, must never hear a call.
    fun controlPrefs(prefs: LivePrefs) = if (ongoing && prefs.enabled) prefs.copy(enabled = false) else prefs

    suspend fun discover(server: HermesApi.ServerConfig) = LiveApi(http, server, "").discover()

    fun connectionChanged(server: HermesApi.ServerConfig?) {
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
        val api = LiveApi(http, server, session)
        val chat = vm.api.forServer(server)
        val wasPaused = vm.live.state.value.alwaysOnPaused
        vm.stopSpeaking()
        lateinit var call: LiveCall
        val peer = media { event -> scope.launch { if (current === call) call.event(event) } }
        call = LiveCall(session, capability.agent.ifBlank { settings.assistantName }, capability, "auto",
            scope, api, peer, now = { System.nanoTime() / 1_000_000 },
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

    suspend fun shutdown() {
        quitting = true
        val call = current ?: return
        call.end()
        withTimeoutOrNull(10_000) { call.state.first { it.phase == CallPhase.Ended } }
    }
}
