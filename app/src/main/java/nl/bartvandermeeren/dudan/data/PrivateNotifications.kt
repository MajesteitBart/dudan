package nl.bartvandermeeren.dudan.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import nl.bartvandermeeren.dudan.MainActivity
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.appContainer

/** A previously completed run can expire while the phone is offline. Only skip that one wake. */
internal suspend fun HermesApi.receivePrivateWake(handle: suspend (PushWake) -> Unit) {
    val wake = nextPrivateWake() ?: return
    try {
        handle(wake)
    } catch (e: HermesApi.HermesException) {
        if (e.status != 404 && e.status != 410) throw e
    }
    acknowledgePrivateWake(wake)
}

/** A paired relay can hold a request until a wake arrives. The service runs only with visible consent. */
class PrivateNotifications : Service() {
    private val scope = MainScope()
    private var listener: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (listener?.isActive == true) return START_STICKY
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.private_notifications), NotificationManager.IMPORTANCE_LOW),
        )
        try {
            state.value = Status.Checking
            startForeground(ID, notification(R.string.private_checking))
        } catch (_: IllegalStateException) {
            stopSelf()
            return START_NOT_STICKY
        }
        listener = scope.launch {
            val pushes = appContainer.pushWakes
            appContainer.settings.flow.map { settings ->
                settings.server.takeIf { eligible(settings) && pushes.allowed() }
            }.distinctUntilChanged().collectLatest { server ->
                if (server == null) stopSelf() else listen(server, pushes)
            }
        }
        return START_STICKY
    }

    private suspend fun listen(server: HermesApi.ServerConfig, pushes: PushWakes) {
        val api = appContainer.api.forServer(server)
        state.value = Status.Checking
        var retry = 0L
        while (currentCoroutineContext().isActive && pushes.allowed()) {
            try {
                api.receivePrivateWake { wake -> pushes.handle(wake, server) }
                if (state.value != Status.Listening) {
                    startForeground(ID, notification(R.string.private_listening))
                    state.value = Status.Listening
                }
                retry = 0
                // Avoid a tight loop if a proxy cuts long polls short.
                delay(1_000)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is HermesApi.HermesException && e.status in setOf(401, 403, 404)) break
                state.value = Status.Retrying
                if (retry == 0L) startForeground(ID, notification(R.string.private_retry))
                retry = (retry * 2).coerceIn(2_000L, 60_000L)
                delay(retry)
            }
        }
        if (currentCoroutineContext().isActive) stopSelf()
    }

    private fun notification(message: Int): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.private_notifications))
            .setContentText(getString(message))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(open)
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        state.value = Status.Stopped
        super.onDestroy()
    }

    enum class Status { Stopped, Checking, Listening, Retrying }

    companion object {
        private val state = MutableStateFlow(Status.Stopped)
        val status = state.asStateFlow()
        private const val CHANNEL = "private_chat_listener"
        private const val ID = 0x44554E
        private fun eligible(settings: AppSettings) =
            pushProvider === PushTransport.None && settings.pairedRelay && settings.privateNotifications

        fun sync(context: Context, settings: AppSettings, allowed: Boolean) {
            val intent = Intent(context, PrivateNotifications::class.java)
            if (!eligible(settings) || !allowed) context.stopService(intent)
            else if (AppVisibility.activityResumed) {
                try {
                    ContextCompat.startForegroundService(context, intent)
                } catch (_: IllegalStateException) {
                    // Android may already have backgrounded the activity. Retry on resume.
                }
            }
        }
    }
}
