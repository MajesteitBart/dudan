package nl.bartvandermeeren.dudan.ui.extras

import androidx.compose.material.icons.outlined.Link
import nl.bartvandermeeren.dudan.ui.components.ThreadLinks
import nl.bartvandermeeren.dudan.ui.components.copyToClipboard
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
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
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.data.ActivityGroup
import nl.bartvandermeeren.dudan.data.ActivityRow
import nl.bartvandermeeren.dudan.data.Arrival
import nl.bartvandermeeren.dudan.data.ChatMark
import nl.bartvandermeeren.dudan.data.WorkState
import nl.bartvandermeeren.dudan.data.activityRows
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.LocalChatPanel
import nl.bartvandermeeren.dudan.ui.components.GlassDropdownMenu
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.components.pane
import nl.bartvandermeeren.dudan.ui.theme.Accent
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette

@Composable
internal fun ActivityLink(vm: MainViewModel, onClick: () -> Unit) {
    val work by vm.work.collectAsStateWithLifecycle()
    val waiting = work.count { it.value.state == WorkState.Approval }
    val sessions by vm.sessions.collectAsStateWithLifecycle()
    val unread = vm.marks.count { (id, mark) -> mark.unread != null && sessions.items.none { it.widgetOnly && it.id == id } }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp).heightIn(min = 52.dp)
            .pane(RoundedCornerShape(20.dp), Palette.Surface)
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.Inbox, null, tint = LocalAccent.current.soft)
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.activity), style = MaterialTheme.typography.titleMedium, color = Palette.TextPrimary)
            val summary = when {
                waiting > 0 -> stringResource(R.string.activity_waiting_count, waiting)
                unread > 0 -> stringResource(R.string.activity_new_count, unread)
                work.isNotEmpty() -> stringResource(R.string.activity_active_count, work.size)
                else -> null
            }
            if (summary != null) Text(summary, color = LocalAccent.current.soft, style = MaterialTheme.typography.bodyMedium)
        }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = Palette.TextSecondary)
    }
}

@Composable
internal fun MarkIcons(mark: ChatMark?) {
    if (mark?.priority == true) Icon(Icons.Rounded.Star, stringResource(R.string.widget_priority),
        tint = Accent.Amber.soft, modifier = Modifier.size(20.dp))
    if (mark?.saved == true) Icon(Icons.Outlined.Bookmark, stringResource(R.string.activity_saved),
        tint = LocalAccent.current.soft, modifier = Modifier.size(20.dp))
    if (mark?.muted == true) Icon(Icons.Outlined.NotificationsOff, stringResource(R.string.activity_muted),
        tint = Palette.TextSecondary, modifier = Modifier.size(20.dp))
}

@Composable
internal fun ChatMarkMenu(vm: MainViewModel, id: String, title: String, close: () -> Unit) {
    val mark = vm.marks[id] ?: ChatMark()
    DropdownMenuItem(
        text = { Text(stringResource(if (mark.priority) R.string.widget_remove_priority else R.string.widget_add_priority)) },
        leadingIcon = { Icon(Icons.Rounded.Star, null, tint = if (mark.priority) Accent.Amber.soft else Palette.Icon) },
        onClick = {
            close()
            vm.changeMark(id, title) { it.copy(priorityUntil = if (mark.priority) null else Long.MAX_VALUE) }
        },
    )
    ThreadLinks.url(id)?.let { url ->
        val context = androidx.compose.ui.platform.LocalContext.current
        val label = stringResource(R.string.copy_thread_link)
        DropdownMenuItem(
            text = { Text(label) },
            leadingIcon = { Icon(Icons.Outlined.Link, null) },
            onClick = {
                close()
                copyToClipboard(context, url, label)
                // Android 13 and later show their own clipboard confirmation.
                if (android.os.Build.VERSION.SDK_INT < 33) {
                    android.widget.Toast.makeText(context, R.string.thread_link_copied, android.widget.Toast.LENGTH_SHORT).show()
                }
            },
        )
    }
    DropdownMenuItem(
        text = { Text(stringResource(if (mark.saved) R.string.activity_unsave else R.string.activity_save)) },
        leadingIcon = { Icon(if (mark.saved) Icons.Outlined.Bookmark else Icons.Outlined.BookmarkBorder, null) },
        onClick = {
            close()
            vm.changeMark(id, title) { it.copy(saved = !mark.saved, changed = if (it.unread == null) System.currentTimeMillis() else it.changed) }
        },
    )
    DropdownMenuItem(
        text = { Text(stringResource(if (mark.muted) R.string.activity_unmute else R.string.activity_mute)) },
        leadingIcon = { Icon(if (mark.muted) Icons.Outlined.Notifications else Icons.Outlined.NotificationsOff, null) },
        onClick = { close(); vm.changeMark(id, title) { it.copy(muted = !mark.muted) } },
    )
    if (mark.unread != null) DropdownMenuItem(
        text = { Text(stringResource(R.string.activity_read)) },
        leadingIcon = { Icon(Icons.Outlined.CheckCircle, null) },
        onClick = { close(); vm.markRead(id, mark.changed) },
    )
}

private val ActivityGroup.label get() = when (this) {
    ActivityGroup.NeedsYou -> R.string.activity_needs_you
    ActivityGroup.InProgress -> R.string.activity_progress
    ActivityGroup.New -> R.string.activity_new
    ActivityGroup.Saved -> R.string.activity_saved
}

@Composable
internal fun ActivityScreen(vm: MainViewModel, onBack: () -> Unit) {
    val sessions by vm.sessions.collectAsStateWithLifecycle()
    val work by vm.work.collectAsStateWithLifecycle()
    val marks = vm.marks
    val groups = remember(sessions.items, marks, work) {
        activityRows(sessions.items, marks, work).groupBy { it.group }
    }
    LaunchedEffect(Unit) { if (!sessions.loading) vm.refreshSessions() }
    var filter by rememberSaveable { mutableStateOf<ActivityGroup?>(null) }
    val active = if (LocalChatPanel.current != null) filter else null
    ScreenFrame(stringResource(R.string.activity), onBack, sidebar = {
        LazyColumn {
            item {
                DirectoryRow(stringResource(R.string.browse_all), active == null, count = groups.values.sumOf { it.size }) { filter = null }
            }
            ActivityGroup.entries.forEach { group ->
                item { DirectoryRow(stringResource(group.label), active == group, count = groups[group].orEmpty().size) { filter = group } }
            }
        }
    }, action = {
        if (sessions.loading) CircularProgressIndicator(Modifier.padding(12.dp).size(24.dp), strokeWidth = 2.dp)
        else PlainIconButton(Icons.Rounded.Refresh, stringResource(R.string.activity_refresh), onClick = vm::refreshSessions)
    }) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
            if (sessions.error != null) item {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 10.dp)) {
                    Text(stringResource(R.string.activity_offline), color = Palette.Danger, style = MaterialTheme.typography.bodyLarge)
                    TextButton(onClick = vm::refreshSessions, enabled = !sessions.loading) { Text(stringResource(R.string.action_retry)) }
                }
            }
            if (active != null && groups[active].isNullOrEmpty() && sessions.error == null && !sessions.loading) item {
                Text(stringResource(R.string.browse_empty), Modifier.padding(22.dp), color = Palette.TextSecondary)
            } else if (groups.isEmpty() && sessions.error == null && !sessions.loading) item {
                Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.activity_empty), style = MaterialTheme.typography.titleMedium, color = Palette.TextPrimary)
                    Text(stringResource(R.string.activity_hint), style = MaterialTheme.typography.bodyLarge, color = Palette.TextSecondary)
                }
            }
            groups.forEach { (group, rows) ->
                if (active != null && group != active) return@forEach
                item {
                    Text(stringResource(group.label), Modifier.padding(start = 32.dp, end = 16.dp, top = 16.dp, bottom = 8.dp)
                        .semantics { heading() }, color = LocalAccent.current.soft, style = MaterialTheme.typography.labelLarge)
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
    }
}

@Composable
private fun ActivityItem(vm: MainViewModel, row: ActivityRow) {
    val title = row.title.ifBlank { stringResource(R.string.untitled_chat) }
    val status = when (row.work?.state) {
        WorkState.Approval -> R.string.activity_approval
        WorkState.Reconnecting -> R.string.activity_reconnecting
        WorkState.Stopping -> R.string.status_stopping
        WorkState.Running -> R.string.activity_running
        WorkState.Background -> R.string.activity_background
        null -> when (row.mark.unread) {
            Arrival.Scheduled -> R.string.activity_scheduled
            Arrival.Background -> R.string.activity_result
            Arrival.Reply -> R.string.activity_reply
            null -> null
        }
    }
    Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).heightIn(min = 60.dp).clickable(role = Role.Button) { vm.openSession(row.id) }
                .padding(start = 20.dp, end = 6.dp, top = 12.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            val icon = when (row.group) {
                ActivityGroup.NeedsYou -> Icons.Outlined.Shield
                ActivityGroup.InProgress -> Icons.Outlined.Schedule
                ActivityGroup.New -> Icons.Outlined.Inbox
                ActivityGroup.Saved -> Icons.Outlined.Bookmark
            }
            BrowseBadge(icon, when (row.group) {
                ActivityGroup.NeedsYou -> BrowseOrange
                ActivityGroup.InProgress -> BrowseBlue
                ActivityGroup.New -> BrowseGreen
                ActivityGroup.Saved -> BrowseViolet
            })
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = Palette.TextPrimary, maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (status != null) Text(stringResource(status), style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
            }
            MarkIcons(if (row.group == ActivityGroup.Saved) row.mark.copy(saved = false) else row.mark)
        }
        Box {
            var open by remember { mutableStateOf(false) }
            PlainIconButton(Icons.Rounded.MoreHoriz, stringResource(R.string.activity_options, title), onClick = { open = true })
            GlassDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                ChatMarkMenu(vm, row.id, row.title) { open = false }
            }
        }
    }
}
