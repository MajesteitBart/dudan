package nl.bartvandermeeren.dudan.live

import android.content.Intent
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

internal enum class CallPhase { Connecting, Connected, Reconnecting, Ending, Ended }
internal enum class CallProblem { Offline, Audio, Interrupted, Unavailable, Budget, Busy, Permission, Lost, Unconfirmed, Ended }
internal enum class CallNotice { Camera, Screen, Refused, AudioRoute, NoVideo, Picture, PicturePending, PictureSent, NoPicture, Stopped, StopFailed }
internal enum class OutputKind { Phone, Loudspeaker, Bluetooth, Headset, HearingAid }
internal data class Output(val id: Int, val kind: OutputKind)
internal data class Selection(val request: PictureRequest, val bytes: ByteArray)

internal data class CallState(
    val phase: CallPhase = CallPhase.Connecting,
    val problem: CallProblem? = null,
    val notice: CallNotice? = null,
    val muted: Boolean = false,
    val connectedAt: Long? = null,
    val remaining: Int? = null,
    val outputs: List<Output> = emptyList(),
    val output: Output? = null,
    val video: Boolean = false,
    val sharing: Sharing = Sharing.None,
    val switching: Boolean = false,
    val picture: PictureRequest? = null,
    val selected: Selection? = null,
    val selecting: Boolean = false,
    val sending: Boolean = false,
    val work: List<String> = emptyList(),
    val workLabels: Map<String, String> = emptyMap(),
    val captions: List<Caption> = emptyList(),
    val frames: VideoFeed? = null,
) {
    val finished get() = phase == CallPhase.Ended || phase == CallPhase.Ending
    val connected get() = phase == CallPhase.Connected
}

internal interface CallResources {
    fun foreground(kind: Sharing)
    fun chooseOutput(id: Int): Boolean
    fun release()
}

/** Main-thread state for a single explicit dial. Never restore a paid connection from saved UI state. */
internal class LiveCall(
    val session: String,
    val name: String,
    val capability: LiveCapability,
    private val language: String,
    private val appScope: CoroutineScope,
    private val api: CallApi,
    private val peer: CallPeer,
    private val now: () -> Long,
    private val prepare: suspend () -> Unit,
    private val onClosed: (Boolean) -> Unit,
    val voiceAccount: String = "",
) {
    val token = UUID.randomUUID().toString()
    private val key = UUID.randomUUID().toString()
    private val scope = CoroutineScope(appScope.coroutineContext + SupervisorJob(appScope.coroutineContext[Job]))
    private val _state = MutableStateFlow(CallState())
    val state = _state.asStateFlow()
    val level = MutableStateFlow(0f)
    private var resources: CallResources? = null
    private var callId: String? = null
    private var submitting = false
    private var submittedAt = 0L
    private var firstPlayout: Long? = null
    private var activeAudio = false
    private var started = false
    private var transport = false
    private var control = true
    private var remoteReady = false
    private var loss: Job? = null
    private var noticeJob: Job? = null
    private var visualRevision = 0
    private var snapshot: Job? = null
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val visualLock = Mutex()
    private val current get() = _state.value
    private fun change(transform: CallState.() -> CallState) { _state.value = current.transform() }

    fun awaitService() {
        scope.launch {
            delay(7_000)
            if (!started) end(CallProblem.Unavailable)
        }
    }

    fun begin(bridge: CallResources) {
        if (started || current.finished) return
        started = true
        resources = bridge
        scope.launch {
            try {
                withTimeout(48_000) {
                    prepare()
                    val offer = peer.offer(capability.video || capability.screen)
                    currentCoroutineContext().ensureActive()
                    submitting = true
                    submittedAt = now()
                    val lease = api.start(offer, language, key)
                    callId = lease.id
                    val video = peer.answer(lease.answer)
                    currentCoroutineContext().ensureActive()
                    change { copy(video = video, remaining = lease.seconds) }
                    if (!video && (capability.video || capability.screen)) notice(CallNotice.NoVideo)
                    updateConnection()
                    scope.launch { heartbeat(lease.id) }
                    scope.launch {
                        while (isActive) {
                            val previous = level.value
                            level.value = if (current.connected) runCatching { peer.level() }.getOrDefault(0f) else 0f
                            // Only a boolean activity hint leaves the device. Silence and a live network
                            // connection alone must never keep the paid lease open.
                            if (previous > 0.12f && level.value > 0.12f) activeAudio = true
                            delay(if (current.connected) 170 else 600)
                        }
                    }
                    scope.launch {
                        delay(lease.seconds.coerceIn(1, 7200) * 1000L)
                        end(CallProblem.Ended)
                    }
                    delay(13_000)
                    if (current.connectedAt == null) end(CallProblem.Offline)
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                end(CallProblem.Offline)
            } catch (e: CancellationException) {
                throw e
            } catch (e: LiveFailure) {
                end(when {
                    e.status == 429 -> CallProblem.Budget
                    e.code == "live_busy" -> CallProblem.Busy
                    e.status == 0 -> CallProblem.Offline
                    else -> CallProblem.Unavailable
                })
            } catch (_: Exception) {
                end(CallProblem.Unavailable)
            } catch (_: LinkageError) {
                end(CallProblem.Unavailable)
            }
        }
    }

    private suspend fun heartbeat(id: String) {
        while (scope.isActive) {
            val revision = visualRevision
            val source = current.sharing
            try {
                val activity = activeAudio
                activeAudio = false
                val pulse = api.heartbeat(id, source, firstPlayout, activity, revision)
                currentCoroutineContext().ensureActive()
                if (pulse.state == "ended") { end(CallProblem.Ended); return }
                if (pulse.state == "connected") remoteReady = true
                control = pulse.state != "reconnecting"
                if (revision == visualRevision) {
                    val request = pulse.picture?.takeIf { it.source == source && capability.still && !current.switching }
                    if (request != current.picture) clearSelection()
                    change { copy(picture = request, captions = pulse.captions, remaining = pulse.remaining, work = pulse.work, workLabels = pulse.workLabels) }
                }
                updateConnection()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is LiveFailure && e.status in listOf(401, 403, 404, 409)) { end(CallProblem.Ended); return }
                control = false
                updateConnection()
            }
            withTimeoutOrNull(if (control) 2_500L else 1_000L) { changes.receive() }
        }
    }

    fun event(event: MediaEvent) {
        if (current.finished) return
        when (event) {
            MediaEvent.FirstPlayout -> {
                if (submitting && firstPlayout == null) firstPlayout = (now() - submittedAt).coerceAtLeast(0)
                return
            }
            MediaEvent.Ended -> return end(CallProblem.Ended)
            MediaEvent.AudioError -> return end(CallProblem.Audio)
            MediaEvent.Failed -> return end(CallProblem.Lost)
            MediaEvent.Started -> remoteReady = true
            MediaEvent.TransportUp -> transport = true
            MediaEvent.Reconnecting -> transport = false
            MediaEvent.ShareEnded, MediaEvent.ShareError -> {
                if (event == MediaEvent.ShareError) notice(if (current.sharing.camera) CallNotice.Camera else CallNotice.Screen)
                share(Sharing.None)
                return
            }
        }
        updateConnection()
    }

    private fun updateConnection() {
        if (current.finished) return
        if (transport && remoteReady && control && callId != null) {
            loss?.cancel()
            loss = null
            change { copy(phase = CallPhase.Connected, connectedAt = connectedAt ?: now()) }
        } else if (current.connectedAt != null) {
            change { copy(phase = CallPhase.Reconnecting) }
            if (loss == null) loss = scope.launch {
                delay(10_000)
                end(CallProblem.Lost)
            }
        }
    }

    fun routes(selected: Output?, choices: List<Output>) {
        if (!current.finished) change { copy(output = selected, outputs = choices) }
    }

    fun chooseOutput(id: Int) {
        if (!current.finished && current.outputs.any { it.id == id } && resources?.chooseOutput(id) != true) notice(CallNotice.AudioRoute)
    }

    fun toggleMute() {
        if (current.finished || current.connectedAt == null) return
        val muted = !current.muted
        change { copy(muted = muted) }
        scope.launch {
            try { peer.mute(muted) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { end(CallProblem.Audio) }
        }
    }

    fun share(kind: Sharing, grant: Intent? = null) {
        if (current.finished) return
        if (kind != Sharing.None && (!current.connected || !current.video || current.switching ||
                (kind.camera && !capability.video) || (kind == Sharing.Screen && (grant == null || !capability.screen)))) return
        val revision = ++visualRevision
        clearSelection()
        change { copy(switching = true, picture = null, frames = null) }
        scope.launch {
            visualLock.withLock {
                if (revision != visualRevision) return@withLock
                try {
                    // Escalate foreground types only from the user's permission result, before opening hardware.
                    if (kind != Sharing.None) resources?.foreground(kind)
                    val hub = peer.share(kind, grant)
                    if (revision != visualRevision) return@withLock
                    change { copy(sharing = kind, switching = false, frames = hub) }
                    if (kind == Sharing.None) resources?.foreground(kind)
                    changes.trySend(Unit)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    runCatching { peer.share(Sharing.None, null) }
                    if (revision != visualRevision) return@withLock
                    change { copy(sharing = Sharing.None, switching = false, frames = null) }
                    runCatching { resources?.foreground(Sharing.None) }
                    notice(if (kind.camera) CallNotice.Camera else CallNotice.Screen)
                    changes.trySend(Unit)
                }
            }
        }
    }

    fun selectPicture() {
        val request = current.picture ?: return
        val hub = current.frames ?: return
        if (current.sending || current.selecting || current.finished || !current.connected) return
        clearSelection()
        val revision = visualRevision
        change { copy(selecting = true) }
        snapshot = scope.launch {
            try {
                // Screen sharing needs time to return to the shared app and dismiss the notification shade.
                if (request.source == Sharing.Screen) {
                    notice(CallNotice.PicturePending)
                    delay(3_000)
                }
                val bytes = hub.selected()
                if (current.picture == request && visualRevision == revision && !current.finished) {
                    change { copy(selected = Selection(request, bytes)) }
                } else bytes.fill(0)
            } catch (e: CancellationException) {
                if (isActive) notice(CallNotice.Picture)
                throw e
            } catch (_: Exception) {
                notice(CallNotice.Picture)
            } finally {
                if (visualRevision == revision) change { copy(selecting = false) }
            }
        }
    }

    fun clearSelection() {
        snapshot?.cancel()
        snapshot = null
        current.selected?.bytes?.fill(0)
        change { copy(selected = null, selecting = false) }
    }

    fun submitPicture(withPicture: Boolean) {
        val id = callId ?: return
        val request = current.picture ?: return
        if (!current.connected || current.switching || current.sending || current.selecting || request.source != current.sharing) return
        val bytes = if (withPicture) current.selected?.takeIf { it.request == request }?.bytes?.copyOf() ?: return else null
        clearSelection()
        change { copy(sending = true) }
        scope.launch {
            try {
                api.reference(id, request, bytes)
                if (current.picture == request) change { copy(picture = null) }
                notice(if (withPicture) CallNotice.PictureSent else CallNotice.NoPicture)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice(CallNotice.Picture)
            } finally {
                bytes?.fill(0)
                change { copy(sending = false) }
                changes.trySend(Unit)
            }
        }
    }

    fun stopWork(id: String) {
        val call = callId ?: return
        if (id !in current.work || current.finished) return
        scope.launch {
            val stopped = runCatching { api.stop(call, id) }.getOrDefault(false)
            notice(if (stopped) CallNotice.Stopped else CallNotice.StopFailed)
            changes.trySend(Unit)
        }
    }

    fun notice(message: CallNotice) {
        if (current.finished) return
        change { copy(notice = message) }
        noticeJob?.cancel()
        noticeJob = scope.launch {
            delay(4_000)
            change { copy(notice = null) }
        }
    }

    fun end(problem: CallProblem? = null) {
        if (current.finished) return
        ++visualRevision
        clearSelection()
        change { copy(phase = CallPhase.Ending, problem = problem, frames = null, notice = null, picture = null, captions = emptyList(), workLabels = emptyMap()) }
        scope.cancel()
        val lease = callId
        appScope.launch {
            val remote = async {
                runCatching {
                    if (lease != null) api.end(lease) else if (submitting) api.cancelStart(key)
                }.isSuccess
            }
            try { peer.close() } catch (_: Exception) { } catch (_: LinkageError) { }
            runCatching { resources?.release() }
            resources = null
            val closed = remote.await() || peer.finalized
            change { copy(phase = CallPhase.Ended, sharing = Sharing.None, switching = false,
                problem = if (!closed && (problem == null || lease != null)) CallProblem.Unconfirmed else problem) }
            onClosed(current.work.isNotEmpty())
        }
    }
}
