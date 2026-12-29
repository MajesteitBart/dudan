package nl.bartvandermeeren.dudan.data

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.util.SizeF
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup.LayoutParams
import android.widget.RemoteViews
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.DudanApp
import nl.bartvandermeeren.dudan.MainActivity
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.chat.UiMessage
import okhttp3.OkHttpClient

class LatestMessagesWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = refresh(context)

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) =
        refresh(context)

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        appWidgetIds.forEach { WidgetOptions(context, it).delete() }
        refresh(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != NEXT_PAGE) return super.onReceive(context, intent)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (id in widgetIds(context)) {
            WidgetOptions(context, id).goTo(intent.getIntExtra("page", 0))
            refresh(context)
        }
    }

    override fun onDisabled(context: Context) = providerDisabled(context)

    companion object {
        internal const val NEXT_PAGE = "nl.bartvandermeeren.dudan.WIDGET_PAGE"
        private const val WORK = "latest-messages"
        private const val EXPIRY = "latest-messages-expiry"
        private val changes = MutableStateFlow(0)

        internal fun providerDisabled(context: Context) {
            refresh(context)
            if (todayIds(context).isEmpty() && widgetIds(context).isEmpty()) {
                WorkManager.getInstance(context).cancelUniqueWork(WORK)
                WorkManager.getInstance(context).cancelAllWorkByTag(EXPIRY)
            }
        }

        // The app normally owns the feed. A cold launcher or scheduled delivery can update it
        // without bringing up the chat engine, voice models or other application services.
        internal fun refresh(context: Context) {
            if ((context.applicationContext as DudanApp).existingContainer != null) changes.value++
            else if (widgetIds(context).isNotEmpty() || todayIds(context).isNotEmpty()) WorkManager.getInstance(context).enqueueUniqueWork(
                WORK, ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<WidgetUpdate>().build(),
            )
        }

        // The inbox timer handles a live process. Keep a single cold refresh per local
        // midnight as well, even after Android reclaims the process or restarts the phone.
        internal fun scheduleExpiry(context: Context, marks: Marks) {
            val deadline = marks.nextPriorityExpiry() ?: return
            val request = OneTimeWorkRequestBuilder<WidgetUpdate>()
                .setInitialDelay((deadline - System.currentTimeMillis()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                .addTag(EXPIRY)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("$EXPIRY-$deadline", ExistingWorkPolicy.KEEP, request)
        }

        internal fun observe(context: Context, app: AppContainer) {
            app.appScope.launch {
                val hosts = changes.map { WidgetHost(context) }
                combine(app.chatSettings.filterNotNull(), hosts) { settings, host ->
                    Triple(settings.server, settings.showAllChannels, host.installed to settings.assistantName)
                }.distinctUntilChanged().collectLatest { (server, all, display) ->
                    if (!display.first) return@collectLatest
                    val host = WidgetHost(context)
                    val account = PushWakes.accountOf(server)
                    if (server.apiKey.isBlank() || server.baseUrl.isBlank()) {
                        host.show(account, emptyList(), R.string.widget_empty)
                        return@collectLatest
                    }
                    host.show(account, emptyList(), R.string.widget_loading)
                    val initial = app.engine.sessions.value
                    if (!initial.loadedOnce && !initial.loading) app.engine.refreshSessions()
                    val feed = WidgetFeed(context, account, app.apiFor(server))
                    val marks = ChatInbox(context).observe(account)
                        .onEach { scheduleExpiry(context, it) }.flowOn(Dispatchers.IO)
                    combine(app.engine.sessions, app.work, marks, hosts) { sessions, work, inbox, target ->
                        val chats = widgetChats(sessions.items, inbox,
                            work.filterKeys { it in app.engine.activity.value }, allChannels = all)
                        val empty = when {
                            sessions.error != null -> R.string.activity_offline
                            !sessions.loadedOnce -> R.string.widget_loading
                            else -> R.string.widget_empty
                        }
                        Triple(chats to todaySources(chats, sessions.items, inbox), empty, target)
                    }.distinctUntilChanged().catch {
                        host.show(account, emptyList(), R.string.activity_offline)
                    }.collectLatest { (sources, empty, target) ->
                        // A just-finished answer can precede its server list update. Use the actual
                        // conversation as soon as the active turn ends, even if the list is offline.
                        feed.update(target, sources.first, sources.second, empty) { id ->
                            app.engine.conversation(id).value.messages
                        }
                    }
                }
            }
        }
    }
}

internal fun widgetIds(context: Context) = AppWidgetManager.getInstance(context)
    .getAppWidgetIds(ComponentName(context, LatestMessagesWidget::class.java))

/** One shot on placement, priority expiry or delivery when the app is cold. No periodic history sync. */
class WidgetUpdate(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as DudanApp
        val host = WidgetHost(app, cold = true)
        if (!host.installed || app.existingContainer != null) return Result.success()
        val settings = SettingsRepository(app).current()
        val account = PushWakes.accountOf(settings.server)
        try {
            if (!settings.isConfigured) {
                host.show(account, emptyList(), R.string.widget_empty)
            } else {
                val api = HermesApi(OkHttpClient()) { settings.server }
                val marks = ChatInbox(app).observe(account).first()
                LatestMessagesWidget.scheduleExpiry(app, marks)
                val sessions = api.listSessions(if (settings.showAllChannels) null else "api_server")
                val chats = widgetChats(sessions, marks, emptyMap(), allChannels = settings.showAllChannels)
                WidgetFeed(app, account, api).update(host, chats, todaySources(chats, sessions, marks), R.string.widget_empty)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (app.existingContainer == null) host.show(account, emptyList(), R.string.activity_offline)
        }
        return Result.success()
    }
}

internal data class WidgetEntry(val chat: WidgetChat, val message: WidgetMessage?)

/** Only the visible tails live in memory. A rename, pin or unchanged list never rereads history. */
private class WidgetFeed(
    val context: Context, val account: String, val api: HermesApi,
) {
    private var cache = emptyMap<String, WidgetEntry>()
    private val reader = TodayBriefReader(api)
    private var lastHost: WidgetHost? = null

    suspend fun update(
        host: WidgetHost, chats: List<WidgetChat>, sources: List<WidgetChat>, empty: Int,
        conversation: (String) -> List<UiMessage> = { emptyList() },
    ) = coroutineScope {
        val current = host.visible(chats).map { chat ->
            val row = chat.row
            val old = cache[row.id]
            val task = row.work
            val message = when {
                task != null && task.question.isNotBlank() && task.state != WorkState.Background ->
                    WidgetMessage(task.question.widgetText(), task.since, sent = true)
                old?.chat?.row?.work != null && old.chat.row.work.state != WorkState.Background && task == null ->
                    latestMessage(row.id, conversation(row.id), chat.at, context.getString(R.string.library_photo))
                old?.chat?.revision == chat.revision && old.chat.row.work == null -> old.message
                else -> null
            }
            WidgetEntry(chat, message)
        }
        cache = current.associateBy { it.chat.row.id }
        val previous = reader.visible(sources, ZonedDateTime.now())
        host.show(account, current, empty, chats, previous)
        // An explicit refresh can follow a catch-up whose list timestamp preceded the
        // actual transcript write. Read the brief again even if its summary is unchanged.
        val brief = async { if (host.hasToday) reader.read(sources, host !== lastHost, conversation) else null }
        val resolved = current.map { entry ->
            async(Dispatchers.IO) {
                val chat = entry.chat
                val id = chat.row.id
                if (entry.message != null || chat.row.session?.local == true) return@async entry
                try {
                    val messages = api.widgetTail(id, 12)
                    entry.copy(message = latestMessage(id, messages, chat.at, context.getString(R.string.library_photo)))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    entry
                }
            }
        }.awaitAll()
        cache = resolved.associateBy { it.chat.row.id }
        if (current != resolved) host.show(account, resolved, empty, chats, previous)
        val next = brief.await()
        lastHost = host
        if (previous != next) host.show(account, resolved, empty, chats, next)
    }
}

private class WidgetHost(val context: Context, private val cold: Boolean = false) {
    private val manager = AppWidgetManager.getInstance(context)
    private val sizes = widgetIds(context).associateWith { id ->
        val options = manager.getAppWidgetOptions(id)
        @Suppress("DEPRECATION")
        options.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES).orEmpty().ifEmpty {
            listOf(SizeF(180f, options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 220).toFloat()))
        }
    }
    private val fontScale = context.resources.configuration.fontScale.coerceAtLeast(1f)
    private val today = todaySizes(context)
    val hasToday = today.isNotEmpty()
    val installed = sizes.isNotEmpty() || hasToday
    private val options = sizes.keys.associateWith { WidgetOptions(context, it) }

    private fun page(id: Int, size: SizeF, chats: List<WidgetChat>): WidgetPage {
        val choice = options.getValue(id)
        return widgetPage(chats, choice.mode, size.height, fontScale, choice.page)
    }

    fun visible(chats: List<WidgetChat>) = sizes.flatMap { (id, variants) ->
        variants.flatMap { page(id, it, chats).rows }
    }
        .distinctBy { it.row.id }

    suspend fun show(
        account: String, entries: List<WidgetEntry>, empty: Int, chats: List<WidgetChat> = emptyList(),
        brief: TodayBrief? = null,
    ) = withContext(Dispatchers.Main.immediate) {
        val app = context.applicationContext as DudanApp
        if (cold && app.existingContainer != null) return@withContext
        val current = app.existingContainer?.chatSettings?.value ?: SettingsRepository(context).current()
        if (PushWakes.accountOf(current.server) != account) return@withContext
        val byId = entries.associateBy { it.chat.row.id }
        if (today.isNotEmpty()) {
            // Today shows only inbox metadata. Only Latest messages needs ordinary transcript tails.
            TodayWidget.publish(context, TodayFeed(account, todayChats(chats),
                todayStatusChats(chats), if (current.isConfigured) empty else R.string.today_setup, brief))
        }
        for ((id, variants) in sizes) {
            val mode = options.getValue(id).mode
            val layouts = variants.associateWith { size ->
                val page = page(id, size, chats)
                val rows = page.rows.mapNotNull { byId[it.row.id] }.sortedWith(
                    compareByDescending<WidgetEntry> { mode != WidgetMode.Latest && it.chat.row.mark.priority }
                        .thenByDescending { it.message?.at ?: it.chat.at }
                )
                val hint = if (mode == WidgetMode.PriorityOnly && current.isConfigured && empty == R.string.widget_empty)
                    R.string.widget_no_priority else empty
                views(account, rows, hint, size, id, mode, page)
            }
            manager.updateAppWidget(id, if (layouts.size == 1) layouts.values.first() else RemoteViews(layouts))
        }
    }

    private fun open(account: String, id: String? = null) = openWidgetChat(context, account, id)

    private fun views(
        account: String, entries: List<WidgetEntry>, empty: Int, size: SizeF, id: Int, mode: WidgetMode, page: WidgetPage,
    ) =
        RemoteViews(context.packageName, R.layout.latest_messages).apply {
            val launch = open(account)
            val priorities = entries.count { it.chat.row.mark.priority }
            val heading = when {
                mode == WidgetMode.PriorityOnly -> R.string.widget_only
                mode == WidgetMode.PriorityFirst && priorities > 0 -> R.string.widget_first
                else -> R.string.widget_title
            }
            setTextViewText(R.id.widget_heading, context.getString(heading))
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val choose = Intent(context, WidgetModeActivity::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
            setOnClickPendingIntent(R.id.widget_mode, PendingIntent.getActivity(context, id, choose, flags))
            setViewVisibility(R.id.widget_page, if (page.pages > 1) View.VISIBLE else View.GONE)
            if (page.pages > 1) {
                val next = (page.page + 1) % page.pages
                val more = Intent(context, LatestMessagesWidget::class.java).apply {
                    action = LatestMessagesWidget.NEXT_PAGE
                    identifier = "page/$id/$next"
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                    putExtra("page", next)
                }
                setTextViewText(R.id.widget_page, "${page.page + 1}/${page.pages} \u203a")
                setContentDescription(R.id.widget_page, context.getString(R.string.widget_next, next + 1, page.pages))
                setOnClickPendingIntent(R.id.widget_page, PendingIntent.getBroadcast(context, id, more, flags))
            }
            setOnClickPendingIntent(R.id.widget_header, launch)
            setOnClickPendingIntent(R.id.widget_empty, launch)
            setViewVisibility(R.id.widget_empty, if (entries.isEmpty()) View.VISIBLE else View.GONE)
            setTextViewText(R.id.widget_empty, context.getString(empty))
            removeAllViews(R.id.widget_rows)
            val filled = mode != WidgetMode.Latest && priorities > 0
            val layoutHeight = if (filled) LayoutParams.MATCH_PARENT else LayoutParams.WRAP_CONTENT
            setViewLayoutHeight(R.id.widget_rows, layoutHeight.toFloat(), TypedValue.COMPLEX_UNIT_PX)
            for ((chat, message) in entries) {
                val row = chat.row
                val height = widgetRowHeight(mode, size.height, fontScale, entries.size, priorities, row.mark.priority)
                val status = when (row.work?.state) {
                    WorkState.Approval -> R.string.activity_approval
                    WorkState.Reconnecting -> R.string.activity_reconnecting
                    WorkState.Stopping -> R.string.status_stopping
                    WorkState.Running -> R.string.activity_running
                    WorkState.Background -> R.string.activity_background
                    null -> when {
                        row.mark.unread != null -> R.string.widget_new
                        message?.sent == true -> R.string.widget_you
                        else -> null
                    }
                }
                val time = message?.at ?: chat.at
                val preview = message?.text ?: context.getString(R.string.widget_open)
                val title = row.title.widgetText().ifBlank { context.getString(R.string.untitled_chat) }
                addView(R.id.widget_rows, RemoteViews(context.packageName, R.layout.latest_message).apply {
                    setViewLayoutHeight(R.id.widget_row, height, TypedValue.COMPLEX_UNIT_DIP)
                    setViewVisibility(R.id.widget_star, if (row.mark.priority) View.VISIBLE else View.GONE)
                    val expanded = row.mark.priority && mode != WidgetMode.Latest && height >= 170 * fontScale
                    setTextViewTextSize(R.id.widget_thread, TypedValue.COMPLEX_UNIT_SP, if (expanded) 18f else 15f)
                    setTextViewTextSize(R.id.widget_preview, TypedValue.COMPLEX_UNIT_SP, if (expanded) 16f else 14f)
                    val lines = if (expanded) (height / fontScale - 36) / 20 else (height / fontScale - 32) / 17
                    setInt(R.id.widget_preview, "setMaxLines", lines.toInt().coerceIn(1, 50))
                    setTextViewText(R.id.widget_thread, title)
                    setTextViewText(R.id.widget_time, if (time <= 0) "" else DateUtils.formatDateTime(context, time,
                        if (DateUtils.isToday(time)) DateUtils.FORMAT_SHOW_TIME else DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH))
                    setTextViewText(R.id.widget_preview, if (status == null) preview else context.getString(status) + " · " + preview)
                    setTextColor(R.id.widget_preview, if (status == null) 0xffcbd7e4.toInt() else 0xff91d5ff.toInt())
                    setOnClickPendingIntent(R.id.widget_row, open(account, row.id))
                })
            }
        }
}

internal fun openWidgetChat(context: Context, account: String, id: String? = null, messageId: String? = null): PendingIntent {
    val intent = Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        identifier = if (id == null) "widget" else "widget/" + PushWakes.sha256("$account/$id/$messageId")
        if (id != null) {
            putExtra(MainActivity.EXTRA_SESSION_ID, id)
            putExtra(MainActivity.EXTRA_ACCOUNT, account)
            if (messageId != null) putExtra(MainActivity.EXTRA_MESSAGE_ID, messageId)
        }
    }
    return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}
