package nl.bartvandermeeren.dudan.ui.chat

import android.os.Build
import android.text.format.DateFormat
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Pending
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Snooze
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.ZonedDateTime
import java.util.Date
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.chat.SessionsState
import nl.bartvandermeeren.dudan.data.InboxGroup
import nl.bartvandermeeren.dudan.data.InboxPlacement
import nl.bartvandermeeren.dudan.data.InboxRow
import nl.bartvandermeeren.dudan.chat.ChatSection
import nl.bartvandermeeren.dudan.chat.chatSections
import nl.bartvandermeeren.dudan.data.SessionSummary
import nl.bartvandermeeren.dudan.data.SnoozeFor
import nl.bartvandermeeren.dudan.data.WorkState
import nl.bartvandermeeren.dudan.data.inboxRows
import nl.bartvandermeeren.dudan.ui.Destination
import nl.bartvandermeeren.dudan.ui.DestinationBar
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.GroupSheet
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.components.DudanMark
import nl.bartvandermeeren.dudan.ui.components.DudanSwitch
import nl.bartvandermeeren.dudan.ui.components.GlassDialog
import nl.bartvandermeeren.dudan.ui.components.GlassDropdownMenu
import nl.bartvandermeeren.dudan.ui.components.GlassSheet
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.components.RefreshList
import nl.bartvandermeeren.dudan.ui.components.SheetChoice
import nl.bartvandermeeren.dudan.ui.extras.ChatMarkMenu
import nl.bartvandermeeren.dudan.ui.extras.MarkIcons
import nl.bartvandermeeren.dudan.ui.theme.Accent
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.LocalHarness
import nl.bartvandermeeren.dudan.ui.theme.Palette

@Composable
fun Sidebar(
    docked: Boolean,
    showBar: Boolean,
    vm: MainViewModel,
    onActivity: () -> Unit,
    sessions: SessionsState,
    currentSessionId: String,
    onChats: () -> Unit,
    onSearch: () -> Unit,
    navigate: (Screen) -> Unit,
    onOpenSession: (String) -> Unit,
    onRename: (String, String) -> Unit,
    onDelete: (String) -> Unit,
    onTogglePin: (SessionSummary) -> Unit,
    modifier: Modifier = Modifier,
    onNewChat: () -> Unit,
) {
    val work by vm.work.collectAsStateWithLifecycle()
    val marks = vm.marks
    val rows = remember(sessions.items, marks, work) { inboxRows(sessions.items, marks, work) }
    val main = remember(rows) { rows.values.flatten().firstOrNull { it.session?.mainChat == true } }
    val groups = remember(rows) { rows.mapValues { (_, entries) -> entries.filterNot { it.session?.mainChat == true } } }
    val account = vm.inboxKey
    key(account) {
        val grouped = vm.settings.collectAsStateWithLifecycle().value?.groupChats == true
        // The inbox starts with its sections open, Settled with them closed. These are the ones changed since.
        var toggled by rememberSaveable { mutableStateOf(emptySet<String>()) }
        // Expand below a folder header without replacing the inbox or its scroll position.
        var folder by rememberSaveable { mutableStateOf<InboxGroup?>(null) }
        val inboxList = rememberLazyListState()
        val selected = currentSessionId.takeIf { !docked || vm.screen == Screen.Chat }
        var revealed by remember { mutableStateOf<String?>(null) }
        var showOptions by remember { mutableStateOf(false) }
        val host = remember { SnackbarHostState() }
        var change by remember { mutableStateOf<Move?>(null) }
        val context = LocalContext.current

        LaunchedEffect(groups) {
            groups[InboxGroup.Settled].orEmpty().filter { it.hasNewMessages }.forEach { row ->
                vm.changeMark(row.id, row.title) { mark ->
                    if (mark.placement == row.mark.placement) mark.wakeSettled() else mark
                }
            }
        }

        // Wait for the encrypted write before showing a success message.
        val move = change
        val confirmed = move != null && marks[move.id]?.placement == move.destination
        LaunchedEffect(move, confirmed) {
            if (move == null || !confirmed) return@LaunchedEffect
            val until = move.destination?.wakeAt
            val message = when {
                until != null -> context.getString(R.string.inbox_later_feedback, displayDeadline(context, until))
                move.destination == null -> context.getString(R.string.inbox_restore)
                else -> context.getString(R.string.inbox_settled)
            }
            val result = host.showSnackbar(message, context.getString(R.string.inbox_undo), duration = SnackbarDuration.Long)
            if (result == SnackbarResult.ActionPerformed && account == vm.inboxKey) {
                vm.changeMark(move.id, move.title) { mark ->
                    if (mark.placement == move.destination) mark.copy(placement = move.previous) else mark
                }
            }
            change = null
        }
        fun moveTo(row: InboxRow, placement: InboxPlacement?) {
            revealed = null
            if (account == null || account != vm.inboxKey || row.id in vm.work.value || row.session?.mainChat == true) return
            change = Move(row.id, row.title, row.mark.placement, placement)
            vm.changeMark(row.id, row.title) { mark ->
                // Keep a reply that landed between opening the menu and tapping Settle visible.
                if (mark.placement != row.mark.placement ||
                    placement?.settled == true && mark.unread != null && mark.changed != row.mark.changed
                ) mark else mark.copy(placement = placement)
            }
        }
        fun show(next: InboxGroup?) {
            folder = next
            revealed = null
        }
        LaunchedEffect(folder, groups) {
            if (folder != null && groups[folder].isNullOrEmpty()) show(null)
        }
        LaunchedEffect(vm.showInbox) {
            if (vm.showInbox) show(null)
            vm.showInbox = false
        }

        fun LazyListScope.chatRows(rows: List<InboxRow>, filed: Boolean = false) {
            items(rows, key = { row -> "chat:" + row.id }) { row ->
                SessionItem(vm, row, row.id == selected, revealed == row.id,
                    showSchedule = !filed,
                    onReveal = { revealed = if (it) row.id else null },
                    onSwipeStart = { if (revealed != null && revealed != row.id) revealed = null },
                    onClick = { revealed = null; onOpenSession(row.id) },
                    onMove = { moveTo(row, it) },
                    onRename = { onRename(row.id, it) },
                    onDelete = { onDelete(row.id) },
                    onTogglePin = { row.session?.let(onTogglePin) },
                    modifier = Modifier.animateItem(),
                )
            }
        }
        fun toggle(key: String) {
            toggled = if (key in toggled) toggled - key else toggled + key
            revealed = null
        }
        fun LazyListScope.chats(shown: InboxGroup) {
            val rows = groups[shown].orEmpty()
            if (shown == InboxGroup.Inbox && rows.isEmpty() && !sessions.loading && sessions.error == null) item {
                Text(stringResource(R.string.inbox_empty),
                    Modifier.padding(horizontal = 12.dp, vertical = 16.dp),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
            }
            // Running chats and reminders have an order of their own.
            if (!grouped || shown == InboxGroup.Active || shown == InboxGroup.Snoozed) return chatRows(rows)
            for (section in chatSections(rows, { it.mark.group }) { it.session }) {
                val key = "$shown:${section.key}"
                val open = !section.headed || (key in toggled) == (shown == InboxGroup.Settled)
                if (section.headed) item(key = key) {
                    val title = when (section.kind) {
                        ChatSection.Kind.Project -> section.project.orEmpty()
                        ChatSection.Kind.Other -> stringResource(R.string.inbox_other)
                        ChatSection.Kind.Scheduled -> stringResource(R.string.scheduled_tasks)
                    }
                    SectionHeading(title, section.rows.size, open, section.rows.any { it.mark.unread != null },
                        Modifier.animateItem(),
                        onEdit = section.project?.let { { vm.groupSheet = GroupSheet.Edit(it) } }) { toggle(key) }
                }
                val visible = if (open) section.rows else section.rows.filter { it.id == selected }
                chatRows(visible, filed = true)
            }
        }

        val optionsMenu: @Composable () -> Unit = {
            if (sessions.loading && !sessions.loadedOnce) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Box {
                val description = stringResource(R.string.inbox_options)
                PlainIconButton(Icons.Rounded.MoreVert, description, { showOptions = true }, iconSize = 21.dp,
                    tint = if (vm.screen == Screen.Activity) LocalAccent.current.soft else Palette.Icon)
                GlassDropdownMenu(showOptions, { showOptions = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.group_chats)) },
                        trailingIcon = { DudanSwitch(grouped) },
                        onClick = { showOptions = false; vm.groupChats(!grouped) },
                        modifier = Modifier.semantics { role = Role.Switch; toggleableState = ToggleableState(grouped) },
                    )
                    if (grouped) DropdownMenuItem(
                        text = { Text(stringResource(R.string.group_new)) },
                        leadingIcon = { Icon(Icons.Outlined.CreateNewFolder, null) },
                        onClick = { showOptions = false; vm.groupSheet = GroupSheet.Edit(null) },
                    )
                    HorizontalDivider(color = Palette.Hairline)
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.activity)) },
                        onClick = { showOptions = false; onActivity() },
                    )
                }
            }
        }
        BoxWithConstraints(modifier.fillMaxHeight().background(Palette.Background)) { Column {
            SidebarHeader(docked, onChats = { show(null); onChats() },
                onSearch = onSearch, optionsMenu = optionsMenu)
            if (main != null) {
                SessionItem(vm, main, main.id == currentSessionId && (!docked || vm.screen == Screen.Chat),
                    revealed = false, showSchedule = false, onReveal = {}, onSwipeStart = {},
                    onClick = { revealed = null; onOpenSession(main.id) },
                    onMove = {}, onRename = {}, onDelete = {}, onTogglePin = {},
                    modifier = Modifier.padding(horizontal = 12.dp))
                HorizontalDivider(Modifier.padding(horizontal = 24.dp), color = Palette.Hairline)
            }
            RefreshList(sessions.loading, vm::refreshSessions, Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(), state = inboxList,
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 16.dp),
                ) {
                    // The list holds on to its first row. With this one, a chat with news appears in view.
                    item(key = "top") { Spacer(Modifier.size(1.dp)) }
                    if (sessions.error != null) item {
                        Column(Modifier.padding(horizontal = 10.dp)) {
                            Text(stringResource(R.string.activity_offline), color = Palette.Danger,
                                style = MaterialTheme.typography.bodyMedium)
                            TextButton(onClick = vm::refreshSessions, enabled = !sessions.loading) {
                                Text(stringResource(R.string.action_retry))
                            }
                        }
                    }
                    if (main != null) item(key = "inbox") {
                        Text(stringResource(R.string.inbox_name), Modifier.padding(start = 12.dp, top = 14.dp, bottom = 10.dp)
                            .semantics { heading() }, color = Palette.TextSecondary, style = MaterialTheme.typography.labelLarge)
                    }
                    chats(InboxGroup.Inbox)
                }
                SnackbarHost(host, Modifier.align(Alignment.BottomCenter))
            }
            val compact = this@BoxWithConstraints.maxHeight < 460.dp
            val folders = listOf(InboxGroup.Active, InboxGroup.Snoozed, InboxGroup.Settled).filter {
                compact || it != InboxGroup.Active || groups[it].orEmpty().isNotEmpty()
            }
            val selectedRow = folders.firstNotNullOfOrNull { group -> groups[group]?.find { it.id == selected } }
            // Leave room for the inbox, the action bar and a selected chat under another closed header.
            val controls = (if (showBar) 144 else 68) + (if (main != null) 52 else 0) +
                (if (compact) 48 else 48 * folders.size) + (if (selectedRow != null && selectedRow.group != folder) 72 else 0)
            val limit = ((this@BoxWithConstraints.maxHeight - controls.dp) * .65f).coerceIn(56.dp, 420.dp)
            val contents: @Composable (InboxGroup) -> Unit = { group ->
                val expanded = group == folder
                val current = selectedRow?.takeIf { it.group == group }
                if (expanded || current != null) key(group, expanded) {
                    val list = rememberLazyListState()
                    LazyColumn(state = list, modifier = Modifier.fillMaxWidth().then(if (expanded) Modifier.heightIn(max = limit) else Modifier)) {
                        if (expanded) chats(group) else chatRows(listOfNotNull(current))
                    }
                }
            }
            if (this@BoxWithConstraints.maxHeight >= 200.dp) {
                HorizontalDivider(color = Palette.Hairline)
                Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                    if (compact) {
                        Row {
                            for (group in folders) Folder(group, groups[group].orEmpty(), group == folder, true, Modifier.weight(1f)) {
                                show(group.takeIf { it != folder })
                            }
                        }
                        for (group in folders) contents(group)
                    } else for (group in folders) {
                        Folder(group, groups[group].orEmpty(), group == folder, false, Modifier.fillMaxWidth()) {
                            show(group.takeIf { it != folder })
                        }
                        contents(group)
                    }
                }
            }
            if (showBar) SidebarTools(vm.screen, onNewChat, navigate)
        } }
    }
}

private data class Move(val id: String, val title: String, val previous: InboxPlacement?, val destination: InboxPlacement?)

private val InboxGroup.label get() = when (this) {
    InboxGroup.Active -> R.string.inbox_working
    InboxGroup.Inbox -> R.string.inbox_name
    InboxGroup.Snoozed -> R.string.inbox_snoozed
    InboxGroup.Settled -> R.string.inbox_settled
}

private fun displayDeadline(context: android.content.Context, millis: Long): String {
    val date = Date(millis)
    return DateFormat.getMediumDateFormat(context).format(date) + " · " + DateFormat.getTimeFormat(context).format(date)
}

/**
 * An expandable folder at the foot of the inbox, with its count and unread indicator.
 * While chats run, the ring moves, and one that waits for the user says so, since its own row is out of sight.
 * When [compact], the icon and its color stand for the words.
 */
@Composable
private fun Folder(group: InboxGroup, rows: List<InboxRow>, open: Boolean, compact: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val accent = LocalAccent.current.soft
    val approval = rows.any { it.work?.state == WorkState.Approval }
    val unreadLabel = stringResource(R.string.activity_new)
    val name = stringResource(group.label)
    val status = if (approval) stringResource(R.string.activity_approval) else ""
    Row(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .background(if (open) accent.copy(alpha = .14f) else Color.Transparent)
            .clickable(enabled = rows.isNotEmpty(), role = Role.Button, onClick = onClick)
            .semantics {
                selected = open
                if (compact) contentDescription = "$name $status".trim()
            }
            .heightIn(min = 48.dp).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp, if (compact) Alignment.CenterHorizontally else Alignment.Start),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(19.dp), contentAlignment = Alignment.Center) {
            if (group == InboxGroup.Active && rows.isNotEmpty()) CircularProgressIndicator(Modifier.size(16.dp),
                color = if (approval) Accent.Amber.soft else accent, strokeWidth = 2.dp)
            else Icon(when (group) {
                InboxGroup.Active -> Icons.Outlined.Pending
                InboxGroup.Snoozed -> Icons.Outlined.Snooze
                else -> Icons.Rounded.Check
            }, null, tint = if (open) accent else Palette.Icon)
        }
        if (!compact) {
            Text(name, color = if (open) accent else Palette.TextPrimary, style = MaterialTheme.typography.titleSmall, maxLines = 1)
            Text(status, Modifier.weight(1f), color = Accent.Amber.soft, style = MaterialTheme.typography.bodyMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (rows.any { it.mark.unread != null }) Box(Modifier.size(8.dp).clip(CircleShape).background(accent)
            .semantics { contentDescription = unreadLabel })
        Text(rows.size.toString(), color = Palette.TextSecondary, style = MaterialTheme.typography.bodyMedium)
        if (!compact) Chevron(open)
    }
}

/** A group, the chats without one, or the scheduled tasks. Closed, it says how many chats it holds and whether one is new. */
@Composable
private fun SectionHeading(
    title: String, count: Int, open: Boolean, unread: Boolean, modifier: Modifier, onEdit: (() -> Unit)?, onClick: () -> Unit,
) {
    val unreadLabel = stringResource(R.string.activity_new)
    val haptics = LocalHapticFeedback.current
    Row(
        modifier.fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .combinedClickable(
                role = Role.Button,
                onClickLabel = stringResource(if (open) R.string.action_collapse else R.string.action_expand),
                onLongClickLabel = onEdit?.let { stringResource(R.string.group_edit) },
                onLongClick = onEdit?.let { edit ->
                    {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        edit()
                    }
                },
                onClick = onClick,
            )
            .semantics { heading() }
            // The space goes above the title, so it reads with the chats under it.
            .heightIn(min = 48.dp).padding(start = 12.dp, top = 14.dp, end = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f), color = Palette.TextSecondary, style = MaterialTheme.typography.labelLarge,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (!open) {
            if (unread) Box(Modifier.size(8.dp).clip(CircleShape).background(LocalAccent.current.soft)
                .semantics { contentDescription = unreadLabel })
            Text(count.toString(), color = Palette.TextSecondary, style = MaterialTheme.typography.bodyMedium)
        }
        Chevron(open)
    }
}

@Composable
private fun Chevron(open: Boolean) {
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
    val angle by animateFloatAsState(if (open) direction * 90f else 0f, tween(200), label = "Section arrow")
    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight,
        null, Modifier.size(18.dp).rotate(angle), tint = Palette.TextTertiary)
}

@Composable
internal fun SidebarHeader(
    docked: Boolean,
    onChats: () -> Unit,
    onSearch: (() -> Unit)?,
    optionsMenu: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = if (docked) 12.dp else 20.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val chats = stringResource(R.string.inbox_title)
        if (docked) {
            LongPressLabel(chats) {
                Box(Modifier.size(48.dp).clip(CircleShape)
                    .clickable(role = Role.Button) { onChats() }
                    .semantics { contentDescription = chats }, contentAlignment = Alignment.Center) {
                    DudanMark(32.dp)
                }
            }
            Spacer(Modifier.weight(1f))
        } else {
            Text(chats, Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                color = Palette.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (onSearch != null) {
            val search = stringResource(R.string.search_chats)
            LongPressLabel(search) {
                PlainIconButton(Icons.Rounded.Search, search, onClick = onSearch, iconSize = 22.dp, tint = Palette.Icon)
            }
        }
        optionsMenu?.invoke()
    }
}

@Composable
internal fun SidebarTools(screen: Screen, onNewChat: () -> Unit, navigate: (Screen) -> Unit) {
    DestinationBar(Destination.entries.firstOrNull { it.matches(screen) }, onNewChat, navigate)
}

/** Icon-only buttons say what they are on a long press. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LongPressLabel(label: String, content: @Composable () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
        content = content,
    )
}

/** The name every list shows. A chat that opens with just a greeting looks up what it is about once it is on screen. */
@Composable
internal fun chatName(vm: MainViewModel, session: SessionSummary?, name: String = session?.displayTitle.orEmpty()): String {
    val subjects by vm.engine.subjects.collectAsStateWithLifecycle()
    LaunchedEffect(session) { session?.let(vm.engine::findSubject) }
    val found = session?.takeIf { it.needsSubject }?.let { subjects[it.id] }
    return (found ?: name).ifBlank { stringResource(R.string.untitled_chat) }
}

@Composable
private fun SessionItem(
    vm: MainViewModel,
    row: InboxRow,
    current: Boolean,
    revealed: Boolean,
    showSchedule: Boolean,
    onReveal: (Boolean) -> Unit,
    onSwipeStart: () -> Unit,
    onClick: () -> Unit,
    onMove: (InboxPlacement?) -> Unit,
    onRename: (String) -> Unit,
    onDelete: () -> Unit,
    onTogglePin: () -> Unit,
    modifier: Modifier,
) {
    var menu by remember { mutableStateOf(false) }
    var snoozing by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val canMove = row.session?.mainChat != true && row.group == InboxGroup.Inbox
    val session = row.session
    val title = chatName(vm, session, row.title)
    val unreadLabel = stringResource(R.string.activity_new)
    val options = stringResource(R.string.activity_options, title)
    val open = canMove && revealed
    val settle = { onMove(InboxPlacement(messageCount = session?.takeUnless { it.local }?.messageCount)) }
    val snooze = {
        onReveal(false)
        snoozing = true
    }
    val status = when (row.work?.state) {
        WorkState.Approval -> stringResource(R.string.activity_approval)
        WorkState.Reconnecting -> stringResource(R.string.activity_reconnecting)
        WorkState.Stopping -> stringResource(R.string.status_stopping)
        WorkState.Running -> stringResource(R.string.activity_running)
        WorkState.Background -> stringResource(R.string.activity_background)
        null -> row.mark.placement?.wakeAt?.let {
            stringResource(R.string.inbox_until, displayDeadline(LocalContext.current, it))
        }
    }

    SwipeableThread(canMove, open, onReveal, onSwipeStart, settle, snooze, modifier) { stack ->
        val accent = LocalAccent.current.soft
        Row(
            Modifier.fillMaxWidth()
                .background(if (current) accent.copy(alpha = .14f) else Color.Transparent)
                .combinedClickable(
                    role = Role.Button, onClick = { if (open) onReveal(false) else onClick() },
                    onLongClickLabel = options,
                    onLongClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onReveal(false)
                        menu = true
                    },
                )
                .semantics { selected = current }
                .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp, lineHeight = 22.sp,
                    fontWeight = if (row.mark.unread != null) FontWeight.SemiBold else FontWeight.Medium),
                    color = if (current) accent else Palette.TextPrimary,
                    maxLines = if (stack) 2 else 1, overflow = TextOverflow.Ellipsis)
                if (status != null) Text(
                    status, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
                    color = when {
                        row.work?.state == WorkState.Approval -> Accent.Amber.soft
                        row.work != null -> accent
                        else -> Palette.TextSecondary
                    },
                    maxLines = if (stack || row.mark.placement != null) 2 else 1, overflow = TextOverflow.Ellipsis,
                )
            }
            if (row.mark.unread != null) Box(Modifier.size(8.dp).clip(CircleShape).background(accent)
                .semantics { contentDescription = unreadLabel })
            MarkIcons(row.mark)
            if (showSchedule && session?.jobId != null) Icon(Icons.Outlined.Schedule, stringResource(R.string.session_scheduled_task),
                Modifier.size(16.dp), tint = Palette.TextSecondary)
            if (session?.pinned == true && !session.mainChat) Icon(Icons.Outlined.PushPin, stringResource(R.string.pin),
                Modifier.size(16.dp), tint = Palette.TextSecondary)
        }
        GlassDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            if (canMove) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.inbox_settle)) },
                    leadingIcon = { Icon(Icons.Rounded.Check, null) },
                    onClick = { menu = false; settle() },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.inbox_snooze)) },
                    leadingIcon = { Icon(Icons.Outlined.Snooze, null) },
                    onClick = { menu = false; snooze() },
                )
            } else if (row.work == null && session?.mainChat != true) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.inbox_restore)) },
                    leadingIcon = { Icon(Icons.Rounded.Restore, null) },
                    onClick = { menu = false; onMove(null) },
                )
            }
            if (session?.mainChat != true) GroupMenuItem(vm, row.id, title) { menu = false }
            ChatMarkMenu(vm, row.id, row.title) { menu = false }
            if (session != null && !session.mainChat) {
                DropdownMenuItem(
                    text = { Text(stringResource(if (session.pinned) R.string.unpin else R.string.pin)) },
                    leadingIcon = { Icon(Icons.Outlined.PushPin, null) },
                    onClick = { menu = false; onTogglePin() },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.rename)) },
                    leadingIcon = { Icon(Icons.Outlined.DriveFileRenameOutline, null) },
                    onClick = { menu = false; renaming = true },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.delete)) },
                    leadingIcon = { Icon(Icons.Outlined.Delete, null) },
                    onClick = { menu = false; confirmDelete = true },
                )
            }
        }
    }
    if (snoozing && canMove) GlassSheet(onDismiss = { snoozing = false }) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            Text(title, Modifier.padding(horizontal = 24.dp), style = MaterialTheme.typography.titleLarge, color = Palette.TextPrimary)
            Text(stringResource(R.string.inbox_timing), Modifier.padding(horizontal = 24.dp, vertical = 10.dp),
                style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
            SnoozeFor.entries.forEach { period ->
                val label = when (period) {
                    SnoozeFor.Hour -> R.string.inbox_hour
                    SnoozeFor.Tomorrow -> R.string.inbox_tomorrow
                    SnoozeFor.Monday -> R.string.inbox_monday
                }
                SheetChoice(stringResource(label), null, false, onClick = {
                    snoozing = false
                    onMove(InboxPlacement(wakeAt = period.deadline(ZonedDateTime.now())))
                })
            }
        }
    }
    if (renaming) {
        RenameDialog(row.title, onDismiss = { renaming = false }, onConfirm = { renaming = false; onRename(it) })
    }
    if (confirmDelete) {
        GlassDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.delete_chat_title)) },
            text = { Text(stringResource(R.string.delete_chat_body, title, LocalHarness.current.name)) },
            confirmButton = { TextButton(onClick = { confirmDelete = false; onDelete() }) { Text(stringResource(R.string.delete)) } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

internal data class SwipeMetrics(
    val actionWidthPx: Float,
    val revealThresholdPx: Float,
    val fullSwipeThresholdPx: Float,
    val maxRevealPx: Float,
)

internal enum class SwipeOutcome { Close, Reveal, Settle }

internal data class SwipeVisuals(
    val snoozeEntry: Float,
    val settleEntry: Float,
    val stretchPx: Float,
    val fullSwipeProgress: Float,
    val snoozeAlpha: Float,
    val settleLabelFade: Float,
)

internal fun swipeMetrics(rowWidthPx: Float, density: Float, fontScale: Float): SwipeMetrics {
    val safeRow = rowWidthPx.coerceAtLeast(1f)
    val scale = fontScale.coerceAtLeast(1f)
    val maxAction = (safeRow - 48f * density).coerceAtLeast(safeRow * 0.45f)
    val targetAction = minOf(safeRow * 0.52f, 148f * density * scale)
    val actionWidth = targetAction.coerceIn(minOf(112f * density, maxAction), maxAction).coerceAtLeast(1f)
    val revealThreshold = actionWidth * 0.42f
    val rawFull = maxOf(actionWidth + 44f * density, safeRow * 0.58f)
    val maxFull = (safeRow - 28f * density).coerceAtLeast(actionWidth + 16f * density)
    val fullSwipeThreshold = minOf(rawFull, maxFull).coerceAtMost(safeRow)
    return SwipeMetrics(
        actionWidthPx = actionWidth,
        revealThresholdPx = revealThreshold,
        fullSwipeThresholdPx = fullSwipeThreshold,
        maxRevealPx = safeRow,
    )
}

/**
 * Only distance past the full-swipe threshold auto-settles; a quick short flick reveals the buttons
 * instead of settling by accident. Flicking back toward closed cancels even near the threshold.
 */
internal fun resolveSwipeRelease(
    revealPx: Float,
    openVelocityPxPerSec: Float,
    flingPxPerSec: Float,
    metrics: SwipeMetrics,
): SwipeOutcome = when {
    revealPx >= metrics.fullSwipeThresholdPx && openVelocityPxPerSec > -flingPxPerSec -> SwipeOutcome.Settle
    openVelocityPxPerSec < -flingPxPerSec -> SwipeOutcome.Close
    openVelocityPxPerSec > flingPxPerSec -> SwipeOutcome.Reveal
    revealPx >= metrics.revealThresholdPx -> SwipeOutcome.Reveal
    else -> SwipeOutcome.Close
}

internal fun swipeVisuals(revealPx: Float, metrics: SwipeMetrics, density: Float): SwipeVisuals {
    val reveal = revealPx.coerceAtLeast(0f)
    val itemWidth = metrics.actionWidthPx / 2f
    val snoozeStart = 8f * density
    val snoozeEnd = maxOf(itemWidth * 0.72f, snoozeStart + 1f)
    val snoozeEntry = ((reveal - snoozeStart) / (snoozeEnd - snoozeStart)).coerceIn(0f, 1f)
    val settleStart = itemWidth * 0.78f
    val settleEnd = maxOf(metrics.actionWidthPx * 0.94f, settleStart + 1f)
    val settleEntry = ((reveal - settleStart) / (settleEnd - settleStart)).coerceIn(0f, 1f)
    val stretch = (reveal - metrics.actionWidthPx).coerceAtLeast(0f)
    val thresholdGap = (metrics.fullSwipeThresholdPx - metrics.actionWidthPx).coerceAtLeast(1f)
    val armRamp = (thresholdGap + 20f * density).coerceAtLeast(1f)
    val fullSwipeProgress = (stretch / armRamp).coerceIn(0f, 1f)
    val snoozeFade = (1f - stretch / (thresholdGap * 0.55f).coerceAtLeast(1f)).coerceIn(0f, 1f)
    val fadeWindow = minOf(24f * density, thresholdGap)
    val settleLabelFade = ((metrics.fullSwipeThresholdPx - reveal) / fadeWindow).coerceIn(0f, 1f)
    return SwipeVisuals(
        snoozeEntry = snoozeEntry,
        settleEntry = settleEntry,
        stretchPx = stretch,
        fullSwipeProgress = fullSwipeProgress,
        snoozeAlpha = snoozeEntry * snoozeFade,
        settleLabelFade = settleLabelFade,
    )
}

private val SwipeSnapSpring = spring<Float>(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = 460f,
)
private val SwipeExitEasing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

private fun performThresholdHaptic(view: View, haptics: HapticFeedback, armed: Boolean) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        view.performHapticFeedback(
            if (armed) HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
            else HapticFeedbackConstants.GESTURE_THRESHOLD_DEACTIVATE,
        )
    } else if (armed) {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
    }
}

@Composable
private fun SwipeableThread(
    enabled: Boolean,
    open: Boolean,
    onReveal: (Boolean) -> Unit,
    onSwipeStart: () -> Unit,
    settle: () -> Unit,
    snooze: () -> Unit,
    modifier: Modifier,
    content: @Composable (Boolean) -> Unit,
) {
    BoxWithConstraints(
        modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)),
        contentAlignment = Alignment.CenterStart,
    ) {
        val density = LocalDensity.current
        val view = LocalView.current
        val haptics = LocalHapticFeedback.current
        val scope = rememberCoroutineScope()
        val wrapText = maxWidth < 254.dp || density.fontScale > 1.15f
        val rowWidthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val metrics = swipeMetrics(rowWidthPx, density.density, density.fontScale)
        val fling = with(density) { 400.dp.toPx() }
        val currentMetrics by rememberUpdatedState(metrics)
        val currentOnReveal by rememberUpdatedState(onReveal)
        val currentOnSwipeStart by rememberUpdatedState(onSwipeStart)
        val currentSettle by rememberUpdatedState(settle)

        val reveal = remember { Animatable(if (open) metrics.actionWidthPx else 0f) }
        val dismissAlpha = remember { Animatable(1f) }
        var dragging by remember { mutableStateOf(false) }
        var armed by remember { mutableStateOf(false) }
        var dismissing by remember { mutableStateOf(false) }
        var lastHandledOpen by remember { mutableStateOf(open) }
        var activeAnim by remember { mutableStateOf<Job?>(null) }

        val drag = rememberDraggableState { delta ->
            if (dismissing) return@rememberDraggableState
            val m = currentMetrics
            val next = (reveal.value - delta).coerceIn(0f, m.maxRevealPx)
            scope.launch(start = CoroutineStart.UNDISPATCHED) { reveal.snapTo(next) }
            val nextArmed = next >= m.fullSwipeThresholdPx
            if (nextArmed != armed) {
                armed = nextArmed
                performThresholdHaptic(view, haptics, nextArmed)
            }
        }

        LaunchedEffect(open, enabled, metrics.actionWidthPx) {
            if (!enabled) {
                activeAnim?.cancel()
                dragging = false
                armed = false
                dismissing = false
                lastHandledOpen = false
                dismissAlpha.snapTo(1f)
                reveal.snapTo(0f)
            } else if (!dragging && !dismissing) {
                val target = if (open) metrics.actionWidthPx else 0f
                if (open != lastHandledOpen) {
                    lastHandledOpen = open
                    activeAnim?.cancel()
                    activeAnim = launch { reveal.animateTo(target, SwipeSnapSpring) }
                } else if (open && abs(reveal.value - target) > 1f && activeAnim?.isActive != true) {
                    reveal.snapTo(target)
                }
            }
        }

        // Move both surfaces together without rewrapping the title during a swipe.
        Box(
            Modifier.fillMaxWidth().draggable(
                drag,
                Orientation.Horizontal,
                enabled = enabled && !dismissing,
                reverseDirection = LocalLayoutDirection.current == LayoutDirection.Rtl,
                onDragStarted = {
                    activeAnim?.cancel()
                    dragging = true
                    armed = reveal.value >= currentMetrics.fullSwipeThresholdPx
                    currentOnSwipeStart()
                },
                onDragStopped = { velocity ->
                    dragging = false
                    val m = currentMetrics
                    val openVelocity = -velocity
                    val outcome = resolveSwipeRelease(reveal.value, openVelocity, fling, m)
                    armed = false
                    activeAnim?.cancel()
                    when (outcome) {
                        SwipeOutcome.Settle -> {
                            dismissing = true
                            lastHandledOpen = false
                            currentOnReveal(false)
                            activeAnim = scope.launch {
                                val exitSpec = tween<Float>(durationMillis = 180, easing = SwipeExitEasing)
                                launch { dismissAlpha.animateTo(0f, exitSpec) }
                                reveal.animateTo(
                                    m.maxRevealPx,
                                    exitSpec,
                                    initialVelocity = openVelocity.coerceAtLeast(0f),
                                )
                                currentSettle()
                                // If a concurrent reply kept the chat in Inbox, restore the row cleanly.
                                delay(300)
                                dismissing = false
                                dismissAlpha.snapTo(1f)
                                reveal.animateTo(0f, SwipeSnapSpring)
                            }
                        }
                        SwipeOutcome.Reveal -> {
                            lastHandledOpen = true
                            currentOnReveal(true)
                            activeAnim = scope.launch {
                                reveal.animateTo(m.actionWidthPx, SwipeSnapSpring, initialVelocity = openVelocity)
                            }
                        }
                        SwipeOutcome.Close -> {
                            lastHandledOpen = false
                            currentOnReveal(false)
                            activeAnim = scope.launch {
                                reveal.animateTo(0f, SwipeSnapSpring, initialVelocity = openVelocity)
                            }
                        }
                    }
                },
            ),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(Modifier.offset { IntOffset(-reveal.value.roundToInt(), 0) }) {
                content(wrapText)
            }
            val revealPx = reveal.value.coerceAtLeast(0f)
            if (enabled && revealPx > 0.5f) {
                val revealDp = with(density) { revealPx.coerceAtMost(metrics.maxRevealPx).toDp() }
                Box(Modifier.matchParentSize()) {
                    QuickActions(
                        revealPx = revealPx,
                        metrics = metrics,
                        armed = armed || dismissing,
                        dismissAlpha = dismissAlpha.value,
                        open = open && !dismissing,
                        settle = settle,
                        snooze = snooze,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .width(revealDp)
                            .fillMaxHeight()
                            .clipToBounds()
                            .then(if (open && !dismissing) Modifier else Modifier.clearAndSetSemantics { }),
                    )
                }
            }
        }
    }
}

@Composable
private fun QuickActions(
    revealPx: Float,
    metrics: SwipeMetrics,
    armed: Boolean,
    dismissAlpha: Float,
    open: Boolean,
    settle: () -> Unit,
    snooze: () -> Unit,
    modifier: Modifier,
) {
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val rtlSign = if (rtl) -1f else 1f
    val accent = LocalAccent.current
    val visuals = swipeVisuals(revealPx, metrics, density.density)
    val itemWidthPx = metrics.actionWidthPx / 2f
    val itemWidthDp = with(density) { itemWidthPx.toDp() }
    val circleSize = 28.dp
    val circleSizePx = with(density) { circleSize.toPx() }
    val gapPx = with(density) { 3.dp.toPx() }
    val labelHeightPx = with(density) { 16.sp.toPx() }
    val labelHeightDp = with(density) { labelHeightPx.toDp() }
    val edgePadPx = minOf(with(density) { 12.dp.toPx() }, ((itemWidthPx - circleSizePx) / 2f).coerceAtLeast(0f))
    val baseLeftPx = ((itemWidthPx - circleSizePx) / 2f).coerceAtLeast(0f)
    val baseRightPx = baseLeftPx + circleSizePx
    val settleStartPx = if (visuals.stretchPx > 0f) {
        baseLeftPx + (edgePadPx - baseLeftPx) * visuals.fullSwipeProgress
    } else {
        revealPx * 0.25f - circleSizePx / 2f
    }
    val settleEndPx = if (visuals.stretchPx > 0f) {
        val expandedRight = (revealPx - edgePadPx).coerceAtLeast(settleStartPx + circleSizePx)
        baseRightPx + (expandedRight - baseRightPx) * visuals.fullSwipeProgress
    } else {
        settleStartPx + circleSizePx
    }
    val pillWidthPx = (settleEndPx - settleStartPx).coerceAtLeast(circleSizePx)
    val pillWidthDp = with(density) { pillWidthPx.toDp() }
    val armedBias by animateFloatAsState(
        targetValue = if (armed) 1f else 0f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 520f),
        label = "Swipe armed icon",
    )
    val iconScale by animateFloatAsState(
        targetValue = if (armed) 1.14f else 1f,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = 560f),
        label = "Swipe armed scale",
    )
    val labelLiftPx = (gapPx + labelHeightPx) / 2f
    val labelOffsetYPx = (circleSizePx + gapPx) / 2f
    val settleVerticalOffsetPx = -labelLiftPx * visuals.settleLabelFade
    val iconRestX = settleStartPx + (pillWidthPx - circleSizePx) / 2f
    val iconArmedX = settleStartPx + minOf(with(density) { 6.dp.toPx() }, (pillWidthPx - circleSizePx) / 2f)
    val iconX = iconRestX + (iconArmedX - iconRestX) * armedBias
    val settleLabel = stringResource(R.string.inbox_settle)

    Box(modifier) {
        // Secondary Snooze action sits at the outer edge and fades away as Settle stretches across.
        val snoozeScale = 0.78f + 0.22f * visuals.snoozeEntry
        val snoozeSlidePx = if (visuals.stretchPx > 0f) {
            -visuals.stretchPx * 0.3f * rtlSign
        } else {
            (metrics.actionWidthPx - revealPx) * 0.25f * rtlSign
        }
        Column(
            Modifier
                .align(Alignment.CenterEnd)
                .width(itemWidthDp)
                .fillMaxHeight()
                .zIndex(1f)
                .graphicsLayer {
                    alpha = visuals.snoozeAlpha * dismissAlpha
                    scaleX = snoozeScale
                    scaleY = snoozeScale
                    translationX = snoozeSlidePx
                }
                .clickable(enabled = open, role = Role.Button, onClick = snooze),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                Modifier.size(circleSize).clip(CircleShape).background(Palette.Surface),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Outlined.Snooze, null, Modifier.size(16.dp), tint = accent.soft)
            }
            Spacer(Modifier.size(3.dp))
            Box(Modifier.heightIn(min = labelHeightDp), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(R.string.inbox_snooze),
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Primary Settle action stretches into an accent pill past the action buttons.
        val settleScale = 0.78f + 0.22f * visuals.settleEntry
        val settleAlpha = visuals.settleEntry * dismissAlpha
        val labelCenterX = if (visuals.stretchPx > 0f) {
            (settleStartPx + settleEndPx) / 2f - itemWidthPx / 2f
        } else {
            revealPx * 0.25f - itemWidthPx / 2f
        }
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .width(itemWidthDp)
                .fillMaxHeight()
                .zIndex(2f)
                .semantics { contentDescription = settleLabel }
                .clickable(enabled = open, role = Role.Button, onClick = settle),
        )
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .zIndex(2f)
                .offset { IntOffset(settleStartPx.roundToInt(), settleVerticalOffsetPx.roundToInt()) }
                .size(width = pillWidthDp, height = circleSize)
                .graphicsLayer {
                    alpha = settleAlpha
                    scaleX = settleScale
                    scaleY = settleScale
                }
                .clip(CircleShape)
                .background(accent.color),
        )
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .zIndex(3f)
                .offset { IntOffset(iconX.roundToInt(), settleVerticalOffsetPx.roundToInt()) }
                .size(circleSize)
                .graphicsLayer {
                    alpha = settleAlpha
                    scaleX = settleScale * iconScale
                    scaleY = settleScale * iconScale
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Check, null, Modifier.size(16.dp), tint = accent.on)
        }
        if (visuals.settleLabelFade > 0.01f) {
            Box(
                Modifier
                    .align(Alignment.CenterStart)
                    .zIndex(2f)
                    .offset { IntOffset(labelCenterX.roundToInt(), labelOffsetYPx.roundToInt()) }
                    .width(itemWidthDp)
                    .heightIn(min = labelHeightDp)
                    .clearAndSetSemantics {}
                    .graphicsLayer {
                        alpha = settleAlpha * visuals.settleLabelFade
                        scaleX = settleScale
                        scaleY = settleScale
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    settleLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun RenameDialog(initial: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var value by remember { mutableStateOf(initial) }
    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.rename_chat)) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                singleLine = true,
                shape = RoundedCornerShape(18.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = LocalAccent.current.color,
                    unfocusedBorderColor = Palette.Outline,
                    focusedContainerColor = Palette.Surface,
                    unfocusedContainerColor = Palette.Surface,
                    cursorColor = LocalAccent.current.soft,
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(value.trim()) }, enabled = value.isNotBlank()) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
