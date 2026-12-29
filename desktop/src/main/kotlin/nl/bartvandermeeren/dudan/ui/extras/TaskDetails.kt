package nl.bartvandermeeren.dudan.ui.extras

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.chat.HistoryMapper
import nl.bartvandermeeren.dudan.chat.UiMessage
import nl.bartvandermeeren.dudan.chat.jobPreference
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.JobInfo
import nl.bartvandermeeren.dudan.data.JobResult
import nl.bartvandermeeren.dudan.data.ScheduleText
import nl.bartvandermeeren.dudan.data.TaskSettings
import nl.bartvandermeeren.dudan.desktop.SnoozeOption
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.components.GlassDialog
import nl.bartvandermeeren.dudan.ui.components.GlassDropdownMenu
import nl.bartvandermeeren.dudan.ui.components.GlassSheet
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import nl.bartvandermeeren.dudan.voice.SpeechText
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** Shared chats can contain several tasks with identical names. Only dedicated chats supply a fallback id. */
internal fun taskResults(messages: List<UiMessage>, jobId: String?, chatJobId: String?, selected: String?): List<UiMessage> =
    messages.asReversed().filter { message ->
        val label = message.scheduled ?: return@filter false
        if (jobId == null) message.id == selected else (label.jobId ?: chatJobId) == jobId
    }

/** Identify the exact task even in shared chats. Scheduler instructions belong to the job, not the draft. */
internal fun taskEditDraft(
    id: String,
    name: String?,
    schedule: String?,
    timezone: String?,
    status: String?,
    model: String?,
    request: (String) -> String,
): String {
    fun singleLine(value: String?) = value?.lineSequence()?.joinToString(" ")?.trim()?.takeIf { it.isNotEmpty() }
    val title = singleLine(name)?.takeUnless { it == id }?.let { "“$it” (ID $id)" } ?: id
    val details = listOfNotNull(
        singleLine(schedule),
        singleLine(timezone)?.takeUnless { schedule?.contains(it) == true },
        status,
        singleLine(model),
    )
    return listOf(details.joinToString(" · "), request(title)).filter { it.isNotEmpty() }.joinToString("\n\n")
}

@Composable
internal fun TaskDetails(
    vm: MainViewModel,
    settings: AppSettings,
    jobId: String?,
    title: String?,
    chatId: String?,
    chatJobId: String?,
    transcript: List<UiMessage>? = null,
    selected: String? = null,
    summary: JobInfo? = null,
    inlineActions: (@Composable () -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val api = remember(settings.server) { vm.api.forServer(settings.server) }
    val paired = settings.pairedRelay
    val zone = remember { ZoneId.systemDefault() }
    val today = LocalDate.now(zone)
    val locale = remember { Locale.getDefault() }
    val text = remember(locale) { ScheduleText(locale) }
    var attempt by remember { mutableIntStateOf(0) }
    var prompt by remember(api, jobId) { mutableStateOf<String?>(null) }
    var configuration by remember(api, jobId) { mutableStateOf(summary?.settings) }
    var info by remember(api, jobId) { mutableStateOf(summary) }
    // A scheduled result opened from chat has an id but no list row. Read its summary independently
    // so missing schedule access never hides the prompt or chat history.
    LaunchedEffect(api, jobId, attempt) {
        if (paired && jobId != null && summary == null) {
            try {
                info = api.taskSummaries().jobs.singleOrNull { it.id == jobId }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Older relays may only expose the result.
            }
        }
    }
    var loading by remember { mutableStateOf(jobId != null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(api, jobId, attempt) {
        if (jobId == null) return@LaunchedEffect
        loading = true
        failed = false
        try {
            if (paired) {
                val detail = api.taskDetail(jobId)
                prompt = detail?.prompt
                if (detail != null) configuration = detail.settings
            } else {
                val job = try {
                    api.job(jobId).takeIf { it.id == jobId }
                } catch (e: HermesApi.HermesException) {
                    if (!HermesApi.lacksJobEndpoint(e)) throw e
                    summary ?: api.jobs().jobs.firstOrNull { it.id == jobId }
                }
                info = job
                configuration = job?.settings ?: summary?.settings
                prompt = job?.prompt
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed = e !is HermesApi.HermesException || e.status !in listOf(403, 404)
        } finally {
            loading = false
        }
    }

    // A migrated job has its own safe history, including results that never became chat messages.
    val sessions by vm.sessions.collectAsState()
    val waitForJob = loading && sessions.items.any { it.mainChat && it.id == chatId }
    // Older servers only offer chat history. Avoid reading the whole main conversation on newer servers.
    var page by remember(api, chatId) { mutableStateOf<List<UiMessage>?>(null) }
    var historyFailed by remember(api, chatId) { mutableStateOf(false) }
    var historyAttempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(api, chatId, historyAttempt, waitForJob, info?.recentResults) {
        if (chatId == null || transcript != null || info?.recentResults != null || waitForJob) return@LaunchedEffect
        historyFailed = false
        try {
            val response = api.sessionMessages(chatId)
            check(response.sessionId == null || response.sessionId == chatId)
            page = withContext(Dispatchers.Default) { HistoryMapper.map(response.messages) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            historyFailed = true
        }
    }

    // A desktop sheet has its own composition. Read state here so the details update after the request finishes.
    val body: @Composable () -> Unit = {
        val previous = sessions.items.firstOrNull { it.jobHistory && it.jobId == jobId && jobId != null }
        val messages = transcript ?: page
        val results = remember(messages, jobId, chatJobId, selected) {
            taskResults(messages.orEmpty(), jobId, chatJobId, selected)
        }
        val current = info
        val recentResults = current?.recentResults
        val mainDelivery = sessions.items.any { it.mainChat && it.id == current?.sessionId }
        val config = configuration ?: current?.settings
        val name = current?.displayName?.takeUnless { it == jobId && !title.isNullOrBlank() } ?: title
        val schedule = current?.let { text.summary(it, zone, today) }
        val status = current?.let { stringResource(if (it.paused || !it.enabled) Res.string.task_paused else Res.string.task_active) }
        val draft = jobId?.takeIf { it.isNotBlank() }?.let { id ->
            val taskSchedule = current?.let { text.summary(it, it.zoneId ?: zone, today) }
            val template = stringResource(Res.string.task_edit_draft)
            taskEditDraft(id, name, taskSchedule, current?.timezone, status, config?.model) { template.format(locale, it) }
        }
        var confirmDiscard by remember(jobId) { mutableStateOf(false) }
        fun startEdit() {
            confirmDiscard = false
            if (draft != null && vm.startTaskEdit(draft)) onDismiss()
        }

        if (confirmDiscard) {
            GlassDialog(
                onDismissRequest = { confirmDiscard = false },
                title = { Text(stringResource(Res.string.task_edit_chat)) },
                text = { Text(stringResource(Res.string.task_edit_replace)) },
                confirmButton = {
                    TextButton(onClick = ::startEdit) { Text(stringResource(Res.string.job_discard), color = Palette.Danger) }
                },
                dismissButton = {
                    TextButton(onClick = { confirmDiscard = false }) { Text(stringResource(Res.string.cancel)) }
                },
            )
        }
        val listState = rememberLazyListState()
        Box(Modifier.fillMaxWidth()) {
            LazyColumn(
                Modifier.fillMaxWidth(),
                state = listState,
                contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            name ?: stringResource(Res.string.session_scheduled_task),
                            Modifier.weight(1f, fill = false),
                            style = MaterialTheme.typography.titleLarge,
                            color = Palette.TextPrimary,
                        )
                        if (draft != null) PlainIconButton(
                            Icons.Outlined.Edit,
                            stringResource(Res.string.task_edit_chat),
                            iconSize = 22.dp,
                            tint = LocalAccent.current.soft,
                            onClick = { if (vm.wouldLoseDraft()) confirmDiscard = true else startEdit() },
                        )
                    }
                    if (status != null) Text(listOfNotNull(status, schedule).joinToString(" · "), color = Palette.TextSecondary)
                    if (paired) Text(
                        stringResource(if (draft == null) Res.string.task_readonly else Res.string.task_edit_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.TextSecondary,
                    )
                }
                if (inlineActions != null) item { inlineActions() }
                if (jobId != null && mainDelivery) item {
                    TaskAlerts(vm, sessions.items.jobPreference(jobId), name.orEmpty(), text, zone, today)
                }
                if (previous != null && previous.id != chatId) item {
                    TextButton(onClick = { onDismiss(); vm.openSession(previous.id) }) {
                        Text(stringResource(Res.string.task_previous_chat))
                    }
                }
                config?.let { current ->
                    item { TaskConfiguration(current, info?.timezone) }
                }
                if (config?.type != "script" || !prompt.isNullOrBlank()) item {
                    Text(
                        stringResource(Res.string.job_prompt),
                        Modifier.padding(bottom = 12.dp),
                        style = MaterialTheme.typography.titleMedium,
                        color = Palette.TextPrimary,
                    )
                    when {
                        loading -> CircularProgressIndicator()
                        failed -> BrowseFailure { attempt++ }
                        jobId == null -> Text(stringResource(Res.string.task_missing_id), color = Palette.TextSecondary)
                        prompt.isNullOrBlank() -> Text(stringResource(Res.string.task_prompt_unavailable), color = Palette.TextSecondary)
                        else -> SelectionContainer { Text(prompt.orEmpty(), color = Palette.TextPrimary) }
                    }
                }
                item {
                    HorizontalDivider(color = Palette.Hairline)
                    Text(
                        stringResource(Res.string.task_recent_results),
                        Modifier.padding(top = 16.dp),
                        style = MaterialTheme.typography.titleMedium,
                        color = Palette.TextPrimary,
                    )
                    if (chatId != null && transcript == null) {
                        TextButton(onClick = {
                            onDismiss()
                            vm.openSession(chatId)
                        }) { Text(stringResource(Res.string.task_open_chat)) }
                    }
                }
                when {
                    recentResults != null && recentResults.isNotEmpty() -> items(recentResults) { result ->
                        TaskResult(result, text.serverTime(result.at, zone, today)) { session, message ->
                            onDismiss()
                            vm.openMessage(session, message)
                        }
                    }
                    recentResults != null -> item { Text(stringResource(Res.string.task_empty_history), color = Palette.TextSecondary) }
                    historyFailed -> item { BrowseFailure { historyAttempt++ } }
                    chatId != null && messages == null -> item { CircularProgressIndicator() }
                    chatId == null || results.isEmpty() -> item { Text(stringResource(Res.string.task_empty_history), color = Palette.TextSecondary) }
                    else -> items(results, key = { it.id }) { result ->
                        val label = stringResource(Res.string.task_open_message)
                        Column(
                            Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = label) {
                                onDismiss()
                                vm.openTaskResult(chatId, result.id)
                            }.padding(vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            result.scheduled?.atMs?.let {
                                val at = LocalDateTime.ofInstant(Instant.ofEpochMilli(it), zone)
                                Text(text.moment(at, today), style = MaterialTheme.typography.labelLarge, color = Palette.TextSecondary)
                            }
                            val preview = remember(result.text) { SpeechText.fromMarkdown(result.text).ifBlank { result.text } }
                            if (preview.isNotBlank()) Text(preview, maxLines = 4, overflow = TextOverflow.Ellipsis, color = Palette.TextPrimary)
                            Text(label, style = MaterialTheme.typography.labelLarge, color = LocalAccent.current.soft)
                        }
                    }
                }
            }
            if (inlineActions != null) {
                VerticalScrollbar(
                    rememberScrollbarAdapter(listState),
                    Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 8.dp, horizontal = 2.dp),
                )
            }
        }
    }
    if (inlineActions != null) body() else GlassSheet(onDismiss) { body() }
}

@Composable
private fun TaskResult(result: JobResult, time: String?, open: (String, String) -> Unit) {
    val status = when (result.status) {
        "published" -> stringResource(Res.string.task_published)
        "retained" -> stringResource(Res.string.task_retained)
        "failed" -> stringResource(Res.string.task_failed)
        "uncertain" -> stringResource(Res.string.task_uncertain)
        "skipped" -> stringResource(Res.string.task_skipped)
        "expired" -> stringResource(Res.string.task_expired)
        "cancelled" -> stringResource(Res.string.task_cancelled)
        "no_work" -> stringResource(Res.string.task_no_work)
        "coalesced" -> stringResource(Res.string.task_coalesced)
        "shadow" -> stringResource(Res.string.task_shadow)
        else -> result.status
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(listOfNotNull(time, status).joinToString(" · "), style = MaterialTheme.typography.labelLarge,
            color = if (result.status == "failed") Palette.Danger else Palette.TextSecondary)
        result.text?.takeIf { it.isNotBlank() }?.let { body ->
            SelectionContainer { Text(body, color = Palette.TextPrimary) }
        }
        val session = result.sessionId
        val message = result.messageId
        if (!session.isNullOrBlank() && !message.isNullOrBlank()) {
            TextButton(onClick = { open(session, message) }) { Text(stringResource(Res.string.task_open_message)) }
        }
    }
}

@Composable
private fun TaskAlerts(vm: MainViewModel, id: String, title: String, text: ScheduleText, zone: ZoneId, today: LocalDate) {
    var options by remember(id) { mutableStateOf(false) }
    val marks by vm.marks.current.collectAsState()
    val mark = marks.of(id)
    val muted = mark.muted
    val until = mark.snoozedUntil
    fun mute() = vm.toggleMuted(id, title)
    fun snooze(period: SnoozeOption?) {
        options = false
        if (period == null) vm.unsnooze(id) else vm.snooze(id, period)
    }
    Column(Modifier.fillMaxWidth()) {
        if (until != null) {
            val at = LocalDateTime.ofInstant(Instant.ofEpochMilli(until), zone)
            Text(stringResource(Res.string.inbox_later_feedback, text.moment(at, today)), color = Palette.TextSecondary)
        }
        Row {
            TextButton(onClick = ::mute) {
                Text(stringResource(if (muted) Res.string.task_unmute else Res.string.task_mute))
            }
            Box {
                TextButton(onClick = { if (until == null) options = true else snooze(null) }) {
                    Text(stringResource(if (until == null) Res.string.inbox_snooze else Res.string.task_unsnooze))
                }
                GlassDropdownMenu(options, { options = false }) {
                    listOf(
                        SnoozeOption.OneHour to Res.string.desktop_snooze_hour,
                        SnoozeOption.ThreeHours to Res.string.desktop_snooze_three_hours,
                        SnoozeOption.Tomorrow to Res.string.desktop_snooze_tomorrow,
                        SnoozeOption.NextWeek to Res.string.desktop_snooze_next_week,
                    ).forEach { (period, label) ->
                        DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = { snooze(period) })
                    }
                }
            }
        }
    }
}

@Composable
internal fun TaskSettings.reasoningLabel(): String? = when (reasoning) {
    "off" -> stringResource(Res.string.task_think_off)
    "minimal" -> stringResource(Res.string.task_think_minimal)
    "low" -> stringResource(Res.string.task_think_low)
    "medium" -> stringResource(Res.string.task_think_medium)
    "high" -> stringResource(Res.string.task_think_high)
    "xhigh" -> stringResource(Res.string.task_think_xhigh)
    else -> null
}

@Composable
private fun TaskConfiguration(config: TaskSettings, timezone: String?) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider(color = Palette.Hairline)
        Text(stringResource(Res.string.task_settings), style = MaterialTheme.typography.titleMedium, color = Palette.TextPrimary)
        if (config.type == "script") {
            SettingLine(Res.string.task_type, stringResource(Res.string.task_script))
        } else {
            SettingLine(Res.string.model_picker_title, config.model)
            SettingLine(Res.string.reasoning_title, config.reasoningLabel())
            SettingLine(
                Res.string.task_profile,
                config.profile?.let {
                    if (config.inherited) stringResource(Res.string.task_default_profile, it) else it
                },
            )
            SettingLine(Res.string.task_provider, config.provider)
            SettingLine(Res.string.task_type, stringResource(if (config.type == "gated") Res.string.task_gated else Res.string.task_agent))
            SettingLine(Res.string.task_calls, config.maxCalls?.toString())
        }
        SettingLine(
            Res.string.task_timeout,
            config.timeoutMs?.let {
                when {
                    it % 60000 == 0 -> "${it / 60000} min"
                    it % 1000 == 0 -> "${it / 1000} s"
                    else -> "$it ms"
                }
            },
        )
        SettingLine(Res.string.task_zone, timezone)
        HorizontalDivider(color = Palette.Hairline)
    }
}

@Composable
private fun SettingLine(label: StringResource, value: String?) {
    if (value.isNullOrBlank()) return
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(label), Modifier.weight(0.42f), style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
        Text(value, Modifier.weight(0.58f), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End, color = Palette.TextPrimary)
    }
}
