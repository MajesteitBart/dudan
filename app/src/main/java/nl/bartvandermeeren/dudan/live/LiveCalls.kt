package nl.bartvandermeeren.dudan.live

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import nl.bartvandermeeren.dudan.data.AppContainer
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.AppVisibility
import nl.bartvandermeeren.dudan.data.Harness
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.PushWakes
import nl.bartvandermeeren.dudan.ui.chat.PlaybackService
import okhttp3.OkHttpClient

/** Owned by the application, not the current composition or the activity being unfolded. */
internal class LiveCalls(private val app: Context, private val container: AppContainer, private val http: OkHttpClient) {
    private val scope: CoroutineScope get() = container.appScope
    private val _current = MutableStateFlow<LiveCall?>(null)
    val current = _current.asStateFlow()
    // Older builds saved every start automatically. Only an explicit opt-in covers shortcuts.
    private val consent = app.getSharedPreferences("live-approval", Context.MODE_PRIVATE)

    suspend fun discover(settings: AppSettings): LiveCapability? {
        if (settings.harness != Harness.Booper) return null
        return LiveApi(http, settings.server, "").discover()
    }

    fun consented(server: HermesApi.ServerConfig) = consent.getBoolean(PushWakes.accountOf(server), false)

    fun forgetApproval(server: HermesApi.ServerConfig) {
        consent.edit().remove(PushWakes.accountOf(server)).apply()
    }

    fun begin(server: HermesApi.ServerConfig, session: String, capability: LiveCapability, language: String, name: String,
              rememberApproval: Boolean): Boolean {
        if (_current.value != null || container.chatSettings.value?.server != server || !AppVisibility.activityResumed) return false
        val account = PushWakes.accountOf(server)
        val api = LiveApi(http, server, session, capability.savedVoice(app, account))
        val chat = container.api.forServer(server)
        container.speaker.stop()
        PlaybackService.current?.let(PlaybackService::close)
        val engine = container.engine
        lateinit var call: LiveCall
        val peer = LivePeer(app) { event ->
            scope.launch(Dispatchers.Main) { if (_current.value === call) call.event(event) }
        }
        call = LiveCall(session, capability.agent.ifBlank { name }, capability, language, scope, api, peer,
            now = SystemClock::elapsedRealtime, voiceAccount = account,
            prepare = {
                check(container.chatSettings.value?.server == server)
                val conversation = engine.conversation(session).value
                check(conversation.sessionId == session && conversation.messages.lastOrNull()?.approval == null)
                if (conversation.isNew) {
                    chat.createSession(session, requireFresh = true)
                    check(container.chatSettings.value?.server == server)
                    engine.phoneSessionCreated(session)
                    engine.refreshSessions()
                }
            },
            onClosed = { pending ->
                if (container.chatSettings.value?.server == server) afterCall(server, session, api, pending)
            })
        _current.value = call
        try {
            call.awaitService()
            ContextCompat.startForegroundService(app, Intent(app, LiveCallService::class.java)
                .setAction(LiveCallService.START).setIdentifier(call.token))
            if (rememberApproval) consent.edit().putBoolean(account, true).apply()
        } catch (_: RuntimeException) {
            call.end(CallProblem.Permission)
        }
        return true
    }

    private fun afterCall(server: HermesApi.ServerConfig, session: String, api: LiveApi, pending: Boolean) {
        val engine = container.engine
        scope.launch {
            engine.refreshSessions()
            engine.load(session)
            // Pick up remote work that settles while the same chat stays open. Reopening also syncs as usual.
            var known = pending
            for (attempt in 0 until 96) {
                delay(if (attempt == 0) 1000 else if (attempt < 12) 3500 else 10_000)
                if (container.chatSettings.value?.server != server) return@launch
                if (!AppVisibility.anyVisible) continue
                val count = runCatching { api.pending() }.getOrNull()
                if (known || attempt == 0 || count == 0) engine.sync(session)
                if (count == 0) {
                    engine.refreshSessions()
                    return@launch
                }
                if (count != null) known = count > 0
            }
        }
    }

    fun dismiss(call: LiveCall) {
        if (call === _current.value && call.state.value.phase == CallPhase.Ended) _current.value = null
    }

    fun reset() {
        _current.value?.end()
        _current.value = null
    }
}
