package nl.bartvandermeeren.dudan.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Alarm
import androidx.compose.material.icons.outlined.Bookmark
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.MarkChatRead
import androidx.compose.material.icons.outlined.MarkChatUnread
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.NotificationsOff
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
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import nl.bartvandermeeren.dudan.chat.SidebarPreviews
import nl.bartvandermeeren.dudan.data.SessionSummary
import nl.bartvandermeeren.dudan.desktop.ChatGroup
import nl.bartvandermeeren.dudan.desktop.ChatRow
import nl.bartvandermeeren.dudan.desktop.ChatTimes
import nl.bartvandermeeren.dudan.desktop.SnoozeOption
import nl.bartvandermeeren.dudan.desktop.ThreadSort
import nl.bartvandermeeren.dudan.desktop.WorkState
import nl.bartvandermeeren.dudan.desktop.chatPreview
import nl.bartvandermeeren.dudan.desktop.chatTitle
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.Destination
import nl.bartvandermeeren.dudan.ui.DestinationTabs
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.components.DudanMark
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

/** The Fold sidebar: active threads, pinned Snoozed & Settled folders, and bottom section tools. */
@Composable
fun Sidebar(
    previews: SidebarPreviews,
    docked: Boolean,
    vm: MainViewModel,
    onChats: () -> Unit,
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
    val filter = vm.chatFilter
    val shown = vm.visibleGroups("")
    val accent = LocalAccent.current.soft

    Column(modifier.fillMaxHeight().background(Palette.Background)) {
        SidebarHeader(
            docked = docked,
            onChats = {
                vm.chatFilter = null
                vm.expandedFolder = null
                onChats()
            },
            onSearch = onSearch,
            filterMenu = {
                if (docked) {
                    val label = stringResource(Res.string.desktop_refresh)
                    HoverLabel(label) {
                        Box(
                            Modifier.size(44.dp).clip(CircleShape)
                                .clickable(enabled = !sessions.loading, role = Role.Button, onClick = vm::refreshChats)
                                .semantics { contentDescription = label },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (sessions.loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = accent)
                            else Icon(Icons.Rounded.Refresh, null, tint = Palette.Icon, modifier = Modifier.size(21.dp))
                        }
                    }
                } else if (sessions.loading) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = accent)
                }
                FilterButton(vm, onActivity = onActivity)
            },
        )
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
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val pinned = filter == null && maxHeight >= 240.dp
            val pinWork = pinned && groups.working.isNotEmpty() && maxHeight >= 420.dp
            val workLimit = if (pinWork) minOf(maxHeight * .35f, maxHeight - 300.dp) else 0.dp
            val folderLimit = minOf(maxHeight * .48f, (maxHeight - 184.dp - workLimit).coerceAtLeast(0.dp))
            val mainGroups = shown.filterTo(mutableSetOf()) {
                !pinned || it == ChatGroup.Active || (it == ChatGroup.Working && !pinWork)
            }
            val mainRows = groups.visible(mainGroups)
            val list = rememberLazyListState()
            LaunchedEffect(filter) { list.scrollToItem(0) }
            LaunchedEffect(currentId) {
                val index = mainRows.indexOfFirst { it.session.id == currentId }
                if (index >= 0 && list.layoutInfo.visibleItemsInfo.none { it.key == currentId }) {
                    list.scrollToItem(index)
                }
            }
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f)) {
                    LazyColumn(
                        state = list,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    ) {
                        ChatGroup.entries.forEach { group ->
                            if (filter != null && filter != group) return@forEach
                            val rows = groups.rows(group)
                            val working = group == ChatGroup.Working
                            if (working && (rows.isEmpty() || pinWork)) return@forEach
                            if (pinned && group != ChatGroup.Active && !working) return@forEach
                            if (filter != null || working || (group == ChatGroup.Active && groups.working.isNotEmpty())) {
                                item(key = "group:$group") { GroupHeading(group, rows.size) }
                            } else if (group != ChatGroup.Active) {
                                item(key = "group:$group") { Folder(vm, group, rows.size) }
                            }
                            if (group in shown) chatRows(vm, previews, rows, currentId, docked, now, onOpenSession)
                        }
                        if (mainRows.isEmpty() && sessions.loadedOnce && !sessions.loading && sessions.error == null) {
                            item {
                                Text(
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
                            }
                        }
                    }
                    VerticalScrollbar(rememberScrollbarAdapter(list), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                }
                if (pinned) {
                    Column(Modifier.padding(horizontal = 12.dp)) {
                        for (group in listOf(ChatGroup.Working, ChatGroup.Snoozed, ChatGroup.Settled)) {
                            val working = group == ChatGroup.Working
                            if (working && !pinWork) continue
                            val rows = groups.rows(group)
                            if (working) GroupHeading(group, rows.size) else Folder(vm, group, rows.size)
                            key(group) {
                                AnimatedVisibility(
                                    visible = working || vm.expandedFolder == group,
                                    enter = expandVertically(tween(230), expandFrom = Alignment.Top) + fadeIn(tween(180)),
                                    exit = shrinkVertically(tween(190), shrinkTowards = Alignment.Top) + fadeOut(tween(145)),
                                ) {
                                    val folderState = rememberLazyListState()
                                    LaunchedEffect(currentId) {
                                        val index = rows.indexOfFirst { it.session.id == currentId }
                                        if (index >= 0 && folderState.layoutInfo.visibleItemsInfo.none { it.key == currentId }) {
                                            folderState.scrollToItem(index)
                                        }
                                    }
                                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = if (working) workLimit - 44.dp else folderLimit), state = folderState) {
                                        if (rows.isEmpty()) item {
                                            Text(
                                                stringResource(Res.string.inbox_empty_folder),
                                                Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = Palette.TextSecondary,
                                            )
                                        }
                                        chatRows(vm, previews, rows, currentId, docked, now, onOpenSession)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (docked) SidebarTools(vm.screen, onNewChat, navigate)
    }
}

private fun LazyListScope.chatRows(
    vm: MainViewModel,
    previews: SidebarPreviews,
    rows: List<ChatRow>,
    currentId: String,
    docked: Boolean,
    now: Long,
    onOpenSession: (String) -> Unit,
) {
    items(rows, key = { it.session.id }) { row ->
        ChatRowItem(
            previews = previews,
            vm = vm,
            row = row,
            selected = row.session.id == currentId && (!docked || vm.screen == Screen.Chat),
            now = now,
            onClick = { onOpenSession(row.session.id) },
        )
    }
}

@Composable
internal fun SidebarHeader(
    docked: Boolean,
    onChats: () -> Unit,
    onSearch: (() -> Unit)?,
    filterMenu: (@Composable () -> Unit)? = null,
) {
    val chromeEnd = if (docked) 0.dp else LocalWindowChrome.current.controlsWidth
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp)
            .padding(start = if (docked) 10.dp else 20.dp, end = 6.dp + chromeEnd),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val chats = stringResource(Res.string.inbox_title)
        if (docked) {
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
            Spacer(Modifier.weight(1f).heightIn(min = 52.dp).windowDragRegion())
            filterMenu?.invoke()
        } else {
            Box(Modifier.weight(1f).heightIn(min = 52.dp).windowDragRegion(), contentAlignment = Alignment.CenterStart) {
                Text(
                    chats,
                    Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = Palette.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (onSearch != null) {
            val search = stringResource(Res.string.search_chats)
            HoverLabel(search) {
                PlainIconButton(Icons.Rounded.Search, search, onClick = onSearch, iconSize = 22.dp, tint = Palette.Icon)
            }
        }
        if (!docked) filterMenu?.invoke()
    }
}

@Composable
internal fun SidebarTools(screen: Screen, onNewChat: () -> Unit, navigate: (Screen) -> Unit) {
    DestinationTabs(Destination.entries.firstOrNull { it.matches(screen) }, onNewChat, navigate)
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
private fun FilterButton(vm: MainViewModel, onActivity: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val prefs by vm.prefs.collectAsState()
    val label = stringResource(Res.string.inbox_filter)
    val accent = LocalAccent.current.soft
    Box {
        HoverLabel(label) {
            PlainIconButton(
                Icons.Outlined.FilterList,
                label,
                { open = true },
                iconSize = 21.dp,
                tint = if (vm.screen == Screen.Activity || vm.chatFilter != null) accent else Palette.Icon,
            )
        }
        GlassDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.activity), color = Palette.TextPrimary) },
                onClick = { open = false; onActivity() },
            )
            listOf(null, ChatGroup.Active, ChatGroup.Snoozed, ChatGroup.Settled).forEach { group ->
                DropdownMenuItem(
                    text = { Text(stringResource(group?.label ?: Res.string.inbox_open_all), color = Palette.TextPrimary) },
                    trailingIcon = { if (group == vm.chatFilter) Icon(Icons.Rounded.Check, null, tint = accent, modifier = Modifier.size(18.dp)) },
                    onClick = { vm.chatFilter = group; vm.expandedFolder = null; open = false },
                )
            }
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

@Composable
private fun GroupHeading(group: ChatGroup, count: Int) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 8.dp).semantics { heading() },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(group.label), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = Palette.TextSecondary)
        Text(count.toString(), style = MaterialTheme.typography.bodyMedium, color = LocalAccent.current.soft)
    }
}

@Composable
private fun Folder(vm: MainViewModel, group: ChatGroup, count: Int) {
    val open = vm.expandedFolder == group
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button) { vm.expandedFolder = if (open) null else group }
            .semantics { selected = open }
            .heightIn(min = 52.dp).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            if (group == ChatGroup.Snoozed) Icons.Outlined.Schedule else Icons.Rounded.Check,
            null,
            Modifier.size(19.dp),
            tint = Palette.Icon,
        )
        Text(stringResource(group.label), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = Palette.TextPrimary)
        Text(count.toString(), style = MaterialTheme.typography.bodyMedium, color = LocalAccent.current.soft)
        val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
        val angle by animateFloatAsState(if (open) direction * 90f else 0f, tween(200), label = "Folder arrow")
        Icon(
            Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            null,
            tint = Palette.TextSecondary,
            modifier = Modifier.size(18.dp).rotate(angle),
        )
    }
}

/**
 * One chat with its title and status or preview.
 * Unread chats wear an accent dot and heavier title; right-click or Shift+F10 opens its menu.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun ChatRowItem(vm: MainViewModel, previews: SidebarPreviews, row: ChatRow, selected: Boolean, now: Long, onClick: () -> Unit) {
    val session = row.session
    val marks by vm.marks.current.collectAsState()
    val mark = marks.of(session.id)
    val work by vm.work.collectAsState()
    val live = work[session.id]
    var menu by remember { mutableStateOf(false) }
    val accent = LocalAccent.current.soft
    val title = session.chatTitle.ifBlank { stringResource(Res.string.untitled_chat) }
    val status = statusLine(row, live?.state, now) ?: run {
        val chat = if (selected || session.local) vm.engine.conversation(session.id).collectAsState().value else null
        key(previews, session.id) {
            produceState(previews.cached(session), session, chat?.messages) {
                value = previews.load(session, chat, session.chatPreview)
            }.value
        } ?: if (session.jobId != null) stringResource(Res.string.session_scheduled_task) else null
    }
    val unreadLabel = stringResource(Res.string.activity_new)
    val options = stringResource(Res.string.activity_options, title)
    Box {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 1.dp)
                .pane(RoundedCornerShape(16.dp), if (selected) accent.copy(alpha = .14f) else Color.Transparent)
                .onPreviewKeyEvent {
                    if (it.type == KeyEventType.KeyDown && it.key == Key.F10 && it.isShiftPressed) {
                        menu = true
                        true
                    } else false
                }
                .clickable(role = Role.Button, onClick = onClick)
                .semantics {
                    this.selected = selected
                    customActions = listOf(CustomAccessibilityAction(options) { menu = true; true })
                }
                .heightIn(min = 68.dp)
                .onPointerEvent(PointerEventType.Press) { if (it.buttons.isSecondaryPressed) menu = true }
                .padding(horizontal = 12.dp, vertical = 10.dp),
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
                    maxLines = if (status == null) 2 else 1,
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
                                row.activity != null || row.unread -> accent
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
            if (session.jobId != null) {
                Icon(Icons.Outlined.Schedule, contentDescription = stringResource(Res.string.session_scheduled_task), tint = Palette.TextSecondary, modifier = Modifier.size(16.dp))
            }
            if (session.pinned) {
                Icon(Icons.Outlined.PushPin, contentDescription = stringResource(Res.string.pin), tint = Palette.TextSecondary, modifier = Modifier.size(16.dp))
            }
        }
        ChatMenu(vm, session, expanded = menu, onDismiss = { menu = false })
    }
}

/** What the second line says: what the chat is doing while it works, snooze deadline, or preview. */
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

private enum class MenuPage { Main, Snooze }

/**
 * A chat's menu, from a right click on its row or from the chat's own ⋯:
 * settle, snooze, save/mute, copy thread link, pin, read state, rename, delete.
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
                    if (row?.activity == null) {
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
                    MenuEntry(Icons.Outlined.PushPin, stringResource(if (session.pinned) Res.string.unpin else Res.string.pin)) {
                        close()
                        vm.setPinned(session.id, !session.pinned)
                    }
                    MenuEntry(Icons.Outlined.DriveFileRenameOutline, stringResource(Res.string.rename)) { close(); renaming = true }
                }
                if (deleteId != null) {
                    MenuEntry(Icons.Outlined.Delete, stringResource(Res.string.delete)) { close(); confirmDelete = true }
                }
            }
            MenuPage.Snooze -> if (session != null) {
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
    if (renaming && session != null) {
        RenameDialog(session.chatTitle, onDismiss = { renaming = false }, onConfirm = {
            renaming = false
            vm.renameSession(session.id, it)
        })
    }
    if (confirmDelete && deleteId != null) {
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
