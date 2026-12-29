package nl.bartvandermeeren.dudan.data

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import nl.bartvandermeeren.dudan.DudanApp
import nl.bartvandermeeren.dudan.MainActivity
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.chat.BackgroundStatus
import nl.bartvandermeeren.dudan.chat.ChatEngine
import nl.bartvandermeeren.dudan.device.PhoneControl
import nl.bartvandermeeren.dudan.voice.SpeechText

/**
 * Which dudan surfaces the user can currently see; replies they can see need no notification. [openSessionId] is the
 * chat the app shows, or last showed before it went to the background or to another screen. [chatOnScreen] is false
 * while another screen, such as Settings or Scheduled tasks, covers it.
 */
object AppVisibility {
    @Volatile var activityResumed = false
    @Volatile var overlayShown = false
    @Volatile var overlaySessionId: String? = null
    @Volatile var drawerCoversChat = false
    @Volatile var openSessionId: String? = null
    @Volatile var chatOnScreen = false
    @Volatile var liveOnScreen = false
    val anyVisible: Boolean get() = activityResumed || overlayShown

    fun showsReply(sessionId: String): Boolean = shows(sessionId) ||
        (!overlayShown && activityResumed && liveOnScreen && openSessionId == sessionId)

    /** Whether the app is in front with [sessionId]'s chat on screen. */
    fun shows(sessionId: String): Boolean = if (overlayShown) overlaySessionId == sessionId
        else activityResumed && chatOnScreen && !drawerCoversChat && openSessionId == sessionId
}

/**
 * Agent turns can take minutes, and the user usually switches away meanwhile. When a reply lands
 * outside the visible chat, post a notification that opens that chat. A turn that opened an
 * app or link on the phone gets none: the user is looking at what it opened.
 *
 * Background results get one too, once each, as long as the app process runs while they come in.
 * Early warnings that one task of a batch failed don't: the batch's results follow.
 */
internal class ReplyNotifier(
    private val context: Context,
    private val engine: ChatEngine,
    private val settings: StateFlow<AppSettings?>,
    scope: CoroutineScope,
    private val pushes: PushWakes,
    private val work: StateFlow<Map<String, ChatWork>>,
) {
    private var lastSeq = engine.completedTurns.value?.seq ?: 0L
    private val acks = DeliveryAcks(context)

    init {
        scope.launch {
            engine.completedTurns.collect { turn ->
                if (turn == null || turn.seq <= lastSeq) return@collect
                lastSeq = turn.seq
                val current = settings.value ?: return@collect
                val account = PushWakes.accountOf(current.server)
                turn.runId?.let { if (!pushes.claim(account, it)) return@collect }
                if (!AppVisibility.showsReply(turn.sessionId) && !PhoneControl.openedSomething(turn.tools)) {
                    // An answer with only files names them; file names aren't markdown.
                    val body = if (turn.text.isNotBlank()) SpeechText.fromMarkdown(turn.text)
                    else context.resources.getQuantityString(R.plurals.attachment_notification, turn.files.size, turn.files.size, turn.files.joinToString(", "))
                    postChatNotification(context, turn.sessionId, CHANNEL, R.string.notification_channel_replies, current.assistantName, body, account = account)
                }
            }
        }
        scope.launch {
            engine.backgroundResults.collect { arrival ->
                if (arrival.result.interim) return@collect
                val account = settings.value?.server?.let(PushWakes::accountOf) ?: return@collect
                if (!acks.record("$account:" + arrival.key) || AppVisibility.shows(arrival.sessionId)) return@collect
                val result = arrival.result
                val title = when {
                    result.status == BackgroundStatus.Completed -> context.getString(R.string.background_done)
                    result.status == BackgroundStatus.PartlyFailed && result.taskCount != null ->
                        context.getString(R.string.background_partly_failed, result.failedCount, result.taskCount)
                    else -> context.getString(R.string.background_failed)
                }
                postChatNotification(context, arrival.sessionId, BACKGROUND_CHANNEL, R.string.notification_channel_background,
                    title, SpeechText.fromMarkdown(result.summary), account = account, arrival = Arrival.Background,
                    messageId = arrival.messageId)
            }
        }
        scope.launch {
            var pending = emptyMap<String, ChatWork>()
            val manager = context.getSystemService(NotificationManager::class.java)
            work.collect { active ->
                val waiting = active.filterValues { it.state == WorkState.Approval }
                for (id in pending.keys - waiting.keys) manager.cancel("approval:$id", id.hashCode())
                val current = settings.value
                if (current != null) for ((id, request) in waiting) {
                    if (pending[id] == request || AppVisibility.shows(id)) continue
                    // No command or approval action on the lock screen. Open the chat to decide.
                    postChatNotification(context, id, "approvals", R.string.activity_approval,
                        current.assistantName, context.getString(R.string.approval_open_chat),
                        tag = "approval:$id", account = PushWakes.accountOf(current.server), arrival = null,
                        stillCurrent = { work.value[id] == request })
                }
                pending = waiting
            }
        }
    }

    private companion object {
        const val CHANNEL = "replies"
        const val BACKGROUND_CHANNEL = "background"
    }
}

/**
 * Posts a notification that opens [sessionId] in the app, when the user allows notifications. [body] is plain text;
 * callers turn markdown into it first. A later notification with the same [tag] and [id] replaces this one.
 */
internal suspend fun postChatNotification(
    context: Context,
    sessionId: String,
    channel: String,
    @StringRes channelName: Int,
    title: String,
    body: String,
    tag: String? = null,
    id: Int = sessionId.hashCode(),
    account: String,
    arrival: Arrival? = Arrival.Reply,
    messageId: String? = null,
    resultId: String? = null,
    stillCurrent: () -> Boolean = { true },
) {
    fun visible() = if (arrival == Arrival.Reply) AppVisibility.showsReply(sessionId) else AppVisibility.shows(sessionId)
    val app = (context.applicationContext as DudanApp).existingContainer
    val settings = app?.settings ?: SettingsRepository(context)
    if (account != PushWakes.accountOf(settings.current().server) || visible()) return
    val chat = app?.engine?.sessions?.value?.items?.firstOrNull { it.id == sessionId }
    val mark = try {
        ChatInbox(context).update(account, sessionId, chat?.displayTitle.orEmpty()) {
            if (arrival == null) it else it.received(arrival, System.currentTimeMillis(), messageId)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // If mute preferences cannot be checked, keep this alert quiet and the collector alive.
        return
    }
    if (app == null && arrival != null && !mark.muted) LatestMessagesWidget.refresh(context)
    if (mark.muted || account != PushWakes.accountOf(settings.current().server) ||
        visible() || !stillCurrent()) return
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    manager.createNotificationChannel(NotificationChannel(channel, context.getString(channelName), NotificationManager.IMPORTANCE_DEFAULT))
    val open = Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .putExtra(MainActivity.EXTRA_SESSION_ID, sessionId)
    if (resultId != null) open.putExtra(MainActivity.EXTRA_MESSAGE_ID, resultId)
    open.identifier = if (resultId == null) "$account/$sessionId" else "$account/$sessionId/$resultId"
    open.putExtra(MainActivity.EXTRA_ACCOUNT, account)
    val pending = PendingIntent.getActivity(
        context, sessionId.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    val text = body.replace(Regex("\\s+"), " ").take(400)
    val notification = NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(title)
        .setContentText(text)
        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
        .setContentIntent(pending)
        .setAutoCancel(true)
        .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        .build()
    runCatching { NotificationManagerCompat.from(context).notify(tag, id, notification) }
}
