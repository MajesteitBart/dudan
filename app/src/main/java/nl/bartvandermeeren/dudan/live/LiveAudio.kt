package nl.bartvandermeeren.dudan.live

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import nl.bartvandermeeren.dudan.voice.WakeMic

private val privateKinds = setOf(OutputKind.Bluetooth, OutputKind.Headset, OutputKind.HearingAid)

/** A headset or an unknown route needs the full chooser. Built-in routes can switch in one tap. */
internal fun CallState.speakerTarget(): Output? {
    if (outputs.any { it.kind in privateKinds }) return null
    val target = when (output?.kind) {
        OutputKind.Phone -> OutputKind.Loudspeaker
        OutputKind.Loudspeaker -> OutputKind.Phone
        else -> return null
    }
    return outputs.firstOrNull { it.kind == target }
}

/** Android may announce a fallback speaker before announcing the headset removal. */
internal class PrivateOutputGuard {
    private var headset: Int? = null
    var pending: Output? = null
        private set

    fun selected(output: Output?) {
        // Keep the last confirmed headset until Android actually applies a different route.
        pending = output
    }

    fun needsReceiver(output: Output?, removed: Set<Int> = emptySet()): Boolean {
        val wanted = pending
        if (wanted != null && output != null && wanted.kind == output.kind &&
            (wanted.kind !in privateKinds || wanted.id == output.id)) {
            pending = null
            if (wanted.kind == OutputKind.Loudspeaker) headset = null
        }
        if (output?.kind in privateKinds && output?.id !in removed) headset = output?.id
        if (output?.kind == OutputKind.Phone) headset = null
        if (pending?.kind == OutputKind.Loudspeaker) return false
        val id = headset ?: return false
        if (id !in removed && output?.kind != OutputKind.Loudspeaker) return false
        headset = null
        return true
    }
}

/** Use the communication route, so the selected headset supplies both the microphone and speaker. */
internal class LiveAudio(private val context: Context, private val call: LiveCall) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var opened = false
    private var previousMode = AudioManager.MODE_NORMAL
    private val guard = PrivateOutputGuard()
    private var protecting = false
    private val verifyRoute = Runnable {
        val wanted = guard.pending ?: return@Runnable
        refresh()
        if (guard.pending === wanted) {
            guard.selected(null)
            if (protecting) {
                if (call.state.value.output?.kind !in privateKinds) call.end(CallProblem.Audio)
            } else call.notice(CallNotice.AudioRoute)
        }
    }
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(voiceAttributes()).setAcceptsDelayedFocusGain(false)
        .setOnAudioFocusChangeListener({ change ->
            if (opened && change < 0) call.end(CallProblem.Interrupted)
        }, main).build()
    private val mode = AudioManager.OnModeChangedListener {
        if (opened && (it == AudioManager.MODE_IN_CALL || it == AudioManager.MODE_RINGTONE)) call.end(CallProblem.Interrupted)
    }
    private val changed = AudioManager.OnCommunicationDeviceChangedListener { refresh() }
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = refresh()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            refresh(removed.mapTo(mutableSetOf()) { it.id })
        }
    }

    fun open() {
        check(!opened)
        previousMode = audio.mode
        check(previousMode == AudioManager.MODE_NORMAL)
        check(audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        opened = true
        WakeMic.pause()
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        audio.addOnModeChangedListener(context.mainExecutor, mode)
        audio.addOnCommunicationDeviceChangedListener(context.mainExecutor, changed)
        audio.registerAudioDeviceCallback(devices, main)
        val outputs = available()
        val preferred = outputs.firstOrNull { it.asOutput()?.kind in privateKinds && it.type != AudioDeviceInfo.TYPE_BLE_SPEAKER }
            ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
        if (preferred != null) runCatching { audio.setCommunicationDevice(preferred) }
        refresh()
    }

    fun choose(id: Int): Boolean {
        if (!opened) return false
        val device = available().firstOrNull { it.id == id } ?: return false
        val ok = request(device)
        refresh()
        return ok
    }

    private fun request(device: AudioDeviceInfo, privateFallback: Boolean = false): Boolean {
        val target = device.asOutput() ?: return false
        if (!runCatching { audio.setCommunicationDevice(device) }.getOrDefault(false)) return false
        // Acceptance is asynchronous. Use the actual communication device for the UI, even if a
        // callback arrives late or not at all. Never retry a speaker request after a headset change.
        guard.selected(target)
        protecting = privateFallback
        main.removeCallbacks(verifyRoute)
        main.postDelayed(verifyRoute, if (target.kind == OutputKind.Bluetooth) 30_000L else 2_000L)
        return true
    }

    private fun available(): List<AudioDeviceInfo> = runCatching { audio.availableCommunicationDevices }.getOrDefault(emptyList())

    private fun refresh(removed: Set<Int> = emptySet()) {
        if (!opened) return
        val output = runCatching { audio.communicationDevice?.asOutput() }.getOrNull()
        val devices = available()
        if (guard.needsReceiver(output, removed)) {
            val receiver = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
            if (receiver == null || !request(receiver, privateFallback = true)) {
                call.end(CallProblem.Audio)
                return
            }
        }
        if (guard.pending == null) main.removeCallbacks(verifyRoute)
        call.routes(output, devices.mapNotNull { it.asOutput() }.distinctBy { it.id })
    }

    fun close() {
        if (!opened) return
        opened = false
        main.removeCallbacks(verifyRoute)
        runCatching { audio.unregisterAudioDeviceCallback(devices) }
        runCatching { audio.removeOnCommunicationDeviceChangedListener(changed) }
        runCatching { audio.removeOnModeChangedListener(mode) }
        runCatching { audio.clearCommunicationDevice() }
        runCatching { audio.mode = previousMode }
        runCatching { audio.abandonAudioFocusRequest(focus) }
        WakeMic.release()
    }

    private fun AudioDeviceInfo.asOutput(): Output? {
        val kind = when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> OutputKind.Phone
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> OutputKind.Loudspeaker
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> OutputKind.Bluetooth
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_DEVICE -> OutputKind.Headset
            AudioDeviceInfo.TYPE_HEARING_AID -> OutputKind.HearingAid
            else -> return null
        }
        return Output(id, kind)
    }
}
