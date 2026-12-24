package nl.bartvandermeeren.dudan.data

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.CalendarContract
import android.util.SizeF
import android.widget.RemoteViews
import android.widget.Toast
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.R

internal fun todayIds(context: Context) = AppWidgetManager.getInstance(context)
    .getAppWidgetIds(ComponentName(context, TodayWidget::class.java))

internal fun todaySizes(context: Context): Map<Int, List<SizeF>> {
    val manager = AppWidgetManager.getInstance(context)
    return todayIds(context).associateWith { id ->
        val options = manager.getAppWidgetOptions(id)
        @Suppress("DEPRECATION")
        options.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES).orEmpty().distinct().ifEmpty {
            // Older hosts give portrait width and landscape height as the two minima.
            val width = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 280).toFloat()
            val height = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 280).toFloat()
            val tall = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT).toFloat().coerceAtLeast(height)
            val wide = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH).toFloat().coerceAtLeast(width)
            listOf(SizeF(width, tall), SizeF(wide, height)).distinct()
        }
    }
}

internal data class TodayFeed(
    val account: String, val entries: List<WidgetChat>, val chats: List<WidgetChat>, val empty: Int,
    val brief: TodayBrief? = null,
)

internal fun TodayFeed.taskFor(expectedAccount: String, id: String, now: ZonedDateTime = ZonedDateTime.now()): FocusTask? =
    brief?.takeIf { account == expectedAccount && it.fresh(now) }?.tasks?.find { it.id == id }

class TodayWidget : AppWidgetProvider() {
    override fun onEnabled(context: Context) = LatestMessagesWidget.refresh(context)

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = refreshLocal(context)

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        refreshLocal(context)
        LatestMessagesWidget.refresh(context)
    }

    override fun onDisabled(context: Context) {
        observeCalendar(context.applicationContext, false)
        latest.value = null
        WorkManager.getInstance(context).cancelUniqueWork(BOUNDARY)
        LatestMessagesWidget.providerDisabled(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_MY_PACKAGE_REPLACED -> if (todayIds(context).isNotEmpty()) LatestMessagesWidget.refresh(context)
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_LOCALE_CHANGED -> refreshLocal(context)
            COMPLETE, HIDE -> {
                val account = intent.getStringExtra("account") ?: return
                val task = intent.getStringExtra("task") ?: return
                val revision = intent.getStringExtra("revision")
                if (intent.action == HIDE) {
                    if (revision == null || todayIds(context).isEmpty()) return
                    val cached = feed.value
                    if (cached != null && (cached.account != account || cached.brief?.revision != revision)) return
                } else if (intent.getIntExtra("widget", -1) !in todayIds(context)) return
                val pending = goAsync()
                CoroutineScope(Dispatchers.Main).launch {
                    try {
                        TodayStore(context.applicationContext, account).change {
                            if (intent.action == HIDE && revision != null) it.hideSuggestion(revision, task)
                            else it.check(task, true)
                        }
                    } catch (_: Exception) {
                        Toast.makeText(context, R.string.today_problem, Toast.LENGTH_LONG).show()
                    } finally {
                        pending.finish()
                    }
                }
            }
            else -> super.onReceive(context, intent)
        }
    }

    companion object {
        internal const val HIDE = "nl.bartvandermeeren.dudan.today.HIDE"
        const val COMPLETE = "nl.bartvandermeeren.dudan.today.COMPLETE"
        private const val BOUNDARY = "today-boundary"
        private val latest = MutableStateFlow<TodayFeed?>(null)
        internal val feed = latest.asStateFlow()

        internal fun publish(context: Context, next: TodayFeed) {
            latest.value = next
            refreshLocal(context)
        }

        // A cached process can be frozen. A one-shot provider trigger wakes it without
        // polling. Keep this job separate from WorkManager's cold-start reconciliation.
        private const val CALENDAR_JOB = 0x544F4441
        internal fun observeCalendar(context: Context, enabled: Boolean) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (!enabled) {
                scheduler.cancel(CALENDAR_JOB)
                return
            }
            if (scheduler.getPendingJob(CALENDAR_JOB) != null) return
            val change = JobInfo.TriggerContentUri(CalendarContract.CONTENT_URI,
                JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS)
            val service = ComponentName(context, TodayCalendarChange::class.java)
            scheduler.schedule(JobInfo.Builder(CALENDAR_JOB, service)
                .addTriggerContentUri(change)
                .setTriggerContentUpdateDelay(1000)
                .setTriggerContentMaxDelay(5000)
                .build())
        }

        // Local changes use the in-memory feed whenever available.
        internal fun refreshLocal(context: Context) {
            if (todayIds(context).isEmpty()) return
            WorkManager.getInstance(context).enqueueUniqueWork("today-render", ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<TodayRender>().build())
        }

        internal fun schedule(context: Context, event: Appointment?, now: Long, expiry: Long?) {
            val manager = WorkManager.getInstance(context)
            val boundary = listOfNotNull(event?.start?.minus(MEETING_WINDOW), event?.start, expiry)
                .filter { it > now }.minOrNull()
            if (boundary == null) {
                manager.cancelUniqueWork(BOUNDARY)
                return
            }
            manager.enqueueUniqueWork(BOUNDARY, ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<TodayRender>()
                .setInitialDelay((boundary - now).coerceAtLeast(1000), TimeUnit.MILLISECONDS).build())
        }
    }
}

class TodayCalendarChange : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        TodayWidget.refreshLocal(applicationContext)
        return false
    }

    override fun onStopJob(params: JobParameters) = true
}

class TodayRender(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val context = applicationContext
        val sizes = todaySizes(context)
        if (sizes.isEmpty()) return@withContext Result.success()
        val repo = SettingsRepository(context)
        val settings = repo.current()
        val account = PushWakes.accountOf(settings.server)
        val cached = TodayWidget.feed.value?.takeIf { it.account == account }
        // Android may reclaim the app while RemoteViews remain on the launcher. Rehydrate
        // through the normal filtered account feed, never a persisted copy of the previews.
        if (cached == null && settings.isConfigured) LatestMessagesWidget.refresh(context)
        val feed = cached ?: TodayFeed(account, emptyList(), emptyList(),
            if (settings.isConfigured) R.string.widget_loading else R.string.today_setup)
        val list = try {
            TodayStore(context, account).read()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val now = ZonedDateTime.now()
        val time = now.toInstant().toEpochMilli()
        val enabled = list?.phoneCalendar == true && context.canReadCalendar()
        var hint = if (enabled) R.string.today_free else R.string.today_connect
        val events = if (enabled) try {
            context.nextAppointments(time, list.maxEvents)
        } catch (_: RuntimeException) {
            hint = R.string.today_unavailable
            emptyList()
        } else emptyList()
        val manager = AppWidgetManager.getInstance(context)
        val brief = feed.brief?.takeIf { it.fresh(now) }
        val renderer = TodayViews(context, settings.assistantName, feed.copy(brief = brief?.visibleSuggestions(list?.hidden)),
            hint, events, now, repo.clarkAvatar.first())
        for ((id, variants) in sizes) {
            // Some launchers include their outer padding in the options but subtract it
            // when selecting a layout. Without slack Android picks the smallest variant.
            val layouts = variants.associate { size ->
                val fit = SizeF((size.width - 16).coerceAtLeast(1f), (size.height - 16).coerceAtLeast(1f))
                fit to renderer.build(SizeF(fit.width, (size.height - 8).coerceAtLeast(1f)))
            }
            ensureActive()
            if (PushWakes.accountOf(repo.current().server) != account) return@withContext Result.success()
            manager.updateAppWidget(id, if (layouts.size == 1) layouts.values.first() else RemoteViews(layouts))
        }
        ensureActive()
        TodayWidget.observeCalendar(context, enabled)
        TodayWidget.schedule(context, events.firstOrNull(), time, brief?.let {
            now.toLocalDate().plusDays(1).atStartOfDay(now.zone).toInstant().toEpochMilli()
        })
        Result.success()
    }
}
