package nl.bartvandermeeren.dudan.ui.chat

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.chat.ChatFiling
import nl.bartvandermeeren.dudan.chat.ChatTopics
import nl.bartvandermeeren.dudan.chat.matchesWords
import nl.bartvandermeeren.dudan.desktop.ChatGroup
import nl.bartvandermeeren.dudan.desktop.ChatRow
import nl.bartvandermeeren.dudan.desktop.chatPreview
import nl.bartvandermeeren.dudan.desktop.chatTitle
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.GroupEdit
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.components.GlassDialog
import nl.bartvandermeeren.dudan.ui.components.GlassSheet
import nl.bartvandermeeren.dudan.ui.extras.BrowseSearch
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource

/** Makes a group or changes one: its name and its chats. */
@Composable
internal fun GroupEditor(vm: MainViewModel, topics: ChatTopics) {
    val edit = vm.groupEdit ?: return
    key(edit) { Editor(vm, topics, edit) }
}

/** The name of a group the server fills comes from the server, so only its chats can change. */
@Composable
private fun Editor(vm: MainViewModel, topics: ChatTopics, edit: GroupEdit) {
    val group = edit.name
    val filing = remember { vm.filing() }
    val own = group == null || filing.own(group)
    val members = remember { group?.let(filing::members) ?: setOfNotNull(edit.chat) }
    // The list stays as it was when the sheet opened, so no row moves under the pointer.
    val rows = remember { groupChoices(vm, members) }
    var name by remember { mutableStateOf(group.orEmpty()) }
    var picked by remember { mutableStateOf(members) }
    var query by remember { mutableStateOf("") }
    val searchable = rows.size > 10
    var removing by remember { mutableStateOf(false) }
    val called = ChatFiling.name(name)
    fun close() { vm.groupEdit = null }
    GlassSheet(onDismiss = ::close) {
        Text(
            if (own) stringResource(if (group == null) Res.string.group_new else Res.string.group_edit) else group.orEmpty(),
            Modifier.padding(horizontal = 24.dp).semantics { heading() },
            style = MaterialTheme.typography.titleLarge,
            color = Palette.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (own) GroupName(name) { name = it }
        Text(
            stringResource(if (own) Res.string.group_pick else Res.string.group_automatic),
            Modifier.padding(start = 24.dp, end = 24.dp, top = if (own) 16.dp else 4.dp, bottom = 8.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = Palette.TextSecondary,
        )
        if (searchable) BrowseSearch(query, stringResource(Res.string.search_chats), inset = 24.dp) { query = it }
        val found = rows.filter { matchesWords(query.trim(), it.session.chatTitle, it.session.chatPreview, topics.cached(it.session)) }
        val list = rememberLazyListState()
        // With a search the sheet keeps its height, so the field stays put while the list gets shorter.
        Box(Modifier.weight(1f, fill = searchable)) {
            LazyColumn(state = list, contentPadding = PaddingValues(horizontal = 12.dp)) {
                if (found.isEmpty()) item {
                    Text(
                        stringResource(Res.string.no_results),
                        Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Palette.TextSecondary,
                    )
                }
                items(found, key = { it.session.id }) { row ->
                    val id = row.session.id
                    Choice(
                        topicTitle(vm, topics, row.session, open = false) ?: row.session.chatTitle.ifBlank { stringResource(Res.string.untitled_chat) },
                        filing.of(id)?.takeUnless { it.equals(group, ignoreCase = true) },
                        id in picked,
                    ) { picked = if (it) picked + id else picked - id }
                }
            }
            Box(Modifier.matchParentSize(), contentAlignment = Alignment.CenterEnd) {
                VerticalScrollbar(rememberScrollbarAdapter(list), Modifier.fillMaxHeight())
            }
        }
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (own && group != null) TextButton(onClick = { removing = true }) {
                Text(stringResource(Res.string.group_remove), color = Palette.Danger)
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = ::close) { Text(stringResource(Res.string.cancel)) }
            TextButton(enabled = !own || (called.isNotEmpty() && picked.isNotEmpty()), onClick = {
                close()
                vm.fileChats(filing.edit(group, if (own) called else group.orEmpty(), picked))
            }) { Text(stringResource(if (group == null) Res.string.group_create else Res.string.save)) }
        }
    }
    if (removing) GlassDialog(
        onDismissRequest = { removing = false },
        title = { Text(stringResource(Res.string.group_remove_title, group.orEmpty())) },
        text = { Text(stringResource(Res.string.group_remove_body)) },
        confirmButton = {
            TextButton(onClick = { close(); vm.fileChats(filing.edit(group, group.orEmpty(), emptySet())) }) {
                Text(stringResource(Res.string.group_remove), color = Palette.Danger)
            }
        },
        dismissButton = { TextButton(onClick = { removing = false }) { Text(stringResource(Res.string.cancel)) } },
    )
}

@Composable
private fun GroupName(name: String, onChange: (String) -> Unit) {
    val requester = remember { FocusRequester() }
    val label = stringResource(Res.string.group_name)
    LaunchedEffect(Unit) { requester.requestFocus() }
    OutlinedTextField(
        value = name,
        onValueChange = { onChange(it.take(ChatFiling.NAME_LENGTH)) },
        modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 12.dp).focusRequester(requester)
            .semantics { contentDescription = label },
        label = { Text(label) },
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
}

/** A chat to tick, with the group it would leave. */
@Composable
private fun Choice(title: String, elsewhere: String?, picked: Boolean, onChange: (Boolean) -> Unit) {
    val accent = LocalAccent.current
    Row(
        Modifier.fillMaxWidth().toggleable(picked, role = Role.Checkbox, onValueChange = onChange)
            .heightIn(min = 40.dp).padding(horizontal = 12.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            picked,
            onCheckedChange = null,
            colors = CheckboxDefaults.colors(checkedColor = accent.color, checkmarkColor = accent.on, uncheckedColor = Palette.TextSecondary),
        )
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = Palette.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (elsewhere != null) Text(
                elsewhere,
                style = MaterialTheme.typography.bodySmall,
                color = Palette.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The group's own chats first, then the others in the list's order, and results of scheduled tasks last. */
private fun groupChoices(vm: MainViewModel, members: Set<String>): List<ChatRow> {
    val groups = vm.allChats.value
    return ChatGroup.entries.flatMap(groups::rows)
        .sortedWith(compareByDescending<ChatRow> { it.session.id in members }.thenBy { it.session.jobId != null })
}
