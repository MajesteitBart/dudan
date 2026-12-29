package nl.bartvandermeeren.dudan.ui.chat

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Alarm
import androidx.compose.material.icons.outlined.Bookmark
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.MarkChatRead
import androidx.compose.material.icons.outlined.MarkChatUnread
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.outlined.Pending
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Snooze
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Refresh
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import nl.bartvandermeeren.dudan.chat.ChatSection
import nl.bartvandermeeren.dudan.chat.canFile
import nl.bartvandermeeren.dudan.data.SessionSummary
import nl.bartvandermeeren.dudan.desktop.ChatGroup
import nl.bartvandermeeren.dudan.desktop.ChatGroups
import nl.bartvandermeeren.dudan.desktop.ChatRow
import nl.bartvandermeeren.dudan.desktop.ChatTimes
import nl.bartvandermeeren.dudan.desktop.SnoozeOption
import nl.bartvandermeeren.dudan.desktop.ThreadSort
import nl.bartvandermeeren.dudan.desktop.WorkState
import nl.bartvandermeeren.dudan.desktop.chatTitle
import nl.bartvandermeeren.dudan.desktop.isOpen
import nl.bartvandermeeren.dudan.desktop.keyIn
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.Destination
import nl.bartvandermeeren.dudan.ui.DestinationBar
import nl.bartvandermeeren.dudan.ui.GroupEdit
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.components.DudanMark
import nl.bartvandermeeren.dudan.ui.components.DudanSwitch
import nl.bartvandermeeren.dudan.ui.components.GlassDialog
import nl.bartvandermeeren.dudan.ui.components.GlassDropdownMenu
import nl.bartvandermeeren.dudan.ui.components.GlassMenuItem
import nl.bartvandermeeren.dudan.ui.components.LocalWindowChrome
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.components.ThreadLinks
import nl.bartvandermeeren.dudan.ui.components.copyToClipboard
import nl.bartvandermeeren.dudan.ui.components.pane
import nl.bartvandermeeren.dudan.ui.components.windowDragRegion
import nl.bartvandermeeren.dudan.ui.extras.MarkIcons
import nl.bartvandermeeren.dudan.ui.theme.Accent
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.LocalHarness
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource

/** The Fold sidebar: the inbox or the list opened instead of it, the rows that open Working, Snoozed and Settled, and the bottom bar. */
@Composable
fun Sidebar(
    docked: Boolean,
    vm: MainViewModel,
    onActivity: () -> Unit,
    onSearch: () -> Unit,
    navigate: (Screen) -> Unit,
    onOpenSession: (String) -> Unit,
    onNewChat: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sessions by vm.sessions.collectAsState()
    val groups by vm.allChats.collectAsState()
    val currentId by vm.currentId.collectAsState()
    val now by vm.now.collectAsState()
    val grouped = vm.settings.collectAsState().value.groupChats
    val filter = vm.chatFilter
    Column(modifier.fillMaxHeight().background(Palette.Background)) {
        SidebarHeader(
            docked = docked,
            onSearch = onSearch,
            liveAction = { LiveAction(vm) },
            options = { ChatListOptions(vm, onActivity, sessions.loading) },
        )
        groups.main?.let { row ->
            Box(Modifier.padding(horizontal = 12.dp)) {
                ChatRowItem(vm, row, showSchedule = false,
                    selected = row.session.id == currentId && (!docked || vm.screen == Screen.Chat),
                    now = now, onClick = { onOpenSession(row.session.id) })
            }
            HorizontalDivider(Modifier.padding(horizontal = 24.dp), color = Palette.Hairline)
        }
        if (sessions.error != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(Res.string.desktop_list_unavailable),
                    Modifier.weight(1f),
                    color = Palette.Danger,
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(onClick = vm::refreshSessions, enabled = !sessions.loading) {
                    Text(stringResource(Res.string.action_retry))
                }
            }
        }
        val entries = listEntries(groups, vm.shownChats, grouped, vm.toggledSections)
        // The inbox stays where it was while another list is open, and that one starts at its top.
        val inboxList = rememberLazyListState()
        val folderList = key(filter) { rememberLazyListState() }
        val list = if (filter == null) inboxList else folderList
        LaunchedEffect(currentId) {
            val index = entries.indexOfFirst { it.key == currentId }
            if (index >= 0 && list.layoutInfo.visibleItemsInfo.none { it.key == currentId }) list.scrollToItem(index + 1)
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            key(filter) { LazyColumn(
                state = list,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 12.dp),
            ) {
                // The list holds on to its first row. With this one, a chat with news appears in view.
                item(key = "top") { Spacer(Modifier.size(1.dp)) }
                items(entries, key = { it.key }, contentType = { it::class }) { entry ->
                    when (entry) {
                        is ListEntry.Heading -> if (entry.group == ChatGroup.Active) {
                            Text(stringResource(Res.string.inbox_name),
                                Modifier.padding(start = 12.dp, top = 14.dp, bottom = 10.dp).semantics { heading() },
                                color = Palette.TextSecondary, style = MaterialTheme.typography.labelLarge)
                        } else FolderHeading(entry.group) { vm.chatFilter = null }
                        is ListEntry.Section -> SectionHeading(entry.section, entry.open, onEdit = entry.section.project?.let { { vm.groupEdit = GroupEdit(it) } }) {
                            vm.toggledSections = if (entry.key in vm.toggledSections) vm.toggledSections - entry.key else vm.toggledSections + entry.key
                        }
                        ListEntry.Empty -> if (sessions.loadedOnce && !sessions.loading && sessions.error == null) Text(
                            stringResource(
                                when {
                                    filter != null -> Res.string.inbox_empty_folder
                                    sessions.items.isEmpty() -> Res.string.no_chats
                                    else -> Res.string.inbox_empty
                                },
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = Palette.TextSecondary,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 16.dp),
                        )
                        is ListEntry.Chat -> ChatRowItem(
                            vm = vm,
                            row = entry.row,
                            showSchedule = !entry.filed,
                            selected = entry.row.session.id == currentId && (!docked || vm.screen == Screen.Chat),
                            now = now,
                            onClick = { onOpenSession(entry.row.session.id) },
                        )
                    }
                }
            } }
            VerticalScrollbar(rememberScrollbarAdapter(list), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
        }
        val work by vm.work.collectAsState()
        HorizontalDivider(color = Palette.Hairline)
        Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
            for (group in ChatGroup.entries - ChatGroup.Active) {
                val rows = groups.rows(group)
                if (group == ChatGroup.Working && rows.isEmpty() && group != filter) continue
                Folder(group, rows, group == filter, approval = rows.any { work[it.session.id]?.state == WorkState.Approval }) {
                    vm.chatFilter = group.takeIf { it != filter }
                }
            }
        }
        if (docked) SidebarTools(vm.screen, onNewChat, navigate)
    }
}

private sealed interface ListEntry {
    val key: String

    data class Heading(val group: ChatGroup) : ListEntry { override val key = "group:$group" }
    data class Section(override val key: String, val section: ChatSection<ChatRow>, val open: Boolean) : ListEntry
    data object Empty : ListEntry { override val key = "empty" }
    data class Chat(val row: ChatRow, val filed: Boolean) : ListEntry { override val key get() = row.session.id }
}

/** Everything the list shows, top to bottom. */
private fun listEntries(groups: ChatGroups, shown: ChatGroup, grouped: Boolean, toggled: Set<String>): List<ListEntry> = buildList {
    if (shown != ChatGroup.Active || groups.main != null) add(ListEntry.Heading(shown))
    if (groups.rows(shown).isEmpty()) add(ListEntry.Empty)
    val filed = grouped && (shown == ChatGroup.Active || shown == ChatGroup.Settled)
    for (section in groups.sections(shown, grouped)) {
        val open = section.isOpen(shown, toggled)
        if (section.headed) add(ListEntry.Section(section.keyIn(shown), section, open))
        if (open) section.rows.mapTo(this) { ListEntry.Chat(it, filed) }
    }
}

@Composable
internal fun SidebarHeader(
    docked: Boolean,
    onChats: (() -> Unit)? = null,
    onSearch: (() -> Unit)?,
    liveAction: (@Composable () -> Unit)? = null,
    options: (@Composable () -> Unit)? = null,
) {
    val chromeEnd = if (docked) 0.dp else LocalWindowChrome.current.controlsWidth
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp)
            .padding(start = if (docked) 10.dp else 20.dp, end = 6.dp + chromeEnd),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        liveAction?.invoke()
        if (onChats != null) {
            val chats = stringResource(Res.string.inbox_title)
            HoverLabel(chats) {
                Box(
                    Modifier.size(44.dp).clip(CircleShape)
                        .clickable(role = Role.Button) { onChats() }
                        .semantics { contentDescription = chats },
                    contentAlignment = Alignment.Center,
                ) {
                    DudanMark(30.dp)
                }
            }
        }
        Spacer(Modifier.weight(1f).heightIn(min = 52.dp).windowDragRegion())
        if (onSearch != null) {
            val search = stringResource(Res.string.search_chats)
            HoverLabel(search) {
                PlainIconButton(Icons.Rounded.Search, search, onClick = onSearch, iconSize = 22.dp, tint = Palette.Icon)
            }
        }
        options?.invoke()
    }
}

@Composable
internal fun SidebarTools(screen: Screen, onNewChat: () -> Unit, navigate: (Screen) -> Unit) {
    DestinationBar(Destination.entries.firstOrNull { it.matches(screen) }, onNewChat, navigate)
}

/** Icon-only buttons say what they are when the pointer rests on them. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HoverLabel(label: String, content: @Composable () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
        content = content,
    )
}

private val ChatGroup.label
    get() = when (this) {
        ChatGroup.Active -> Res.string.inbox_name
        ChatGroup.Working -> Res.string.inbox_working
        ChatGroup.Snoozed -> Res.string.inbox_snoozed
        ChatGroup.Settled -> Res.string.inbox_settled
    }

@Composable
private fun ChatListOptions(vm: MainViewModel, onActivity: () -> Unit, loading: Boolean) {
    var open by remember { mutableStateOf(false) }
    val prefs by vm.prefs.collectAsState()
    val grouped = vm.settings.collectAsState().value.groupChats
    val label = stringResource(Res.string.desktop_chat_list_options)
    val accent = LocalAccent.current.soft
    Box {
        HoverLabel(label) {
            PlainIconButton(
                Icons.Rounded.MoreHoriz,
                label,
                { open = true },
                iconSize = 21.dp,
                tint = if (vm.screen == Screen.Activity) accent else Palette.Icon,
            )
        }
        GlassDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.group_chats), color = Palette.TextPrimary) },
                trailingIcon = { DudanSwitch(grouped) },
                onClick = { open = false; vm.update { setGroupChats(!grouped) } },
                modifier = Modifier.semantics { role = Role.Switch; toggleableState = ToggleableState(grouped) },
            )
            if (grouped) MenuEntry(Icons.Outlined.CreateNewFolder, stringResource(Res.string.group_new)) { open = false; vm.groupEdit = GroupEdit(null) }
            HorizontalDivider(color = Palette.Hairline)
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.desktop_refresh)) },
                enabled = !loading,
                leadingIcon = { Icon(Icons.Rounded.Refresh, null) },
                onClick = { open = false; vm.refreshChats() },
            )
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.activity), color = Palette.TextPrimary) },
                onClick = { open = false; onActivity() },
            )
            HorizontalDivider(color = Palette.Hairline)
            Text(
                stringResource(Res.string.desktop_sort),
                Modifier.padding(start = 12.dp, top = 12.dp),
                style = MaterialTheme.typography.labelMedium,
                color = Palette.TextSecondary,
            )
            listOf(
                ThreadSort.Activity to Res.string.desktop_sort_activity,
                ThreadSort.Created to Res.string.desktop_sort_created,
                ThreadSort.Title to Res.string.desktop_sort_title,
            ).forEach { (sort, name) ->
                DropdownMenuItem(
                    text = { Text(stringResource(name), color = Palette.TextPrimary) },
                    trailingIcon = { if (sort == prefs.threadSort) Icon(Icons.Rounded.Check, null, tint = accent, modifier = Modifier.size(18.dp)) },
                    onClick = { open = false; vm.update { setThreadSort(sort) } },
                )
            }
        }
    }
}

/** Names the open list and leads back to the inbox. */
@Composable
private fun FolderHeading(group: ChatGroup, onBack: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClickLabel = stringResource(Res.string.inbox_name), onClick = onBack)
            .semantics { heading() }
            .heightIn(min = 44.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(Icons.AutoMirrored.Rounded.ArrowBack, null, Modifier.size(19.dp), tint = Palette.Icon)
        Text(stringResource(group.label), style = MaterialTheme.typography.labelLarge, color = Palette.TextSecondary)
    }
}

/**
 * The way to a list beside the inbox: how many chats it holds and whether one is new. Its place never changes.
 * While chats run, the ring moves, and one that waits for the user says so, since its own row is out of sight.
 */
@Composable
private fun Folder(group: ChatGroup, rows: List<ChatRow>, open: Boolean, approval: Boolean, onClick: () -> Unit) {
    val accent = LocalAccent.current.soft
    val unreadLabel = stringResource(Res.string.activity_new)
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(if (open) accent.copy(alpha = .14f) else Color.Transparent)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { selected = open }
            .heightIn(min = 40.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(19.dp), contentAlignment = Alignment.Center) {
            if (group == ChatGroup.Working && rows.isNotEmpty()) CircularProgressIndicator(
                Modifier.size(16.dp), color = if (approval) Accent.Amber.soft else accent, strokeWidth = 2.dp,
            ) else Icon(
                when (group) {
                    ChatGroup.Working -> Icons.Outlined.Pending
                    ChatGroup.Snoozed -> Icons.Outlined.Snooze
                    else -> Icons.Rounded.Check
                },
                null,
                tint = if (open) accent else Palette.Icon,
            )
        }
        Text(stringResource(group.label), style = MaterialTheme.typography.titleSmall, color = if (open) accent else Palette.TextPrimary, maxLines = 1)
        Text(
            if (approval) stringResource(Res.string.activity_approval) else "",
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = Accent.Amber.soft,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (rows.any { it.unread }) Box(
            Modifier.size(8.dp).clip(CircleShape).background(accent).semantics { contentDescription = unreadLabel },
        )
        Text(rows.size.toString(), style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
    }
}

/**
 * A group, the chats without one, or the scheduled tasks. Closed, it says how many chats it holds and whether one is new.
 * With [onEdit], a right-click or Shift+F10 opens a menu to change the group.
 */
@Composable
private fun SectionHeading(section: ChatSection<ChatRow>, open: Boolean, onEdit: (() -> Unit)?, onClick: () -> Unit) {
    val unreadLabel = stringResource(Res.string.activity_new)
    val edit = stringResource(Res.string.group_edit)
    var menu by remember { mutableStateOf(false) }
    if (onEdit != null) GlassDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
        MenuEntry(Icons.Outlined.DriveFileRenameOutline, edit) { menu = false; onEdit() }
    }
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .then(if (onEdit == null) Modifier else Modifier.contextMenu { menu = true }
                .semantics { customActions = listOf(CustomAccessibilityAction(edit) { onEdit(); true }) })
            .clickable(
                role = Role.Button,
                onClickLabel = stringResource(if (open) Res.string.action_collapse else Res.string.action_expand),
                onClick = onClick,
            )
            .semantics { heading() }
            // The space goes above the title, so it reads with the chats under it.
            .heightIn(min = 44.dp).padding(start = 12.dp, top = 12.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            when (section.kind) {
                ChatSection.Kind.Project -> section.project.orEmpty()
                ChatSection.Kind.Other -> stringResource(Res.string.inbox_other)
                ChatSection.Kind.Scheduled -> stringResource(Res.string.scheduled_tasks)
            },
            Modifier.weight(1f),
            style = MaterialTheme.typography.labelLarge,
            color = Palette.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!open) {
            if (section.rows.any { it.unread }) Box(
                Modifier.size(8.dp).clip(CircleShape).background(LocalAccent.current.soft)
                    .semantics { contentDescription = unreadLabel },
            )
            Text(section.rows.size.toString(), style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
        }
        Chevron(open)
    }
}

@Composable
private fun Chevron(open: Boolean) {
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
    val angle by animateFloatAsState(if (open) direction * 90f else 0f, tween(200), label = "Section arrow")
    Icon(
        Icons.AutoMirrored.Rounded.KeyboardArrowRight,
        null,
        tint = Palette.TextTertiary,
        modifier = Modifier.size(18.dp).rotate(angle),
    )
}

/** Opens a row's menu on a right-click or Shift+F10. */
@OptIn(ExperimentalComposeUiApi::class)
private fun Modifier.contextMenu(open: () -> Unit) = this
    .onPreviewKeyEvent {
        if (it.type == KeyEventType.KeyDown && it.key == Key.F10 && it.isShiftPressed) {
            open()
            true
        } else false
    }
    .onPointerEvent(PointerEventType.Press) { if (it.buttons.isSecondaryPressed) open() }

/** The name every list shows. A chat that opens with just a greeting looks up what it is about once it is on screen. */
@Composable
internal fun chatName(vm: MainViewModel, session: SessionSummary): String {
    val subjects by vm.engine.subjects.collectAsState()
    LaunchedEffect(session) { vm.engine.findSubject(session) }
    val found = subjects[session.id].takeIf { session.needsSubject }
    return (found ?: session.chatTitle).ifBlank { stringResource(Res.string.untitled_chat) }
}

/**
 * One chat with its title, and its status while it works or is snoozed.
 * Unread chats wear an accent dot and heavier title; right-click or Shift+F10 opens its menu.
 */
@Composable
private fun ChatRowItem(
    vm: MainViewModel,
    row: ChatRow,
    showSchedule: Boolean,
    selected: Boolean,
    now: Long,
    onClick: () -> Unit,
) {
    val session = row.session
    val marks by vm.marks.current.collectAsState()
    val mark = marks.of(session.id)
    val work by vm.work.collectAsState()
    val live = work[session.id]
    var menu by remember { mutableStateOf(false) }
    val accent = LocalAccent.current.soft
    val title = chatName(vm, session)
    val status = statusLine(row, live?.state, now)
    val unreadLabel = stringResource(Res.string.activity_new)
    val options = stringResource(Res.string.activity_options, title)
    Box {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 1.dp)
                .pane(RoundedCornerShape(16.dp), if (selected) accent.copy(alpha = .14f) else Color.Transparent)
                .contextMenu { menu = true }
                .clickable(role = Role.Button, onClick = onClick)
                .semantics {
                    this.selected = selected
                    customActions = listOf(CustomAccessibilityAction(options) { menu = true; true })
                }
                .heightIn(min = 44.dp)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 16.sp,
                        lineHeight = 22.sp,
                        fontWeight = if (row.unread) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = if (selected) accent else Palette.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (status != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        if (row.activity != null) {
                            CircularProgressIndicator(strokeWidth = 1.5.dp, color = accent, modifier = Modifier.size(10.dp))
                        }
                        Text(
                            status,
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
                            color = when {
                                live?.state == WorkState.Approval -> Accent.Amber.soft
                                row.activity != null -> accent
                                else -> Palette.TextSecondary
                            },
                            maxLines = if (row.snoozedUntil != null) 2 else 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            if (row.unread) Box(
                Modifier.size(8.dp).clip(CircleShape).background(accent)
                    .semantics { contentDescription = unreadLabel },
            )
            MarkIcons(mark)
            if (showSchedule && session.jobId != null) {
                Icon(Icons.Outlined.Schedule, contentDescription = stringResource(Res.string.session_scheduled_task), tint = Palette.TextSecondary, modifier = Modifier.size(16.dp))
            }
            if (session.pinned && !session.mainChat) {
                Icon(Icons.Outlined.PushPin, contentDescription = stringResource(Res.string.pin), tint = Palette.TextSecondary, modifier = Modifier.size(16.dp))
            }
        }
        ChatMenu(vm, session, expanded = menu, onDismiss = { menu = false })
    }
}

/** What the second line says: what the chat is doing while it works, or when a snooze ends. */
@Composable
private fun statusLine(row: ChatRow, workState: WorkState?, now: Long): String? {
    val activity = row.activity
    if (activity != null || workState != null) {
        return when (workState) {
            WorkState.Approval -> stringResource(Res.string.activity_approval)
            WorkState.Reconnecting -> stringResource(Res.string.activity_reconnecting)
            WorkState.Stopping -> stringResource(Res.string.status_stopping)
            WorkState.Running -> stringResource(Res.string.activity_running)
            WorkState.Background -> stringResource(Res.string.activity_background)
            null -> {
                val running = if (now - (activity?.since ?: now) < 60_000) stringResource(Res.string.desktop_time_now)
                else ChatTimes.running(activity?.since ?: now, now)
                if (activity?.turn == true) stringResource(Res.string.desktop_running, running)
                else stringResource(Res.string.desktop_status_background, running)
            }
        }
    }
    row.snoozedUntil?.let { return stringResource(Res.string.desktop_until, snoozeTime(it, now)) }
    return null
}

private enum class MenuPage { Main, Snooze, Group }

/**
 * A chat's menu, from a right click on its row or from the chat's own ⋯:
 * settle, snooze, move to a group, save/mute, copy thread link, pin, read state, rename, delete.
 */
@Composable
fun ChatMenu(
    vm: MainViewModel,
    session: SessionSummary?,
    expanded: Boolean,
    onDismiss: () -> Unit,
    deleteId: String? = session?.id,
    onChatFiles: (() -> Unit)? = null,
) {
    var page by remember { mutableStateOf(MenuPage.Main) }
    var renaming by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val groups by vm.allChats.collectAsState()
    val marks by vm.marks.current.collectAsState()
    val now by vm.now.collectAsState()
    val row = session?.let { groups.row(it.id) }
    val mark = session?.let { marks.of(it.id) }
    fun close() {
        onDismiss()
        page = MenuPage.Main
    }
    GlassDropdownMenu(expanded = expanded, onDismissRequest = ::close) {
        when (page) {
            MenuPage.Main -> {
                if (onChatFiles != null) {
                    MenuEntry(Icons.Outlined.FolderOpen, stringResource(Res.string.library_title)) { close(); onChatFiles() }
                }
                if (session != null) {
                    if (!session.mainChat && row?.activity == null) {
                        if (row?.group == ChatGroup.Settled) {
                            MenuEntry(Icons.Outlined.Inbox, stringResource(Res.string.desktop_reopen)) { close(); vm.unsettle(session.id) }
                        } else {
                            MenuEntry(Icons.Outlined.TaskAlt, stringResource(Res.string.desktop_settle)) { close(); vm.settle(session.id) }
                        }
                        if (row?.group == ChatGroup.Snoozed) {
                            MenuEntry(Icons.Outlined.Snooze, stringResource(Res.string.desktop_unsnooze)) { close(); vm.unsnooze(session.id) }
                        } else {
                            MenuEntry(Icons.Outlined.Snooze, stringResource(Res.string.desktop_snooze), more = true) { page = MenuPage.Snooze }
                        }
                    }
                    if (session.canFile && vm.settings.collectAsState().value.groupChats) {
                        MenuEntry(Icons.Outlined.Folder, stringResource(Res.string.group_move), more = true) { page = MenuPage.Group }
                    }
                    MenuEntry(
                        if (mark?.saved == true) Icons.Outlined.Bookmark else Icons.Outlined.BookmarkBorder,
                        stringResource(if (mark?.saved == true) Res.string.activity_unsave else Res.string.activity_save),
                    ) { close(); vm.toggleSaved(session.id, session.chatTitle) }
                    MenuEntry(
                        if (mark?.muted == true) Icons.Outlined.Notifications else Icons.Outlined.NotificationsOff,
                        stringResource(if (mark?.muted == true) Res.string.activity_unmute else Res.string.activity_mute),
                    ) { close(); vm.toggleMuted(session.id, session.chatTitle) }
                    if (row?.unread == true) {
                        MenuEntry(Icons.Outlined.MarkChatRead, stringResource(Res.string.desktop_mark_read)) { close(); vm.markRead(session.id) }
                    } else {
                        MenuEntry(Icons.Outlined.MarkChatUnread, stringResource(Res.string.desktop_mark_unread)) { close(); vm.markUnread(session.id, session.chatTitle) }
                    }
                    ThreadLinks.url(session.id)?.let { url ->
                        MenuEntry(Icons.Outlined.Link, stringResource(Res.string.copy_thread_link)) {
                            close()
                            copyToClipboard(url)
                            vm.notify(Res.string.thread_link_copied)
                        }
                    }
                    if (session.canFile) {
                        MenuEntry(Icons.Outlined.PushPin, stringResource(if (session.pinned) Res.string.unpin else Res.string.pin)) {
                            close()
                            vm.setPinned(session.id, !session.pinned)
                        }
                        MenuEntry(Icons.Outlined.DriveFileRenameOutline, stringResource(Res.string.rename)) { close(); renaming = true }
                    }
                }
                if (deleteId != null && session?.mainChat != true) {
                    MenuEntry(Icons.Outlined.Delete, stringResource(Res.string.delete)) { close(); confirmDelete = true }
                }
            }
            MenuPage.Group -> if (session?.canFile == true) {
                val filing = remember(marks) { vm.filing() }
                val current = filing.of(session.id)
                @Composable
                fun choice(name: String?, label: String) = DropdownMenuItem(
                    text = { Text(label, color = Palette.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    trailingIcon = {
                        if (name.equals(current, ignoreCase = true)) Icon(Icons.Rounded.Check, null, tint = LocalAccent.current.soft, modifier = Modifier.size(18.dp))
                    },
                    onClick = { close(); vm.moveToGroup(session.id, name, label) },
                )
                filing.names.forEach { choice(it, it) }
                // Without a group, the result of a scheduled task goes back to the other ones.
                choice(null, stringResource(if (session.jobId != null) Res.string.scheduled_tasks else Res.string.inbox_other))
                HorizontalDivider(color = Palette.Hairline)
                MenuEntry(Icons.Outlined.CreateNewFolder, stringResource(Res.string.group_new)) { close(); vm.groupEdit = GroupEdit(null, session.id) }
            }
            MenuPage.Snooze -> if (session != null && !session.mainChat) {
                listOf(
                    SnoozeOption.OneHour to Res.string.desktop_snooze_hour,
                    SnoozeOption.ThreeHours to Res.string.desktop_snooze_three_hours,
                    SnoozeOption.Tomorrow to Res.string.desktop_snooze_tomorrow,
                    SnoozeOption.NextWeek to Res.string.desktop_snooze_next_week,
                ).forEach { (option, label) ->
                    GlassMenuItem(Icons.Outlined.Alarm, stringResource(label), snoozeTime(option.until(now), now)) {
                        close()
                        vm.snooze(session.id, option)
                    }
                }
            }
        }
    }
    if (renaming && session?.canFile == true) {
        RenameDialog(session.chatTitle, onDismiss = { renaming = false }, onConfirm = {
            renaming = false
            vm.renameSession(session.id, it)
        })
    }
    if (confirmDelete && deleteId != null && session?.mainChat != true) {
        GlassDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(Res.string.delete_chat_title)) },
            text = { Text(stringResource(Res.string.delete_chat_body, session?.chatTitle.orEmpty(), LocalHarness.current.name)) },
            confirmButton = { TextButton(onClick = { confirmDelete = false; vm.deleteSession(deleteId) }) { Text(stringResource(Res.string.delete)) } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(Res.string.cancel)) } },
        )
    }
}

@Composable
private fun MenuEntry(icon: ImageVector, label: String, more: Boolean = false, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(label, color = Palette.TextPrimary) },
        leadingIcon = { Icon(icon, null, tint = Palette.Icon) },
        trailingIcon = if (more) ({ Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = Palette.TextTertiary, modifier = Modifier.size(18.dp)) }) else null,
        onClick = onClick,
    )
}

/** When a snooze ends: "21:40" today, else "Thu 9:00". */
private fun snoozeTime(untilMs: Long, nowMs: Long): String {
    val zone = ZoneId.systemDefault()
    val until = Instant.ofEpochMilli(untilMs).atZone(zone)
    val sameDay = until.toLocalDate() == Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    return until.format(DateTimeFormatter.ofPattern(if (sameDay) "H:mm" else "EEE H:mm", Locale.getDefault()))
}

@Composable
fun RenameDialog(initial: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var value by remember { mutableStateOf(initial) }
    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.rename_chat)) },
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
            TextButton(onClick = { onConfirm(value.trim()) }, enabled = value.isNotBlank()) { Text(stringResource(Res.string.save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) } },
    )
}
