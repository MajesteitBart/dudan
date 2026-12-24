package nl.bartvandermeeren.dudan.data

import android.Manifest
import android.content.Context
import android.content.ContentUris
import android.content.Intent
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import nl.bartvandermeeren.dudan.DudanApp
import nl.bartvandermeeren.dudan.MainActivity
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.ui.components.GlassSheet
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import nl.bartvandermeeren.dudan.ui.theme.Palette

/** A private sheet. Opening it does not initialize the chat engine or contact an agent. */
class TodayActivity : ComponentActivity() {
    companion object {
        internal fun intent(context: Context, account: String, calendar: Boolean = false, draft: String = "") =
            Intent(context, TodayActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                putExtra("account", account)
                putExtra("calendar", calendar)
                putExtra("draft", draft.widgetText().take(240))
            }
    }

    private enum class Section { Calendar, Todoist, Local }

    private var list by mutableStateOf<TodayList?>(null)
    private var failure by mutableStateOf(false)
    private var busy by mutableStateOf(false)
    private lateinit var store: TodayStore

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val account = intent.getStringExtra("account") ?: return finish()
        store = TodayStore(applicationContext, account)
        if (intent.hasExtra("eventId")) {
            openEvent(account)
            return
        }
        enableEdgeToEdge()
        lifecycleScope.launch {
            SettingsRepository(applicationContext).flow.collect { settings ->
                if (PushWakes.accountOf(settings.server) != account) finish()
            }
        }
        setContent {
            val settings by remember { SettingsRepository(applicationContext).flow }.collectAsState(initial = null)
            val current = settings ?: return@setContent
            if (PushWakes.accountOf(current.server) != account) return@setContent
            DudanTheme(themeMode = current.themeMode, reduceTransparency = current.reduceTransparency) {
                GlassSheet(onDismiss = { finish() }) {
                    Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        var section by rememberSaveable(current.isConfigured) {
                            mutableStateOf(when {
                                intent.getBooleanExtra("calendar", false) -> Section.Calendar
                                current.isConfigured -> Section.Todoist
                                else -> Section.Local
                            })
                        }
                        val taskId = intent.getStringExtra("todoist")
                        val items = list
                        when {
                            taskId != null -> TaskActions(account, taskId)
                            failure -> Text(stringResource(R.string.today_problem), color = Palette.Danger)
                            items == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                            else -> {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    for (option in Section.entries) {
                                        if (option == Section.Todoist && !current.isConfigured) continue
                                        val label = when (option) {
                                            Section.Calendar -> stringResource(R.string.today_calendar)
                                            Section.Todoist -> "Todoist"
                                            Section.Local -> stringResource(R.string.today_local)
                                        }
                                        FilterChip(section == option, { section = option }, label = { Text(label) })
                                    }
                                }
                                if (items.hidden != null) {
                                    TextButton(enabled = !busy, onClick = { update { it.copy(hidden = null) } }) {
                                        Text(stringResource(R.string.today_restore_suggestions))
                                    }
                                }
                                // Never carry private edits from the local checklist into a Clark request.
                                val sections = rememberSaveableStateHolder()
                                sections.SaveableStateProvider(section.name) {
                                    when (section) {
                                        Section.Calendar -> Calendar(items, current.assistantName, current.isConfigured)
                                        Section.Todoist -> Tasks(items, local = false)
                                        Section.Local -> Tasks(items, local = true)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Resolve the exact occurrence again. Old launcher taps cannot reveal an event
    // after changing connections, hiding its calendar or revoking read access.
    private fun openEvent(account: String) {
        lifecycleScope.launch {
            try {
                val items = store.read()
                val event = withContext(Dispatchers.IO) {
                    if (!items.phoneCalendar || !canReadCalendar()) return@withContext null
                    nextAppointments(System.currentTimeMillis(), items.maxEvents).occurrence(
                        intent.getLongExtra("eventId", -1), intent.getLongExtra("begin", -1))
                }
                if (PushWakes.accountOf(SettingsRepository(applicationContext).current().server) != account) return@launch
                if (event != null) {
                    val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, event.eventId)
                    startActivity(Intent(Intent.ACTION_VIEW, uri)
                        .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, event.start)
                        .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, event.end))
                } else {
                    TodayWidget.refreshLocal(applicationContext)
                    Toast.makeText(this@TodayActivity, R.string.today_event_gone, Toast.LENGTH_LONG).show()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(this@TodayActivity, R.string.today_unavailable, Toast.LENGTH_LONG).show()
            } finally {
                finish()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!busy && !intent.hasExtra("eventId")) update()
    }

    private fun update(close: Boolean = false, change: ((TodayList) -> TodayList)? = null) {
        if (busy) return
        busy = true
        lifecycleScope.launch {
            try {
                list = if (change == null) store.read() else store.change(change)
                failure = false
                if (close) finish()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failure = true
            } finally {
                busy = false
            }
        }
    }

    private fun review(operation: String? = null, title: String = "", agenda: Boolean = false) {
        val request = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            action = if (operation == null) MainActivity.TODAY_REFRESH else MainActivity.TODAY_DRAFT
            putExtra(MainActivity.EXTRA_ACCOUNT, this@TodayActivity.intent.getStringExtra("account"))
            if (operation != null) {
                val draft = when {
                    !agenda -> todayDraft(operation + " " + getString(R.string.today_request_end), getString(R.string.today_data), title)
                    title.isBlank() -> "$TODAY_TAG $operation"
                    else -> todayDraft(operation, getString(R.string.today_calendar_data), title)
                }
                putExtra(Intent.EXTRA_TEXT, draft)
            }
        }
        startActivity(request)
        finish()
    }

    @Composable
    private fun Refresh() {
        TextButton(onClick = { review() }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.today_refresh))
        }
    }

    @Composable
    private fun TaskActions(account: String, id: String) {
        // Only a stable ID travels in the pending intent. After process death resolve it
        // again through the same account and inbox guards as the launcher.
        val feed by TodayWidget.feed.collectAsState()
        val task = feed?.taskFor(account, id)
        var waiting by remember { mutableStateOf(true) }
        LaunchedEffect(account, id) {
            if (task == null) {
                LatestMessagesWidget.refresh(applicationContext)
                delay(5000)
            }
            waiting = false
        }
        if (task == null) {
            if (waiting) LinearProgressIndicator(Modifier.fillMaxWidth())
            else {
                Text(stringResource(R.string.today_expired), color = Palette.TextPrimary)
                Refresh()
            }
            return
        }
        Text("Todoist", style = MaterialTheme.typography.labelLarge, color = Palette.TextSecondary)
        Text(task.title, style = MaterialTheme.typography.titleLarge, color = Palette.TextPrimary)
        Text(stringResource(R.string.today_review_hint), color = Palette.TextSecondary)
        for (choice in TodayAction.entries) {
            OutlinedButton(onClick = {
                if (TodayWidget.feed.value?.taskFor(account, id) == task) {
                    review(getString(choice.prompt, id, dueDate(true)), task.title)
                }
            }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(choice.label)) }
        }
    }

    @Composable
    private fun Tasks(items: TodayList, local: Boolean) {
        var draft by rememberSaveable { mutableStateOf(intent.getStringExtra("draft").orEmpty()) }
        var tomorrow by rememberSaveable { mutableStateOf(false) }
        Text(stringResource(R.string.today_add), style = MaterialTheme.typography.titleLarge, color = Palette.TextPrimary)
        OutlinedTextField(draft, { draft = it.take(240) }, Modifier.fillMaxWidth(), maxLines = 4,
            label = { Text(stringResource(R.string.today_task_hint)) })
        if (!local) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                FilterChip(!tomorrow, { tomorrow = false }, label = { Text(stringResource(R.string.today_today)) })
                FilterChip(tomorrow, { tomorrow = true }, label = { Text(stringResource(R.string.today_tomorrow)) })
            }
            Button(onClick = { review(getString(R.string.today_request_add, dueDate(tomorrow)), draft) },
                enabled = draft.isNotBlank(), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(R.string.today_review))
            }
            HorizontalDivider()
            Refresh()
            return
        }
        Text(stringResource(R.string.today_storage), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
        Button(onClick = { update(close = true) { it.add(draft) } }, enabled = !busy && draft.isNotBlank(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(R.string.today_local_add)) }
        for ((done, group) in items.tasks.sortedBy { it.done }.groupBy { it.done }) {
            if (done) Text(stringResource(R.string.today_done), color = Palette.TextSecondary)
            for (task in group) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(task.done, enabled = !busy, role = Role.Checkbox) { checked ->
                        update { it.check(task.id, checked) }
                    }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(task.done, onCheckedChange = null)
                    Text(task.text, Modifier.padding(start = 16.dp), color = if (done) Palette.TextSecondary else Palette.TextPrimary)
                }
            }
        }
    }

    @Composable
    private fun Calendar(items: TodayList, assistant: String, configured: Boolean) {
        val device = items.phoneCalendar
        var allowed by remember { mutableStateOf(canReadCalendar()) }
        var revision by remember { mutableIntStateOf(0) }
        var denied by rememberSaveable { mutableStateOf(false) }
        val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            allowed = granted
            denied = !granted
            if (granted) update { it.copy(calendar = true, agentFirst = false) }
        }
        LifecycleResumeEffect(device) {
            revision++
            allowed = canReadCalendar()
            TodayWidget.refreshLocal(applicationContext)
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) { revision++ }
            }
            if (device && allowed) {
                runCatching { contentResolver.registerContentObserver(CalendarContract.CONTENT_URI, true, observer) }
            }
            onPauseOrDispose { contentResolver.unregisterContentObserver(observer) }
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(device && allowed, enabled = !busy, role = Role.Switch) { checked ->
                when {
                    !checked -> update { it.copy(calendar = false, agentFirst = true) }
                    allowed -> update { it.copy(calendar = true, agentFirst = false) }
                    else -> permission.launch(Manifest.permission.READ_CALENDAR)
                }
            }, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(stringResource(R.string.today_device_calendar), color = Palette.TextPrimary)
                Text(stringResource(R.string.today_calendar_detail, assistant),
                    style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
            }
            Switch(checked = device && allowed, enabled = !busy, onCheckedChange = null)
        }
        EventLimit(items.maxEvents, enabled = !busy) { limit -> update { it.copy(eventLimit = limit) } }
        Text(stringResource(R.string.today_limit_hint), style = MaterialTheme.typography.bodySmall,
            color = Palette.TextSecondary)
        if (device && allowed) {
            var next by remember(items.maxEvents) { mutableStateOf("") }
            LaunchedEffect(items, revision) {
                next = withContext(Dispatchers.IO) {
                    try {
                        nextAppointments(System.currentTimeMillis(), items.maxEvents).joinToString("\n\n") {
                            it.title.ifBlank { getString(R.string.today_event) } + "\n" +
                                DateUtils.formatDateRange(this@TodayActivity, it.start, it.end,
                                    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME)
                        }.ifEmpty { getString(R.string.today_free) }
                    } catch (_: RuntimeException) {
                        getString(R.string.today_unavailable)
                    }
                }
            }
            Text(next, color = Palette.TextPrimary)
        } else if ((device || denied) && !allowed) {
            Text(stringResource(R.string.today_denied), color = Palette.TextSecondary)
            TextButton(onClick = {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }) { Text(stringResource(R.string.today_settings)) }
        }
        if (configured) {
            TextButton(onClick = {
                (application as DudanApp).existingContainer?.engine?.refreshSessions()
                LatestMessagesWidget.refresh(applicationContext)
                Toast.makeText(this@TodayActivity, R.string.today_syncing, Toast.LENGTH_SHORT).show()
            }) { Text(stringResource(R.string.today_sync)) }
            HorizontalDivider()
            var expanded by rememberSaveable { mutableStateOf(false) }
            TextButton(onClick = { expanded = !expanded }) {
                Text(stringResource(R.string.today_agent_once, assistant))
            }
            if (expanded) {
                var name by rememberSaveable { mutableStateOf("") }
                var count by rememberSaveable { mutableIntStateOf(1) }
                Text(stringResource(R.string.today_agenda_help, assistant), color = Palette.TextSecondary)
                OutlinedTextField(name, { name = it.take(100) }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(stringResource(R.string.today_which)) })
                EventLimit(count, label = R.string.today_draft_limit) { count = it }
                Button(onClick = { review(getString(R.string.today_agenda_request, count), name, agenda = true) },
                    modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.today_review)) }
            }
        }
    }

    @Composable
    private fun EventLimit(count: Int, enabled: Boolean = true, label: Int = R.string.today_how_many, select: (Int) -> Unit) {
        FlowRow(itemVerticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(label), color = Palette.TextPrimary)
            for (n in 1..3) FilterChip(count == n, { select(n) }, enabled = enabled,
                label = { Text(n.toString()) }, modifier = Modifier.widthIn(min = 48.dp))
        }
    }
}
