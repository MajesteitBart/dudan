package nl.bartvandermeeren.dudan.ui.extras

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.chat.matchesWords
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.LocalChatPanel
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette

/** Session-only navigation and history. No search terms are sent to the server or saved to disk. */
internal class BrowseTargets {
    var activeQuery by mutableStateOf("")
    var returnToResults by mutableStateOf(false)
    var skill: String? = null
    var preference: PreferencePage? = null
    val recent = mutableStateListOf<String>()

    fun record(query: String) {
        val term = query.trim()
        if (term.isEmpty() || term.length > 100) return
        recent.removeAll { it.equals(term, ignoreCase = true) }
        recent.add(0, term)
        if (recent.size > 3) recent.removeAt(recent.lastIndex)
    }

    fun clear() {
        returnToResults = false
        activeQuery = ""
        skill = null
        preference = null
        recent.clear()
    }
}

private val splitWords = Regex("""[^\p{L}\p{N}]+""")

/** Preserve substring matches and tolerate one missing, extra or mistyped character in longer words. */
internal fun browseMatches(query: String, vararg fields: String?): Boolean {
    if (matchesWords(query, *fields)) return true
    if (query.length !in 4..100) return false
    val tokens = query.lowercase().split(splitWords).filter { it.isNotBlank() }
    val words = fields.filterNotNull().joinToString(" ").lowercase().split(splitWords)
    return tokens.isNotEmpty() && tokens.all { part ->
        words.any { word -> word.contains(part) || (part.length >= 4 && oneEdit(part, word)) }
    }
}

private fun oneEdit(a: String, b: String): Boolean {
    if (kotlin.math.abs(a.length - b.length) > 1) return false
    val i = a.commonPrefixWith(b).length
    val rest = minOf(a.length, b.length) - i - if (a.length == b.length) 1 else 0
    return rest <= 0 || a.regionMatches(a.length - rest, b, b.length - rest, rest)
}

@Composable
fun SearchScreen(vm: MainViewModel, onBack: () -> Unit) {
    val sessions by vm.sessions.collectAsStateWithLifecycle()
    val catalog by vm.skillCatalog.state.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val targets = vm.browseTargets
    val focus = remember { FocusRequester() }
    val keyboard = LocalFocusManager.current
    val query = targets.activeQuery
    LaunchedEffect(Unit) { focus.requestFocus() }
    val chats = remember(query, sessions.items) {
        sessions.items.filter { browseMatches(query, it.displayTitle, it.preview) }
    }
    val skills = remember(query, catalog.skills) {
        if (query.isBlank()) emptyList() else catalog.skills.orEmpty().filter {
            browseMatches(query, it.name, it.description, it.category)
        }
    }
    // Search only the current account's visible library. Never fetch transcripts to fill search results.
    val cache = vm.library?.takeIf { it.server == settings?.server &&
        it.source == (if (settings?.showAllChannels == true) null else "api_server") }
    val files = remember(query, cache) {
        if (query.isBlank()) emptyList() else cache?.entries?.values.orEmpty()
            .filter { it.matches(query) }.sortedByDescending { it.seconds }
    }
    val pages = if (query.isBlank()) emptyList() else PreferencePage.entries.filter { it.matches(query) }
    val links = listOf(
        Triple(R.string.scheduled_tasks, Icons.Outlined.Schedule, Screen.Jobs),
        Triple(R.string.library_title, Icons.Outlined.PhotoLibrary, Screen.Library),
        Triple(R.string.skills, Icons.AutoMirrored.Outlined.MenuBook, Screen.Skills),
        Triple(R.string.activity, Icons.Outlined.Inbox, Screen.Activity),
        Triple(R.string.settings, Icons.Outlined.Settings, Screen.Settings),
    ).filter { query.isNotBlank() && browseMatches(query, stringResource(it.first)) }
    fun select(action: () -> Unit) {
        keyboard.clearFocus()
        targets.record(query)
        action()
        targets.returnToResults = true
    }
    val marks = vm.marks

    val expanded = remember(query) { mutableStateListOf<Int>() }
    val counts = mapOf(
        R.string.refresh_conversations to chats.size, R.string.skills to skills.size,
        R.string.refresh_cached to files.size, R.string.settings to pages.size, R.string.refresh_shortcuts to links.size,
    )
    var scope by remember(query) { mutableStateOf<Int?>(null) }
    val active = if (LocalChatPanel.current != null) scope else null
    val list = key(query, active) { rememberLazyListState() }
    val sections = counts.count { (id, count) -> count > 0 && (active == null || active == id) }
    // A broad query should show a sample of each kind, even with hundreds of installed skills.
    val limit = if (sections > 1) 3 else Int.MAX_VALUE
    ScreenFrame(null, onBack = { targets.activeQuery = ""; onBack() }, sidebar = {
        LazyColumn {
            item {
                DirectoryRow(stringResource(R.string.browse_all), active == null, count = counts.values.sum()) { scope = null }
            }
            counts.forEach { (id, count) ->
                item { DirectoryRow(stringResource(id), active == id, count = count) { scope = id } }
            }
        }
    }, header = {
        BrowseSearch(query, stringResource(R.string.refresh_search), focusRequester = focus, inset = 0.dp,
            submit = { targets.record(query) }) { targets.activeQuery = it }
    }) {
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 24.dp)) {
            if (query.isBlank() && targets.recent.isNotEmpty()) {
                item {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.refresh_search_recent), modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.labelLarge, color = LocalAccent.current.soft)
                        TextButton(onClick = { targets.recent.clear() }) { Text(stringResource(R.string.refresh_clear_recent)) }
                    }
                }
                itemsIndexed(targets.recent.toList()) { _, term ->
                    Row(Modifier.fillMaxWidth().clickable { targets.activeQuery = term }.heightIn(min = 48.dp).padding(horizontal = 32.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.History, null, tint = Palette.TextSecondary)
                        Text(term, color = Palette.TextPrimary)
                    }
                }
            }
            if (sections == 0) {
                item { Text(stringResource(if (query.isBlank()) R.string.no_chats else R.string.no_results), Modifier.padding(24.dp), color = Palette.TextSecondary) }
            }
            if (active == null || active == R.string.refresh_shortcuts) results(R.string.refresh_shortcuts, links, limit, expanded) { (id, icon, screen) ->
                Result(icon, stringResource(id), null) { select { vm.screen = screen } }
            }
            if (active == null || active == R.string.refresh_conversations) results(R.string.refresh_conversations, chats, limit, expanded) { chat ->
                val folder = when (marks[chat.id]?.placement?.settled) {
                    true -> stringResource(R.string.inbox_settled)
                    false -> stringResource(R.string.inbox_snoozed)
                    null -> null
                }
                Result(Icons.Outlined.ChatBubbleOutline, chat.displayTitle.ifBlank { stringResource(R.string.untitled_chat) },
                    listOfNotNull(folder, chat.preview?.takeIf { it != chat.displayTitle }).joinToString(" · ")) {
                    select { vm.openSession(chat.id) }
                }
            }
            if (active == null || active == R.string.settings) results(R.string.settings, pages, limit, expanded) { page ->
                Result(page.icon, stringResource(page.title), stringResource(page.summary), page.color) {
                    select { targets.preference = page; vm.screen = Screen.Settings }
                }
            }
            if (active == null || active == R.string.refresh_cached) results(R.string.refresh_cached, files, limit, expanded) { file ->
                Result(if (file.photo) Icons.Outlined.Photo else Icons.Outlined.Description,
                    file.name ?: stringResource(R.string.library_photo), file.title, BrowseViolet) {
                    select { vm.openFileChat(file) }
                }
            }
            if (active == null || active == R.string.skills) results(R.string.skills, skills, limit, expanded) { skill ->
                Result(Icons.AutoMirrored.Outlined.MenuBook, skill.name, skill.description, BrowseGreen) {
                    select { targets.skill = skill.name; vm.screen = Screen.Skills }
                }
            }
        }
    }
}

private fun <T> LazyListScope.results(
    @StringRes title: Int, entries: List<T>, limit: Int, expanded: MutableList<Int>, content: @Composable (T) -> Unit,
) {
    if (entries.isEmpty()) return
    item {
        Text(stringResource(title), Modifier.padding(start = 32.dp, top = 18.dp, bottom = 8.dp).semantics { heading() },
            color = LocalAccent.current.soft, style = MaterialTheme.typography.labelLarge)
    }
    val visible = if (entries.size > limit && title !in expanded) entries.take(limit) else entries
    itemsIndexed(visible) { index, entry ->
        val top = if (index == 0) 24.dp else 0.dp
        val bottom = if (index == visible.lastIndex) 24.dp else 0.dp
        Column(Modifier.listCard(RoundedCornerShape(top, top, bottom, bottom))) {
            if (index > 0) HorizontalDivider(Modifier.padding(start = 64.dp, end = 16.dp), color = Palette.Hairline)
            content(entry)
        }
    }
    if (entries.size > limit) item {
        TextButton(onClick = { if (!expanded.remove(title)) expanded.add(title) },
            modifier = Modifier.padding(start = 24.dp).heightIn(min = 48.dp)) {
            Text(if (title in expanded) stringResource(R.string.refresh_fewer) else
                stringResource(R.string.refresh_see_all, entries.size))
        }
    }
}

@Composable
private fun Result(icon: ImageVector, title: String, detail: String?, tint: Color = BrowseBlue, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)
        .heightIn(min = 58.dp).padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        BrowseBadge(icon, tint)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = Palette.TextPrimary,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!detail.isNullOrBlank()) Text(detail, style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
