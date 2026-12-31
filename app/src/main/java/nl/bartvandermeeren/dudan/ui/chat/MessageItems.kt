package nl.bartvandermeeren.dudan.ui.chat

import nl.bartvandermeeren.dudan.ui.animateHeight
import nl.bartvandermeeren.dudan.ui.components.threadText
import nl.bartvandermeeren.dudan.ui.paneEnd
import nl.bartvandermeeren.dudan.ui.components.LocalThreadTitles
import android.content.Intent
import android.view.accessibility.AccessibilityManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Reply
import nl.bartvandermeeren.dudan.ui.components.DudanIcons
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.AddTask
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.DropdownMenuItem
import nl.bartvandermeeren.dudan.ui.components.GlassDropdownMenu
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role as SemanticRole
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.delay
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.chat.BackgroundStatus
import nl.bartvandermeeren.dudan.chat.ImageRef
import nl.bartvandermeeren.dudan.chat.MessageState
import nl.bartvandermeeren.dudan.chat.ScheduledLabel
import nl.bartvandermeeren.dudan.chat.Step
import nl.bartvandermeeren.dudan.chat.StepKind
import nl.bartvandermeeren.dudan.chat.UiMessage
import nl.bartvandermeeren.dudan.data.ApprovalRequest
import nl.bartvandermeeren.dudan.data.ScheduleText
import nl.bartvandermeeren.dudan.openui.OpenUiText
import nl.bartvandermeeren.dudan.ui.components.DudanMark
import nl.bartvandermeeren.dudan.ui.components.FileBadge
import nl.bartvandermeeren.dudan.ui.components.Markdown
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.components.copyToClipboard
import nl.bartvandermeeren.dudan.ui.components.highlightSkillTags
import nl.bartvandermeeren.dudan.ui.components.outlined
import nl.bartvandermeeren.dudan.ui.components.pane
import nl.bartvandermeeren.dudan.ui.components.rememberImageBitmap
import nl.bartvandermeeren.dudan.ui.openui.LocalCardMessage
import nl.bartvandermeeren.dudan.ui.openui.LocalFormReply
import nl.bartvandermeeren.dudan.ui.openui.LocalStreaming
import nl.bartvandermeeren.dudan.ui.theme.GoogleSansCode
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.LocalDark
import nl.bartvandermeeren.dudan.ui.theme.LocalHarness
import nl.bartvandermeeren.dudan.ui.theme.Palette
import nl.bartvandermeeren.dudan.voice.SpeechText

private val UserBubbleShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomEnd = 6.dp, bottomStart = 20.dp)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UserMessageItem(message: UiMessage, modifier: Modifier = Modifier, skillSlugs: Set<String> = emptySet(),
                    sourceId: String = message.id,
                    onPhoto: ((ImageRef) -> Unit)? = null,
                    onVideo: ((nl.bartvandermeeren.dudan.data.FileRef) -> Unit)? = null) {
    Column(
        modifier
            .fillMaxWidth()
            .padding(start = 56.dp, end = 24.dp),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (message.images.isNotEmpty()) {
            FlowRow(
                Modifier.paneEnd(ChatColumnWidth),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                message.images.forEachIndexed { index, image ->
                    MessageImage(image, index, message.images.size, onPhoto)
                }
            }
        }
        message.files.forEach { file ->
            FileBadge(file, if (onVideo != null && file.mime.startsWith("video/"))
                Modifier.paneEnd(ChatColumnWidth).clickable(onClickLabel = stringResource(R.string.media_play)) { onVideo(file) } else Modifier.paneEnd(ChatColumnWidth))
        }
        if (message.text.isNotBlank()) {
            var expanded by rememberSaveable(message.id) { mutableStateOf(false) }
            val long = message.text.length > 420 || message.text.count { it == '\n' } > 6
            val accent = LocalAccent.current
            val link = accent.soft
            val titles = LocalThreadTitles.current
            val citation = remember(message.text, message.quote, message.quoteHidden) {
                if (message.quote == null && !message.quoteHidden) LegacyCitation.parse(message.text) else null
            }
            val body = citation?.reply ?: message.text
            val styled = remember(body, skillSlugs, link, titles) {
                highlightSkillTags(threadText(body, link, titles), skillSlugs, link)
            }
            val bubble = if (LocalDark.current) accent.color.copy(alpha = 0.37f) else accent.soft.copy(alpha = 0.12f)
            Column(Modifier.paneEnd(ChatColumnWidth).pane(UserBubbleShape, bubble)) {
                if (citation != null) SelectionContainer {
                    // Cite captured the visible selection, including literal code and any filename.
                    Text(
                        threadText(citation.excerpt, link, titles),
                        style = MaterialTheme.typography.bodyMedium, color = Palette.TextPrimary,
                        maxLines = if (long && !expanded) 4 else Int.MAX_VALUE,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp)
                            .drawBehind { drawLine(link, Offset.Zero, Offset(0f, size.height), 4.dp.toPx()) }
                            .padding(start = 10.dp),
                    )
                }
                Box(Modifier.animateHeight()) {
                    QuoteSelection(sourceId, if (citation == null) styled.text else message.text,
                        markdown = false, sourceRow = sourceId == message.id) {
                        Text(
                            styled,
                            style = MaterialTheme.typography.bodyLarge,
                            color = Palette.TextPrimary,
                            maxLines = if (long && !expanded) 6 else Int.MAX_VALUE,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(
                                start = 16.dp, end = if (long) 52.dp else 16.dp, top = 11.dp, bottom = 11.dp,
                            ),
                        )
                    }
                    if (long) {
                        Box(
                            Modifier
                                .align(Alignment.BottomEnd)
                                .size(48.dp)
                                .clip(CircleShape)
                                .clickable { expanded = !expanded }
                                .padding(7.dp)
                                .pane(CircleShape, Palette.Card),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                                contentDescription = stringResource(if (expanded) R.string.action_collapse else R.string.action_expand),
                                tint = Palette.Icon,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MessageImage(ref: ImageRef, index: Int, count: Int, onPhoto: ((ImageRef) -> Unit)?) {
    val image by rememberImageBitmap(ref.source, maxDimension = 720)
    Box(
        Modifier
            .size(if (count == 1) 168.dp else 110.dp)
            .pane(RoundedCornerShape(18.dp), Palette.Card)
            .then(if (onPhoto == null) Modifier else Modifier.clickable(onClickLabel = stringResource(R.string.media_view)) { onPhoto(ref) }),
    ) {
        image?.let { Image(it, contentDescription = stringResource(R.string.chat_image_label, index + 1, count), contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
    }
}

/**
 * An answer: the work panel, approval, text and status. [attachments] draws the files returned with it
 * below the text. The side-key overlay leaves it empty, since Save file needs an activity for the
 * document picker. A scheduled task's result gets a label above it; [chatTitle] is the open chat's
 * title, which the label doesn't repeat. [canRetry] offers Retry on a failed or stopped answer; see
 * [nl.bartvandermeeren.dudan.chat.Conversation.retryId]. Tapping the answer shows or hides what to do with it.
 */
@Composable
fun AssistantMessageItem(
    message: UiMessage,
    canRetry: Boolean,
    speaking: Boolean,
    onSpeak: () -> Unit,
    onRetry: () -> Unit,
    onApproval: (String) -> Unit,
    modifier: Modifier = Modifier,
    replyTime: Long? = null,
    chatTitle: String? = null,
    onTask: (() -> Unit)? = null,
    formReply: String? = null,
    onPersonalTask: ((String) -> Unit)? = null,
    attachments: @Composable () -> Unit = {},
) {
    val finished = message.state == MessageState.Done && message.text.isNotBlank()
    var tapped by rememberSaveable(message.id) { mutableStateOf(false) }
    // Only a tap moves the list. Scrolling back to an answer that is still open must not.
    var reveal by remember { mutableStateOf(false) }
    // TalkBack has no plain tap to offer here, so it finds the actions in place.
    val exploring = touchExploration()
    Column(
        modifier
            .fillMaxWidth()
            // Links, buttons and text selection inside the answer take their own touches first.
            .pointerInput(finished) { if (finished) detectTapGestures { tapped = !tapped; reveal = tapped } }
            .padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        message.scheduled?.let { ScheduledLabelRow(it, chatTitle, onTask) }
        val hasWork = message.steps.isNotEmpty() || message.reasoning.isNotBlank()
        if (message.isStreaming && message.approval == null && message.text.isEmpty() && !hasWork) {
            WorkingRow(
                label = stringResource(
                    when {
                        message.stopping -> R.string.status_stopping
                        message.reconnecting -> R.string.status_reconnecting
                        else -> R.string.status_thinking
                    }, LocalHarness.current.name,
                ),
            )
        }
        if (hasWork) WorkPanel(message)
        if (message.isStreaming && message.reconnecting && (hasWork || message.text.isNotBlank() || message.approval != null)) {
            Text(stringResource(R.string.status_reconnecting, LocalHarness.current.name), style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
        }
        message.approval?.let { ApprovalCard(it, onApproval) }
        if (message.text.isNotBlank()) {
            CompositionLocalProvider(LocalStreaming provides message.isStreaming, LocalFormReply provides formReply, LocalCardMessage provides message.id) {
                QuoteSelection(message.id, message.text) { Markdown(message.text) }
            }
        }
        attachments()
        when (message.state) {
            MessageState.Failed -> ErrorRow(message.error ?: stringResource(R.string.error_generic), onRetry = if (canRetry) onRetry else null)
            MessageState.Cancelled -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Outlined.Stop, contentDescription = null, tint = Palette.TextSecondary, modifier = Modifier.size(18.dp))
                Text(stringResource(R.string.status_stopped), style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
                if (canRetry) {
                    Spacer(Modifier.width(4.dp))
                    Text(
                        stringResource(R.string.action_retry),
                        style = MaterialTheme.typography.labelLarge,
                        color = LocalAccent.current.soft,
                        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onRetry).padding(4.dp),
                    )
                }
            }
            else -> Unit
        }
        if (finished && (tapped || speaking || exploring)) {
            val view = remember { BringIntoViewRequester() }
            val below = with(LocalDensity.current) { 80.dp.toPx() }
            ActionRow(message.text, speaking, onSpeak, onPersonalTask, replyTime, Modifier.bringIntoViewRequester(view))
            // Under the last answer the row would open behind the composer.
            LaunchedEffect(reveal) { if (reveal) { view.bringIntoView(Rect(0f, 0f, 1f, below)); reveal = false } }
        }
    }
}

@Composable
private fun touchExploration(): Boolean {
    val manager = LocalContext.current.getSystemService(AccessibilityManager::class.java)
    var on by remember { mutableStateOf(manager.isTouchExplorationEnabled) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { on = it }
        manager.addTouchExplorationStateChangeListener(listener)
        onDispose { manager.removeTouchExplorationStateChangeListener(listener) }
    }
    return on
}

// A scheduled result already shows its own timestamp in the task link.
internal fun UiMessage.replyTime(): Long? =
    if (scheduled?.atMs != null) null else finishedAtMs ?: startedAtMs

/**
 * "Scheduled task · 07:30" on the phone's clock, with the date when it isn't today. The task's name goes in
 * when the chat has another title, such as the chat a task was scheduled from.
 */
@Composable
private fun ScheduledLabelRow(label: ScheduledLabel, chatTitle: String?, onTask: (() -> Unit)?) {
    val locale = LocalConfiguration.current.locales[0]
    val text = remember(locale) { ScheduleText(locale) }
    val at = remember(label.atMs, text) {
        label.atMs?.let { ms ->
            val zone = ZoneId.systemDefault()
            text.moment(LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), zone), LocalDate.now(zone))
        }
    }
    val title = label.title?.trim()?.takeIf { it.isNotEmpty() && !it.equals(chatTitle?.trim(), ignoreCase = true) }
    val line = when {
        title != null && at != null -> stringResource(R.string.scheduled_result_titled, title, at)
        title != null || at != null -> stringResource(R.string.scheduled_result, title ?: at.orEmpty())
        else -> stringResource(R.string.session_scheduled_task)
    }
    val tint = if (onTask != null) LocalAccent.current.soft else Palette.TextSecondary
    Row(
        if (onTask == null) Modifier else Modifier.heightIn(min = 48.dp)
            .clickable(role = SemanticRole.Button, onClickLabel = stringResource(R.string.task_details), onClick = onTask),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(Icons.Outlined.Schedule, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
        Text(line, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge, color = tint, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (onTask != null) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = tint, modifier = Modifier.size(18.dp))
    }
}

/**
 * A result a subagent delivered after the agent's turn ended. It reads as a notice from background
 * work, not as something the user said. While the agent hasn't looked at it, the last one offers to
 * have it review the results and finish; nothing continues until the user asks. [onReview] is null
 * when this isn't the result waiting for review.
 */
@Composable
fun BackgroundResultItem(
    message: UiMessage,
    assistantName: String,
    reviewing: Boolean,
    reviewError: String?,
    onReview: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val result = message.background ?: return
    var expanded by rememberSaveable(message.id) { mutableStateOf(false) }
    val (icon, tint) = when {
        result.status == BackgroundStatus.Completed -> Icons.Outlined.AccountTree to Palette.TextSecondary
        result.status == BackgroundStatus.Failed && !result.interim -> Icons.Outlined.ErrorOutline to Palette.Danger
        else -> Icons.Outlined.ErrorOutline to Palette.SparkAmber
    }
    val taskCount = result.taskCount
    val title = when {
        result.interim -> stringResource(R.string.background_task_failed)
        result.status == BackgroundStatus.Completed -> stringResource(R.string.background_done)
        result.status == BackgroundStatus.PartlyFailed && taskCount != null ->
            stringResource(R.string.background_partly_failed, result.failedCount, taskCount)
        else -> stringResource(R.string.background_failed)
    }
    Column(modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
        Box(Modifier.fillMaxWidth().pane(RoundedCornerShape(20.dp), Palette.Code, outline = Palette.Hairline)) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
                    Text(title, style = MaterialTheme.typography.titleSmall, color = Palette.TextPrimary, modifier = Modifier.weight(1f))
                }
                if (result.interim) {
                    Text(stringResource(R.string.background_task_failed_detail), style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
                }
                if (message.text.isNotBlank()) {
                    var longer by remember(message.id) { mutableStateOf(false) }
                    Box(Modifier.animateHeight()) {
                        if (expanded) {
                            QuoteSelection(message.id, message.text) { Markdown(message.text, style = MaterialTheme.typography.bodyMedium) }
                        } else {
                            val preview = remember(message.text) { SpeechText.fromMarkdown(message.text).trim() }
                            Text(
                                preview,
                                style = MaterialTheme.typography.bodyMedium,
                                color = Palette.TextSecondary,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                                onTextLayout = { longer = longer || it.hasVisualOverflow || preview != message.text.trim() },
                            )
                        }
                    }
                    if (longer) {
                        Text(
                            stringResource(if (expanded) R.string.background_hide else R.string.background_show),
                            style = MaterialTheme.typography.labelLarge,
                            color = LocalAccent.current.soft,
                            modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { expanded = !expanded }.padding(vertical = 4.dp),
                        )
                    }
                }
                if (onReview != null) {
                    Text(stringResource(R.string.background_waiting, assistantName), style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
                    val accent = LocalAccent.current
                    Box(Modifier.pane(CircleShape, accent.color).clickable(enabled = !reviewing, onClick = onReview)) {
                        Row(
                            Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (reviewing) CircularProgressIndicator(strokeWidth = 2.dp, color = accent.on, modifier = Modifier.size(14.dp))
                            Text(stringResource(R.string.background_review), style = MaterialTheme.typography.labelLarge, color = accent.on)
                        }
                    }
                    reviewError?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Palette.Danger) }
                }
            }
        }
    }
}

@Composable
fun WorkingRow(label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        DudanMark(size = 22.dp, working = true)
        ShimmerText(label)
    }
}

@Composable
private fun ShimmerText(text: String) {
    var tick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(500)
            tick++
        }
    }
    val dots = ".".repeat((tick % 3 + 1).toInt())
    Text("$text$dots", style = MaterialTheme.typography.bodyLarge, color = Palette.TextSecondary)
}

/** beautifului.dev's "Thought for 4 seconds ⌄": a quiet line that expands into the agent's steps as tool chips. */
@Composable
private fun WorkPanel(message: UiMessage) {
    var expanded by rememberSaveable(message.id) { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    if (message.isStreaming && message.approval == null) {
        LaunchedEffect(message.id) {
            while (true) {
                now = System.currentTimeMillis()
                delay(1000)
            }
        }
    }
    val running = message.steps.lastOrNull { it.running }
    val title = when {
        message.isStreaming && message.stopping -> stringResource(R.string.status_stopping)
        message.approval != null -> stringResource(R.string.approval_waiting)
        message.isStreaming && running != null -> stringResource(R.string.work_running_tool, prettyToolName(running.title))
        message.isStreaming -> stringResource(R.string.work_running)
        else -> {
            val ms = message.workedMs
            if (ms != null && ms > 0) stringResource(R.string.work_done_duration, formatDuration(ms)) else stringResource(R.string.work_done)
        }
    }
    val elapsed = message.workingTime(now)?.let(::formatDuration)
    Column(
        Modifier
            .fillMaxWidth()
            .animateHeight(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier
                .clip(RoundedCornerShape(12.dp))
                .clickable { expanded = !expanded }
                .padding(start = 2.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (message.approval != null) {
                Icon(Icons.Outlined.Shield, null, tint = Palette.SparkAmber, modifier = Modifier.size(20.dp))
            } else if (message.isStreaming) {
                DudanMark(size = 20.dp, working = true)
            } else {
                DudanMark(size = 18.dp)
            }
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = Palette.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (message.isStreaming && message.approval == null && elapsed != null) {
                Text(elapsed, style = MaterialTheme.typography.bodyMedium, color = Palette.TextTertiary)
            }
            Icon(
                Icons.Rounded.KeyboardArrowDown,
                contentDescription = stringResource(if (expanded) R.string.action_collapse else R.string.action_expand),
                tint = Palette.TextSecondary,
                modifier = Modifier.size(22.dp).rotate(if (expanded) 180f else 0f),
            )
        }
        AnimatedVisibility(expanded, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 4.dp, top = 2.dp, bottom = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (message.reasoning.isNotBlank()) {
                    StepRow(
                        icon = { Icon(Icons.Outlined.Psychology, null, tint = Palette.TextSecondary, modifier = Modifier.size(18.dp)) },
                        title = stringResource(R.string.work_thoughts),
                        detail = message.reasoning.trim(),
                        monospace = false,
                        detailLines = 12,
                    )
                }
                message.steps.forEach { StepItem(it) }
            }
        }
    }
}

@Composable
private fun StepItem(step: Step) {
    val icon: @Composable () -> Unit = {
        when {
            step.running -> CircularProgressIndicator(strokeWidth = 2.dp, color = LocalAccent.current.soft, modifier = Modifier.size(16.dp))
            step.failed -> Icon(Icons.Outlined.ErrorOutline, null, tint = Palette.Danger, modifier = Modifier.size(18.dp))
            step.kind == StepKind.Commentary -> Icon(Icons.Outlined.ChatBubbleOutline, null, tint = Palette.TextSecondary, modifier = Modifier.size(17.dp))
            step.kind == StepKind.Subagent -> Icon(Icons.Outlined.AccountTree, null, tint = Palette.TextSecondary, modifier = Modifier.size(17.dp))
            else -> Icon(Icons.Rounded.Build, null, tint = Palette.TextSecondary, modifier = Modifier.size(16.dp))
        }
    }
    when (step.kind) {
        StepKind.Commentary -> StepRow(icon, step.title, null, monospace = false, detailLines = 0, titleLines = 8)
        StepKind.Subagent -> StepRow(icon, stringResource(R.string.work_subagent), step.result ?: step.title, monospace = false, detailLines = 4)
        StepKind.Tool -> {
            val duration = step.durationSec?.takeIf { it >= 0.1 }?.let { " · " + formatStepDuration(it) }.orEmpty()
            StepRow(icon, prettyToolName(step.title) + duration, step.detail ?: step.result, monospace = true, detailLines = 3)
        }
    }
}

/**
 * One step as a beautifului.dev tool chip: icon, a bold label and, for tools, the call itself in a
 * monospace pill on the same line. Prose details (thoughts, a subagent's result) go underneath.
 */
@Composable
private fun StepRow(
    icon: @Composable () -> Unit,
    title: String,
    detail: String?,
    monospace: Boolean,
    detailLines: Int,
    titleLines: Int = 2,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.padding(top = 2.dp).size(20.dp), contentAlignment = Alignment.Center) { icon() }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = Palette.TextPrimary,
                    maxLines = titleLines,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (monospace && !detail.isNullOrBlank()) {
                    Text(
                        detail.lineSequence().first(),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = GoogleSansCode, fontSize = 12.5.sp),
                        color = Palette.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .pane(RoundedCornerShape(8.dp), Palette.InlineCode, outline = Palette.Hairline)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
            if (!monospace && !detail.isNullOrBlank() && detailLines > 0) {
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.TextSecondary,
                    maxLines = detailLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ApprovalCard(request: ApprovalRequest, onChoice: (String) -> Unit) {
    val shape = RoundedCornerShape(24.dp)
    Box(Modifier.fillMaxWidth().pane(shape, Palette.ChromeSolid)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Outlined.Shield, contentDescription = null, tint = Palette.SparkAmber, modifier = Modifier.size(22.dp))
                Text(stringResource(R.string.approval_title), style = MaterialTheme.typography.titleMedium, color = Palette.TextPrimary)
            }
            request.description?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
            }
            request.command?.takeIf { it.isNotBlank() }?.let {
                Box(Modifier.fillMaxWidth().pane(RoundedCornerShape(12.dp), Palette.InlineCode, outline = Palette.Hairline)) {
                    Text(
                        it,
                        fontFamily = GoogleSansCode,
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        color = Palette.TextPrimary,
                        modifier = Modifier.padding(14.dp),
                    )
                }
            }
            Text(stringResource(R.string.approval_scope), style = MaterialTheme.typography.bodyMedium, color = Palette.TextPrimary)
            var confirmAlways by remember(request) { mutableStateOf(false) }
            if (confirmAlways) {
                AlertDialog(
                    onDismissRequest = { confirmAlways = false },
                    title = { Text(stringResource(R.string.approval_always_confirm)) },
                    text = { Text(request.command ?: request.description.orEmpty()) },
                    confirmButton = {
                        TextButton(onClick = { confirmAlways = false; onChoice("always") }) { Text(approvalLabel("always")) }
                    },
                    dismissButton = { TextButton(onClick = { confirmAlways = false }) { Text(stringResource(R.string.cancel)) } },
                )
            }
            val primary = request.choices.firstOrNull { it != "deny" }
            val accent = LocalAccent.current
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                request.choices.forEach { choice ->
                    val pending = request.pendingChoice == choice
                    val isPrimary = choice == primary
                    Box(
                        Modifier
                            .then(if (isPrimary) Modifier.pane(CircleShape, accent.color) else Modifier.outlined(CircleShape))
                            .clickable(enabled = request.pendingChoice == null) {
                                if (choice == "always") confirmAlways = true else onChoice(choice)
                            }.heightIn(min = 48.dp), contentAlignment = Alignment.Center,
                    ) {
                        Row(
                            Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val ink = if (isPrimary) accent.on else Palette.TextPrimary
                            if (pending) CircularProgressIndicator(strokeWidth = 2.dp, color = ink, modifier = Modifier.size(14.dp))
                            Text(approvalLabel(choice), style = MaterialTheme.typography.labelLarge, color = ink)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun approvalLabel(choice: String) = when (choice) {
    "once" -> stringResource(R.string.approval_once)
    "session" -> stringResource(R.string.approval_session)
    "always" -> stringResource(R.string.approval_always)
    "deny" -> stringResource(R.string.approval_deny)
    else -> choice
}

@Composable
private fun ErrorRow(message: String, onRetry: (() -> Unit)?) {
    Box(Modifier.fillMaxWidth().pane(RoundedCornerShape(18.dp), Palette.DangerPane, outline = Palette.Danger.copy(alpha = 0.3f))) {
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(Icons.Outlined.ErrorOutline, contentDescription = null, tint = Palette.Danger, modifier = Modifier.size(20.dp))
            Text(message, style = MaterialTheme.typography.bodyMedium, color = Palette.TextPrimary, modifier = Modifier.weight(1f))
            if (onRetry != null) {
                PlainIconButton(Icons.Rounded.Refresh, stringResource(R.string.action_retry), onClick = onRetry, size = 48.dp, iconSize = 22.dp)
            }
        }
    }
}

@Composable
private fun ActionRow(
    reply: String, speaking: Boolean, onSpeak: () -> Unit, onPersonalTask: ((String) -> Unit)?, replyTime: Long?,
    modifier: Modifier,
) {
    val tint = Palette.TextTertiary.copy(alpha = .82f)
    val iconSize = 17.dp
    val context = LocalContext.current
    // OpenUI blocks are copied and shared as the markdown they stand for.
    val text = remember(reply) { OpenUiText.expand(reply) }
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier.fillMaxWidth().height(48.dp)) {
        PlainIconButton(
            if (copied) Icons.Rounded.Check else Icons.Outlined.ContentCopy,
            stringResource(R.string.action_copy),
            onClick = { copyToClipboard(context, text); copied = true },
            iconSize = iconSize, tint = tint,
        )
        PlainIconButton(
            Icons.Outlined.Share,
            stringResource(R.string.action_share),
            onClick = {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                context.startActivity(Intent.createChooser(send, null))
            },
            iconSize = iconSize, tint = tint,
        )
        val replies = LocalMessageReplies.current
        val makeTask = { onPersonalTask?.invoke(SpeechText.fromMarkdown(reply.take(2000)).ifBlank { text }) }
        if (replies != null) {
            PlainIconButton(DudanIcons.NewChat, stringResource(R.string.message_reply_new),
                onClick = { replies.whole(true) }, iconSize = iconSize, tint = tint)
            var showMenu by remember { mutableStateOf(false) }
            Box {
                PlainIconButton(Icons.Rounded.MoreVert, stringResource(R.string.action_more),
                    onClick = { showMenu = true }, iconSize = iconSize, tint = tint)
                GlassDropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.message_reply_action)) },
                        leadingIcon = { Icon(Icons.AutoMirrored.Outlined.Reply, null) },
                        onClick = { showMenu = false; replies.whole(false) },
                    )
                    if (onPersonalTask != null) DropdownMenuItem(
                        text = { Text(stringResource(R.string.message_reply_todoist)) },
                        leadingIcon = { Icon(Icons.Outlined.AddTask, null) },
                        onClick = { showMenu = false; makeTask() },
                    )
                }
            }
        } else if (onPersonalTask != null) {
            PlainIconButton(Icons.Outlined.AddTask, stringResource(R.string.today_from_reply),
                onClick = { makeTask() }, iconSize = iconSize, tint = tint)
        }
        if (replyTime == null) {
            Spacer(Modifier.weight(1f))
        } else {
            val locale = LocalConfiguration.current.locales[0]
            val clock = remember(context, locale, replyTime) {
                android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(replyTime))
            }
            Text(clock, modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.End,
                style = MaterialTheme.typography.labelSmall, color = Palette.TextTertiary, maxLines = 1)
        }
        PlainIconButton(
            if (speaking) Icons.Outlined.Stop else Icons.AutoMirrored.Outlined.VolumeUp,
            stringResource(if (speaking) R.string.action_stop_reading else R.string.action_read_aloud),
            onClick = onSpeak,
            iconSize = iconSize,
            tint = if (speaking) LocalAccent.current.soft else tint,
        )
    }
}

fun prettyToolName(raw: String): String {
    val cleaned = raw.substringAfterLast("__").replace('_', ' ').replace('-', ' ').trim()
    return cleaned.replaceFirstChar { it.uppercase() }
}

/** Tool steps are often sub-second, so show one decimal below ten seconds. */
fun formatStepDuration(seconds: Double): String =
    if (seconds < 10) String.format(java.util.Locale.ROOT, "%.1fs", seconds) else formatDuration((seconds * 1000).toLong())

fun formatDuration(ms: Long): String {
    val totalSeconds = (ms / 1000).coerceAtLeast(0)
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return when {
        minutes >= 60 -> "${minutes / 60}h ${minutes % 60}m"
        minutes > 0 -> "${minutes}m ${seconds}s"
        else -> "${seconds}s"
    }
}
