package nl.bartvandermeeren.dudan.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.chat.ChatFiling
import nl.bartvandermeeren.dudan.chat.matchesWords
import nl.bartvandermeeren.dudan.data.InboxRow
import nl.bartvandermeeren.dudan.data.inboxRows
import nl.bartvandermeeren.dudan.ui.GroupSheet
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.Notice
import nl.bartvandermeeren.dudan.ui.components.GlassDialog
import nl.bartvandermeeren.dudan.ui.components.GlassSheet
import nl.bartvandermeeren.dudan.ui.components.SheetChoice
import nl.bartvandermeeren.dudan.ui.extras.BrowseSearch
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette

@Composable
internal fun GroupMenuItem(vm: MainViewModel, id: String, title: String, close: () -> Unit) {
    if (vm.settings.collectAsStateWithLifecycle().value?.groupChats != true) return
    DropdownMenuItem(
        text = { Text(stringResource(R.string.group_move)) },
        leadingIcon = { Icon(Icons.Outlined.Folder, null) },
        onClick = { close(); vm.groupSheet = GroupSheet.Move(id, title) },
    )
}

/** The sheets behind Move to group, New group and Edit group. */
@Composable
internal fun GroupSheets(vm: MainViewModel) {
    val sheet = vm.groupSheet ?: return
    key(sheet) {
        when (sheet) {
            is GroupSheet.Move -> MoveSheet(vm, sheet)
            is GroupSheet.Edit -> EditSheet(vm, sheet)
        }
    }
}

@Composable
private fun MoveSheet(vm: MainViewModel, sheet: GroupSheet.Move) {
    val filing = remember { vm.filing() }
    val current = filing.of(sheet.id)
    // Without a group, the result of a scheduled task goes back to the other ones.
    val task = remember { vm.sessions.value.items.any { it.id == sheet.id && it.jobId != null } }
    fun move(to: String?, name: String) {
        vm.groupSheet = null
        vm.fileChats(filing.move(sheet.id, to), Notice(R.string.group_moved, listOf(name)))
    }
    GlassSheet(onDismiss = { vm.groupSheet = null }) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            Text(stringResource(R.string.group_move), Modifier.padding(horizontal = 24.dp).semantics { heading() },
                style = MaterialTheme.typography.titleLarge, color = Palette.TextPrimary)
            Text(sheet.title, Modifier.padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 12.dp),
                style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            filing.names.forEach { name ->
                SheetChoice(name, null, name.equals(current, ignoreCase = true), onClick = { move(name, name) })
            }
            val rest = stringResource(if (task) R.string.scheduled_tasks else R.string.inbox_other)
            SheetChoice(rest, null, current == null, onClick = { move(null, rest) })
            Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp)) {
                SheetAction(Icons.Outlined.CreateNewFolder, stringResource(R.string.group_new)) {
                    vm.groupSheet = GroupSheet.Edit(null, sheet.id)
                }
            }
        }
    }
}

/** A group's name and its chats. The name of a group the server fills comes from the server, so only its chats can change. */
@Composable
private fun EditSheet(vm: MainViewModel, sheet: GroupSheet.Edit) {
    val group = sheet.name
    val filing = remember { vm.filing() }
    val own = group == null || filing.own(group)
    val members = remember { group?.let(filing::members) ?: setOfNotNull(sheet.chat) }
    // The list stays as it was when the sheet opened, so no row moves under a finger.
    val rows = remember { groupChoices(vm, members) }
    var name by rememberSaveable { mutableStateOf(group.orEmpty()) }
    var picked by rememberSaveable { mutableStateOf(members) }
    var query by rememberSaveable { mutableStateOf("") }
    val searchable = rows.size > 10
    var removing by remember { mutableStateOf(false) }
    val called = ChatFiling.name(name)
    fun close() { vm.groupSheet = null }
    GlassSheet(onDismiss = ::close) {
        Column(Modifier.fillMaxWidth().imePadding()) {
            Text(if (own) stringResource(if (group == null) R.string.group_new else R.string.group_edit) else group.orEmpty(),
                Modifier.padding(horizontal = 24.dp).semantics { heading() },
                style = MaterialTheme.typography.titleLarge, color = Palette.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (own) GroupName(name, focus = group == null) { name = it }
            Text(stringResource(if (own) R.string.group_pick else R.string.group_automatic),
                Modifier.padding(start = 24.dp, end = 24.dp, top = if (own) 16.dp else 4.dp, bottom = 8.dp),
                style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
            if (searchable) BrowseSearch(query, stringResource(R.string.search_chats), inset = 24.dp) { query = it }
            val found = rows.filter { matchesWords(query.trim(), it.title, it.session?.searchText, vm.engine.subjects.value[it.id]) }
            // With a search the sheet keeps its height, so the field stays put while the list gets shorter.
            LazyColumn(Modifier.weight(1f, fill = searchable), contentPadding = PaddingValues(horizontal = 12.dp)) {
                if (found.isEmpty()) item {
                    Text(stringResource(R.string.no_results), Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
                }
                items(found, key = { it.id }) { row ->
                    Choice(chatName(vm, row.session, row.title),
                        filing.of(row.id)?.takeUnless { it.equals(group, ignoreCase = true) }, row.id in picked) {
                        picked = if (it) picked + row.id else picked - row.id
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (own && group != null) TextButton(onClick = { removing = true }) {
                    Text(stringResource(R.string.group_remove), color = Palette.Danger)
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = ::close) { Text(stringResource(R.string.cancel)) }
                TextButton(enabled = !own || (called.isNotEmpty() && picked.isNotEmpty()), onClick = {
                    close()
                    vm.fileChats(filing.edit(group, if (own) called else group.orEmpty(), picked))
                }) { Text(stringResource(if (group == null) R.string.group_create else R.string.save)) }
            }
        }
    }
    if (removing) GlassDialog(
        onDismissRequest = { removing = false },
        title = { Text(stringResource(R.string.group_remove_title, group.orEmpty())) },
        text = { Text(stringResource(R.string.group_remove_body)) },
        confirmButton = {
            TextButton(onClick = { close(); vm.fileChats(filing.edit(group, group.orEmpty(), emptySet())) }) {
                Text(stringResource(R.string.group_remove), color = Palette.Danger)
            }
        },
        dismissButton = { TextButton(onClick = { removing = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun GroupName(name: String, focus: Boolean, onChange: (String) -> Unit) {
    val requester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    LaunchedEffect(Unit) { if (focus) requester.requestFocus() }
    OutlinedTextField(
        name, { onChange(it.take(ChatFiling.NAME_LENGTH)) },
        Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 12.dp).focusRequester(requester),
        label = { Text(stringResource(R.string.group_name)) },
        singleLine = true,
        shape = RoundedCornerShape(18.dp),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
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
            .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(picked, onCheckedChange = null, colors = CheckboxDefaults.colors(checkedColor = accent.color,
            checkmarkColor = accent.on, uncheckedColor = Palette.TextSecondary))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = Palette.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (elsewhere != null) Text(elsewhere, style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** The group's own chats first, then the others in the list's order, and results of scheduled tasks last. */
private fun groupChoices(vm: MainViewModel, members: Set<String>): List<InboxRow> {
    val order = vm.sessions.value.items.withIndex().associate { it.value.id to it.index }
    return inboxRows(vm.sessions.value.items, vm.marks, vm.work.value).values.flatten()
        .filterNot { it.session?.mainChat == true }
        .sortedWith(compareByDescending<InboxRow> { it.id in members }.thenBy { it.session?.jobId != null }.thenBy { order[it.id] ?: Int.MAX_VALUE })
}
