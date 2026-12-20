package nl.bartvandermeeren.dudan.live

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import nl.bartvandermeeren.dudan.MainActivity
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.appContainer

/** One non-sticky call. No credential, media token, projection grant or chat text enters an intent. */
internal class LiveCallService : Service(), CallResources {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var call: LiveCall? = null
    private var audio: LiveAudio? = null
    private var lock: PowerManager.WakeLock? = null
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) call?.share(Sharing.None)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val active = appContainer.liveCalls.current.value
        if (intent == null || active == null || intent.identifier != active.token || active.state.value.finished) {
            if (call == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        when (intent.action) {
            START -> if (call == null) attach(active)
            END -> if (active === call) active.end()
            MUTE -> if (active === call) active.toggleMute()
            STOP -> if (active === call) active.share(Sharing.None)
            SELECT -> if (active === call && active.state.value.picture?.id == intent.getStringExtra(REFERENCE)) active.selectPicture()
        }
        return START_NOT_STICKY
    }

    private fun attach(active: LiveCall) {
        call = active
        try {
            notifications.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.call_channel), NotificationManager.IMPORTANCE_LOW))
            foreground(Sharing.None)
            audio = LiveAudio(this, active).also { audio = it; it.open() }
            val power = getSystemService(PowerManager::class.java)
            lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Dudan:Live").apply { acquire(7_260_000L) }
            ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
            active.begin(this)
            scope.launch {
                active.state.map { NoticeState(it.phase, it.muted, it.sharing, it.picture?.id, it.selected != null, it.selecting) }
                    .distinctUntilChanged().collect { state ->
                        if (call === active && state.phase != CallPhase.Ended) {
                            runCatching { notifications.notify(NOTIFICATION, notification(active, active.state.value.sharing)) }
                        }
                    }
            }
        } catch (_: RuntimeException) {
            active.end(CallProblem.Audio)
            release()
        }
    }

    override fun foreground(kind: Sharing) {
        val active = checkNotNull(call)
        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or when (kind) {
            Sharing.None -> 0
            Sharing.Screen -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            Sharing.Rear, Sharing.Front -> ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        ServiceCompat.startForeground(this, NOTIFICATION, notification(active, kind), type)
    }

    override fun chooseOutput(id: Int) = audio?.choose(id) == true

    private fun notification(active: LiveCall, source: Sharing): Notification {
        val state = active.state.value
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).setIdentifier(active.token).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun action(key: String) = PendingIntent.getService(this, key.hashCode(),
            Intent(this, LiveCallService::class.java).setAction(key).setIdentifier(active.token)
                .apply { if (key == SELECT) putExtra(REFERENCE, state.picture?.id) },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val mic = getString(if (state.muted) R.string.call_muted else R.string.call_mic_on)
        val title = when (state.phase) {
            CallPhase.Connecting -> R.string.call_connecting
            CallPhase.Reconnecting -> R.string.call_reconnecting
            CallPhase.Connected -> R.string.call_channel
            else -> R.string.call_ending
        }
        val text = when {
            state.selected != null -> getString(R.string.call_review)
            state.selecting -> getString(R.string.call_capture_soon)
            source == Sharing.Screen -> getString(R.string.call_screen_on)
            source.camera -> getString(R.string.call_camera_on)
            else -> null
        }
        val builder = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(title)).setContentText(listOfNotNull(mic, text).joinToString(" · "))
            .setCategory(NotificationCompat.CATEGORY_CALL).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOnlyAlertOnce(true).setOngoing(true).setSilent(true).setContentIntent(open)
        if (source != Sharing.None) builder.addAction(0, getString(R.string.call_stop_share), action(STOP))
        if (state.picture != null && state.selected == null && !state.selecting && !state.sending && source == Sharing.Screen) {
            builder.addAction(0, getString(R.string.call_choose_frame), action(SELECT))
        } else if (state.connectedAt != null) {
            builder.addAction(0, getString(if (state.muted) R.string.call_unmute else R.string.call_mute), action(MUTE))
        }
        return builder.addAction(0, getString(R.string.call_hang_up), action(END)).build()
    }

    override fun release() {
        if (call == null) return
        call = null
        scope.cancel()
        runCatching { unregisterReceiver(screenOff) }
        audio?.close()
        audio = null
        lock?.takeIf { it.isHeld }?.release()
        lock = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        call?.end()
        release()
        super.onDestroy()
    }

    private data class NoticeState(val phase: CallPhase, val muted: Boolean, val source: Sharing,
                                   val request: String?, val selected: Boolean, val selecting: Boolean)

    companion object {
        const val START = "live.start"
        private const val END = "live.end"
        private const val MUTE = "live.mute"
        private const val STOP = "live.stop"
        private const val SELECT = "live.select"
        private const val REFERENCE = "live.reference"
        private const val NOTIFICATION = 7309
        private const val CHANNEL = "live_conversation"

        fun visible(context: Context): Boolean {
            val manager = context.getSystemService(NotificationManager::class.java)
            return manager.areNotificationsEnabled() && manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
        }
    }
}
