package nl.bartvandermeeren.dudan.data

import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.appContainer
import nl.bartvandermeeren.dudan.chat.libraryChats
import nl.bartvandermeeren.dudan.voice.SpeechText

/** Before resolving a wake, keep the registration if either channel can notify. */
internal fun wakeChannelEnabled(kind: WakeTarget.Kind?, enabled: (String) -> Boolean) = when (kind) {
    null -> enabled("replies") || enabled("scheduled")
    WakeTarget.Kind.Reply -> enabled("replies")
    WakeTarget.Kind.Heartbeat -> enabled("scheduled")
}

/** Only wake IDs go through WorkManager. Both local replies and wakes claim the same run. */
class PushWakes(
    private val context: Context,
    private val api: HermesApi,
    private val settings: SettingsRepository,
) {
    private val prefs = context.getSharedPreferences("push_wakes", Context.MODE_PRIVATE)
    private val dedup = WakeDeduper(prefs.getString("seen", "").orEmpty().split(',').filter { it.isNotEmpty() })
    private val syncing = Mutex()
    private var registeredClient: HermesApi? = null

    @Synchronized
    fun claim(account: String, run: String): Boolean {
        if (!dedup.firstSeen(sha256("$account/$run"))) return false
        prefs.edit().putString("seen", dedup.snapshot().joinToString(",")).apply()
        return true
    }

    internal fun allowed(kind: WakeTarget.Kind? = null): Boolean =
        NotificationManagerCompat.from(context).areNotificationsEnabled() && wakeChannelEnabled(kind) { channel ->
            context.getSystemService(NotificationManager::class.java)?.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE
        }

    suspend fun handle(wake: PushWake, pairedServer: HermesApi.ServerConfig? = null) {
        val current = settings.current()
        val account = accountOf(current.server)
        if (!allowed()) return
        if (pairedServer == null) {
            if (prefs.getString("account", null) != account || !prefs.contains("device")) return
        } else if (current.server != pairedServer || !current.pairedRelay || !current.privateNotifications) return
        val client = api.forServer(current.server)
        val target = client.pushWake(wake) ?: return
        if (!allowed(target.kind)) return
        if (target.kind == WakeTarget.Kind.Heartbeat) {
            val result = target.resultId ?: return
            val session = client.libraryChats("api_server", setOf(target.sessionId)).firstOrNull { it.id == target.sessionId } ?: return
            if (session.widgetOnly) {
                LatestMessagesWidget.refresh(context)
                return
            }
            if (session.mainChat) ChatInbox(context).promote(account, session.id)
            // A delayed wake may point well outside the tail. Only that exact scheduled row can alert.
            val page = if (session.latestDeliveryId != null) client.sessionAround(session.id, result)
                else client.sessionTail(session.id, 40)
            if (page.sessionId != null && page.sessionId != session.id) return
            val row = page.messages.firstOrNull { it.id == result && it.isScheduledResult } ?: return
            if (settings.current().server != current.server || !allowed(target.kind)) return
            ScheduledResultsCheck(context).deliver(account, session, row)
            withContext(Dispatchers.Main) {
                if (AppVisibility.shows(session.id) && settings.current().server == current.server) context.appContainer.engine.load(session.id)
            }
            return
        }
        // A late wake must never show a newer reply.
        val run = target.runId ?: return
        val result = client.runStatus(run)
        if (result.status != "completed" || result.sessionId != target.sessionId) return
        if (settings.current().server != current.server || !allowed(target.kind) || !claim(account, run)) return
        if (AppVisibility.showsReply(target.sessionId)) return
        val body = result.output?.takeIf { it.isNotBlank() }?.let(SpeechText::fromMarkdown)
        postChatNotification(context, target.sessionId, "replies", R.string.notification_channel_replies,
            current.assistantName, body ?: context.getString(R.string.push_reply_ready), account = account,
            messageId = replyReceipt(result.output, result.attachments.map { it.name }))
    }

    suspend fun syncRegistration() = syncing.withLock {
        val current = settings.current()
        val account = accountOf(current.server)
        val client = api.forServer(current.server)
        val previous = prefs.getString("account", null)?.let {
            PushRegistrationState(it, prefs.getString("device", null), prefs.getString("token", null))
        }
        // Never send a provider token to a legacy server, a cleartext connection or a redirect.
        val eligible = current.isConfigured && current.serverUrl.startsWith("https://", true) && allowed()
        val instance = if (previous?.account == account) prefs.getString("instance", null) else null
        val install = instance ?: UUID.randomUUID().toString()
        val registrar = PushRegistrar(pushProvider, ::sha256)
        var prior = previous
        if (prior != null && prior.account != account) {
            registrar.sync(prior, registeredClient, account, client, install, enabled = false)
            prior = null
            prefs.edit().remove("device").remove("token").apply()
        }
        val enabled = eligible && "push_register" in client.capabilities().endpoints
        val state = registrar.sync(prior, null, account, client, install, enabled)
        registeredClient = client
        prefs.edit().putString("account", account).putString("device", state.deviceId)
            .putString("token", state.tokenHash).putString("instance", install).apply()
    }

    companion object {
        fun accountOf(server: HermesApi.ServerConfig): String = sha256(server.baseUrl + "\n" + server.apiKey)
        fun sha256(value: String): String =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

class PushWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (pushProvider === PushTransport.None) return Result.success()
        val pushes = applicationContext.appContainer.pushWakes
        val id = inputData.getString("wake")
        return try {
            if (id == null) pushes.syncRegistration() else pushes.handle(PushWake(id))
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (runAttemptCount < 5) Result.retry() else Result.failure()
        }
    }

    companion object {
        fun enqueue(context: Context, wake: String? = null) {
            val request = OneTimeWorkRequestBuilder<PushWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            if (wake != null) request.setInputData(workDataOf("wake" to wake))
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            WorkManager.getInstance(context).enqueueUniqueWork("push-" + (wake ?: "registration"),
                if (wake == null) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP, request.build())
        }
    }
}
