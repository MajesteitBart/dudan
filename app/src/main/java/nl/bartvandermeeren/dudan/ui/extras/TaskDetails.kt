package nl.bartvandermeeren.dudan.ui.extras

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.text.style.TextAlign
import nl.bartvandermeeren.dudan.data.TaskSettings
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.voice.SpeechText
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.chat.HistoryMapper
import nl.bartvandermeeren.dudan.chat.UiMessage
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.JobInfo
import nl.bartvandermeeren.dudan.data.ScheduleText
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.components.GlassDialog
import nl.bartvandermeeren.dudan.ui.components.GlassSheet
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette

/** Shared chats can contain several tasks with identical names. Only dedicated chats supply a fallback id. */
internal fun taskResults(messages: List<UiMessage>, jobId: String?, chatJobId: String?, selected: String?): List<UiMessage> =
    messages.asReversed().filter { message ->
        val label = message.scheduled ?: return@filter false
        if (jobId == null) message.id == selected else (label.jobId ?: chatJobId) == jobId
    }

/** Identify the exact task even in shared chats. Scheduler instructions belong to the job, not the draft. */
internal fun taskEditDraft(
    id: String, name: String?, schedule: String?, timezone: String?, status: String?, model: String?,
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
    // The composer scrolls to the caret on narrow phones. Keep the task name beside it.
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
    val locale = LocalConfiguration.current.locales[0]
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

    // Use the same transcript and message ids as the chat. A missing prompt never blocks the results.
    var page by remember(api, chatId) { mutableStateOf<List<UiMessage>?>(null) }
    var historyFailed by remember(api, chatId) { mutableStateOf(false) }
    var historyAttempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(api, chatId, historyAttempt) {
        if (chatId == null || transcript != null) return@LaunchedEffect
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
    val messages = transcript ?: page
    val results = remember(messages, jobId, chatJobId, selected) {
        taskResults(messages.orEmpty(), jobId, chatJobId, selected)
    }

    val config = configuration ?: info?.settings
    val name = info?.displayName ?: title
    val schedule = info?.let { text.summary(it, zone, today) }
    val status = info?.let { stringResource(if (it.paused || !it.enabled) R.string.task_paused else R.string.task_active) }
    val draft = jobId?.takeIf { it.isNotBlank() }?.let { id ->
        // One-off times in the UI use the phone's clock. Pair the draft time with the task's own zone.
        val taskSchedule = info?.let { text.summary(it, it.zoneId ?: zone, today) }
        val template = stringResource(R.string.task_edit_draft)
        taskEditDraft(id, name, taskSchedule, info?.timezone, status, config?.model) { template.format(locale, it) }
    }
    var confirmDiscard by remember(jobId) { mutableStateOf(false) }
    fun startEdit() {
        confirmDiscard = false
        if (draft != null && vm.startTaskEdit(draft)) onDismiss()
    }

    val body: @Composable () -> Unit = {
        if (confirmDiscard) {
            GlassDialog(
                onDismissRequest = { confirmDiscard = false },
                title = { Text(stringResource(R.string.task_edit_chat)) },
                text = { Text(stringResource(R.string.task_edit_replace)) },
                confirmButton = {
                    TextButton(onClick = ::startEdit) { Text(stringResource(R.string.job_discard), color = Palette.Danger) }
                },
                dismissButton = {
                    TextButton(onClick = { confirmDiscard = false }) { Text(stringResource(R.string.cancel)) }
                },
            )
        }
        LazyColumn(
            Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(name ?: stringResource(R.string.session_scheduled_task),
                        Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleLarge, color = Palette.TextPrimary)
                    if (draft != null) PlainIconButton(
                        Icons.Outlined.Edit, stringResource(R.string.task_edit_chat),
                        iconSize = 22.dp, tint = LocalAccent.current.soft,
                        onClick = { if (vm.wouldLoseDraft()) confirmDiscard = true else startEdit() },
                    )
                }
                if (status != null) Text(listOfNotNull(status, schedule).joinToString(" · "), color = Palette.TextSecondary)
                if (paired) Text(stringResource(if (draft == null) R.string.task_readonly else R.string.task_edit_hint),
                    style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
            }
            if (inlineActions != null) item { inlineActions() }
            config?.let { current ->
                item { TaskConfiguration(current, info?.timezone) }
            }
            if (config?.type != "script" || !prompt.isNullOrBlank()) item {
                Text(stringResource(R.string.job_prompt), Modifier.padding(bottom = 12.dp),
                    style = MaterialTheme.typography.titleMedium, color = Palette.TextPrimary)
                when {
                    loading -> CircularProgressIndicator()
                    failed -> BrowseFailure { attempt++ }
                    jobId == null -> Text(stringResource(R.string.task_missing_id), color = Palette.TextSecondary)
                    prompt.isNullOrBlank() -> Text(stringResource(R.string.task_prompt_unavailable), color = Palette.TextSecondary)
                    else -> SelectionContainer { Text(prompt.orEmpty(), color = Palette.TextPrimary) }
                }
            }
            item {
                HorizontalDivider(color = Palette.Hairline)
                Text(stringResource(R.string.task_recent_results), Modifier.padding(top = 16.dp),
                    style = MaterialTheme.typography.titleMedium, color = Palette.TextPrimary)
                if (chatId != null && transcript == null) {
                    TextButton(onClick = {
                        onDismiss()
                        vm.openSession(chatId)
                    }) { Text(stringResource(R.string.task_open_chat)) }
                }
            }
            when {
                historyFailed -> item { BrowseFailure { historyAttempt++ } }
                chatId != null && messages == null -> item { CircularProgressIndicator() }
                chatId == null || results.isEmpty() -> item { Text(stringResource(R.string.task_empty_history), color = Palette.TextSecondary) }
                else -> items(results, key = { it.id }) { result ->
                    val label = stringResource(R.string.task_open_message)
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
    }
    if (inlineActions != null) body() else GlassSheet(onDismiss) { body() }
}

@Composable
internal fun TaskSettings.reasoningLabel(): String? = when (reasoning) {
    "off" -> stringResource(R.string.task_think_off)
    "minimal" -> stringResource(R.string.task_think_minimal)
    "low" -> stringResource(R.string.task_think_low)
    "medium" -> stringResource(R.string.task_think_medium)
    "high" -> stringResource(R.string.task_think_high)
    "xhigh" -> stringResource(R.string.task_think_xhigh)
    else -> null
}

@Composable
private fun TaskConfiguration(config: TaskSettings, timezone: String?) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider(color = Palette.Hairline)
        Text(stringResource(R.string.task_settings), style = MaterialTheme.typography.titleMedium, color = Palette.TextPrimary)
        if (config.type == "script") {
            SettingLine(R.string.task_type, stringResource(R.string.task_script))
        } else {
            SettingLine(R.string.model_picker_title, config.model)
            SettingLine(R.string.reasoning_title, config.reasoningLabel())
            SettingLine(R.string.task_profile, config.profile?.let {
                if (config.inherited) stringResource(R.string.task_default_profile, it) else it
            })
            SettingLine(R.string.task_provider, config.provider)
            SettingLine(R.string.task_type, stringResource(if (config.type == "gated") R.string.task_gated else R.string.task_agent))
            SettingLine(R.string.task_calls, config.maxCalls?.toString())
        }
        SettingLine(R.string.task_timeout, config.timeoutMs?.let {
            when {
                it % 60000 == 0 -> "${it / 60000} min"
                it % 1000 == 0 -> "${it / 1000} s"
                else -> "$it ms"
            }
        })
        SettingLine(R.string.task_zone, timezone)
        HorizontalDivider(color = Palette.Hairline)
    }
}

@Composable
private fun SettingLine(label: Int, value: String?) {
    if (value.isNullOrBlank()) return
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(label), Modifier.weight(0.42f), style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
        Text(value, Modifier.weight(0.58f), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End, color = Palette.TextPrimary)
    }
}
