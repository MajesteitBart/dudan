package nl.bartvandermeeren.dudan.ui.extras

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bookmark
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.desktop.ActivityGroup
import nl.bartvandermeeren.dudan.desktop.ActivityRow
import nl.bartvandermeeren.dudan.desktop.ChatMark
import nl.bartvandermeeren.dudan.desktop.WorkState
import nl.bartvandermeeren.dudan.desktop.activityRows
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.LocalChatPanel
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.components.GlassDropdownMenu
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun MarkIcons(mark: ChatMark?) {
    if (mark?.saved == true) Icon(
        Icons.Outlined.Bookmark,
        stringResource(Res.string.activity_saved),
        tint = LocalAccent.current.soft,
        modifier = Modifier.size(18.dp),
    )
    if (mark?.muted == true) Icon(
        Icons.Outlined.NotificationsOff,
        stringResource(Res.string.activity_muted),
        tint = Palette.TextSecondary,
        modifier = Modifier.size(18.dp),
    )
}

@Composable
internal fun ChatMarkMenu(vm: MainViewModel, id: String, title: String, unread: Boolean, close: () -> Unit) {
    val marks by vm.marks.current.collectAsState()
    val mark = marks.of(id)
    DropdownMenuItem(
        text = { Text(stringResource(if (mark.saved) Res.string.activity_unsave else Res.string.activity_save), color = Palette.TextPrimary) },
        leadingIcon = { Icon(if (mark.saved) Icons.Outlined.Bookmark else Icons.Outlined.BookmarkBorder, null, tint = Palette.Icon) },
        onClick = { close(); vm.toggleSaved(id, title) },
    )
    DropdownMenuItem(
        text = { Text(stringResource(if (mark.muted) Res.string.activity_unmute else Res.string.activity_mute), color = Palette.TextPrimary) },
        leadingIcon = { Icon(if (mark.muted) Icons.Outlined.Notifications else Icons.Outlined.NotificationsOff, null, tint = Palette.Icon) },
        onClick = { close(); vm.toggleMuted(id, title) },
    )
    if (unread) DropdownMenuItem(
        text = { Text(stringResource(Res.string.activity_read), color = Palette.TextPrimary) },
        leadingIcon = { Icon(Icons.Outlined.CheckCircle, null, tint = Palette.Icon) },
        onClick = { close(); vm.markRead(id) },
    )
}

private val ActivityGroup.label: StringResource
    get() = when (this) {
        ActivityGroup.NeedsYou -> Res.string.activity_needs_you
        ActivityGroup.InProgress -> Res.string.activity_progress
        ActivityGroup.New -> Res.string.activity_new
        ActivityGroup.Saved -> Res.string.activity_saved
    }

@Composable
internal fun ActivityScreen(vm: MainViewModel, onBack: () -> Unit) {
    val sessions by vm.sessions.collectAsState()
    val work by vm.work.collectAsState()
    val marks by vm.marks.current.collectAsState()
    val groups = remember(sessions.items, marks, work) {
        activityRows(sessions.items, marks, work).groupBy { it.group }
    }
    LaunchedEffect(Unit) { if (!sessions.loading) vm.refreshSessions() }
    var filter by remember { mutableStateOf<ActivityGroup?>(null) }
    val active = if (LocalChatPanel.current != null) filter else null
    ScreenFrame(
        stringResource(Res.string.activity),
        onBack,
        sidebar = {
            LazyColumn {
                item {
                    DirectoryRow(stringResource(Res.string.browse_all), active == null, count = groups.values.sumOf { it.size }) { filter = null }
                }
                ActivityGroup.entries.forEach { group ->
                    item {
                        DirectoryRow(stringResource(group.label), active == group, count = groups[group].orEmpty().size) { filter = group }
                    }
                }
            }
        },
        action = {
            if (sessions.loading) CircularProgressIndicator(Modifier.padding(12.dp).size(24.dp), strokeWidth = 2.dp)
            else PlainIconButton(Icons.Rounded.Refresh, stringResource(Res.string.activity_refresh), onClick = vm::refreshSessions)
        },
    ) {
        val state = rememberLazyListState()
        Box(Modifier.fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize(), state = state, contentPadding = PaddingValues(bottom = 16.dp)) {
                if (sessions.error != null) item {
                    Column(Modifier.padding(horizontal = 20.dp, vertical = 10.dp)) {
                        Text(stringResource(Res.string.activity_offline), color = Palette.Danger, style = MaterialTheme.typography.bodyLarge)
                        TextButton(onClick = vm::refreshSessions, enabled = !sessions.loading) { Text(stringResource(Res.string.action_retry)) }
                    }
                }
                if (active != null && groups[active].isNullOrEmpty() && sessions.error == null && !sessions.loading) item {
                    Text(stringResource(Res.string.browse_empty), Modifier.padding(22.dp), color = Palette.TextSecondary)
                } else if (groups.isEmpty() && sessions.error == null && !sessions.loading) item {
                    Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(Res.string.activity_empty), style = MaterialTheme.typography.titleMedium, color = Palette.TextPrimary)
                        Text(stringResource(Res.string.activity_hint), style = MaterialTheme.typography.bodyLarge, color = Palette.TextSecondary)
                    }
                }
                groups.forEach { (group, rows) ->
                    if (active != null && group != active) return@forEach
                    item {
                        Text(
                            stringResource(group.label),
                            Modifier.padding(start = 32.dp, end = 16.dp, top = 16.dp, bottom = 8.dp).semantics { heading() },
                            color = LocalAccent.current.soft,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    itemsIndexed(rows, key = { _, row -> row.id }) { i, row ->
                        val top = if (i == 0) 24.dp else 0.dp
                        val bottom = if (i == rows.lastIndex) 24.dp else 0.dp
                        Column(Modifier.listCard(RoundedCornerShape(top, top, bottom, bottom))) {
                            if (i > 0) HorizontalDivider(Modifier.padding(start = 68.dp, end = 16.dp), color = Palette.Hairline)
                            ActivityItem(vm, row)
                        }
                    }
                }
            }
            VerticalScrollbar(rememberScrollbarAdapter(state), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
        }
    }
}

@Composable
private fun ActivityItem(vm: MainViewModel, row: ActivityRow) {
    val title = row.title.ifBlank { stringResource(Res.string.untitled_chat) }
    val status = when (row.work?.state) {
        WorkState.Approval -> Res.string.activity_approval
        WorkState.Reconnecting -> Res.string.activity_reconnecting
        WorkState.Stopping -> Res.string.status_stopping
        WorkState.Running -> Res.string.activity_running
        WorkState.Background -> Res.string.activity_background
        null -> if (row.unread) Res.string.activity_reply else null
    }
    Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).heightIn(min = 60.dp).clickable(role = Role.Button) { vm.openSession(row.id) }
                .padding(start = 20.dp, end = 6.dp, top = 12.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val icon = when (row.group) {
                ActivityGroup.NeedsYou -> Icons.Outlined.Shield
                ActivityGroup.InProgress -> Icons.Outlined.Schedule
                ActivityGroup.New -> Icons.Outlined.Inbox
                ActivityGroup.Saved -> Icons.Outlined.Bookmark
            }
            BrowseBadge(
                icon,
                when (row.group) {
                    ActivityGroup.NeedsYou -> BrowseOrange
                    ActivityGroup.InProgress -> BrowseBlue
                    ActivityGroup.New -> BrowseGreen
                    ActivityGroup.Saved -> BrowseViolet
                },
            )
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = Palette.TextPrimary, maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (status != null) Text(stringResource(status), style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
            }
            MarkIcons(if (row.group == ActivityGroup.Saved) row.mark.copy(saved = false) else row.mark)
        }
        Box {
            var open by remember { mutableStateOf(false) }
            PlainIconButton(Icons.Rounded.MoreHoriz, stringResource(Res.string.activity_options, title), onClick = { open = true })
            GlassDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                ChatMarkMenu(vm, row.id, row.title, row.unread) { open = false }
            }
        }
    }
}
