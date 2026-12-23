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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Photo
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import nl.bartvandermeeren.dudan.chat.matchesWords
import nl.bartvandermeeren.dudan.desktop.chatTitle
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.LocalChatPanel
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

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
    if (abs(a.length - b.length) > 1) return false
    val i = a.commonPrefixWith(b).length
    val rest = minOf(a.length, b.length) - i - if (a.length == b.length) 1 else 0
    return rest <= 0 || a.regionMatches(a.length - rest, b, b.length - rest, rest)
}

@Composable
fun SearchScreen(vm: MainViewModel, onBack: () -> Unit) {
    val sessions by vm.sessions.collectAsState()
    val history by vm.history.collectAsState()
    val allChats by vm.allChats.collectAsState()
    val catalog by vm.skillCatalog.state.collectAsState()
    val settings by vm.settings.collectAsState()
    val targets = vm.browseTargets
    val focus = remember { FocusRequester() }
    val keyboard = LocalFocusManager.current
    val query = targets.activeQuery
    LaunchedEffect(Unit) { focus.requestFocus() }
    val chats = remember(query, sessions.items) {
        sessions.items.filter { browseMatches(query, it.chatTitle, it.displayTitle, it.preview) }
    }
    val skills = remember(query, catalog.skills) {
        if (query.isBlank()) emptyList() else catalog.skills.orEmpty().filter {
            browseMatches(query, it.name, it.description, it.category)
        }
    }
    // Search only the current account's visible library. Never fetch transcripts to fill search results.
    val cache = vm.library?.takeIf {
        it.server == settings.server && it.source == (if (settings.showAllChannels) null else "api_server")
    }
    val files = remember(query, cache) {
        if (query.isBlank()) emptyList() else cache?.entries?.values.orEmpty()
            .filter { it.matches(query) }.sortedByDescending { it.seconds }
    }
    val offered = PreferencePage.offered(vm.features)
    val pages = if (query.isBlank()) emptyList() else offered.filter { it.matches(query, offered, vm.features) }
    val links = listOf(
        Triple(Res.string.scheduled_tasks, Icons.Outlined.Schedule, Screen.Jobs),
        Triple(Res.string.library_title, Icons.Outlined.PhotoLibrary, Screen.Library),
        Triple(Res.string.skills, Icons.AutoMirrored.Outlined.MenuBook, Screen.Skills),
        Triple(Res.string.activity, Icons.Outlined.Inbox, Screen.Activity),
        Triple(Res.string.settings, Icons.Outlined.Settings, Screen.Settings),
    ).filter { query.isNotBlank() && browseMatches(query, stringResource(it.first)) }

    fun select(action: () -> Unit) {
        keyboard.clearFocus()
        targets.record(query)
        action()
        targets.returnToResults = true
    }

    val settledIds = remember(allChats.settled) { allChats.settled.mapTo(hashSetOf()) { it.session.id } }
    val snoozedIds = remember(allChats.snoozed) { allChats.snoozed.mapTo(hashSetOf()) { it.session.id } }

    val expanded = remember(query) { mutableStateListOf<StringResource>() }
    val counts = linkedMapOf(
        Res.string.refresh_conversations to chats.size,
        Res.string.skills to skills.size,
        Res.string.refresh_cached to files.size,
        Res.string.settings to pages.size,
        Res.string.refresh_shortcuts to links.size,
    )
    var scope by remember(query) { mutableStateOf<StringResource?>(null) }
    val active = if (LocalChatPanel.current != null) scope else null
    val list = key(query, active) { rememberLazyListState() }
    val sections = counts.count { (id, count) -> count > 0 && (active == null || active == id) }
    // A broad query should show a sample of each kind, even with hundreds of installed skills.
    val limit = if (sections > 1) 3 else Int.MAX_VALUE

    ScreenFrame(
        null,
        onBack = { targets.activeQuery = ""; onBack() },
        sidebar = {
            LazyColumn {
                item {
                    DirectoryRow(stringResource(Res.string.browse_all), active == null, count = counts.values.sum()) { scope = null }
                }
                counts.forEach { (id, count) ->
                    item { DirectoryRow(stringResource(id), active == id, count = count) { scope = id } }
                }
            }
        },
        header = {
            BrowseSearch(
                query,
                stringResource(Res.string.refresh_search),
                focusRequester = focus,
                inset = 0.dp,
                submit = {
                    targets.record(query)
                    if (query.isNotBlank() && chats.size == 1 && sections == 1) {
                        select { vm.openSession(chats.single().id) }
                    }
                },
            ) { targets.activeQuery = it }
        },
    ) {
        Box(Modifier.fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 24.dp)) {
                if (query.isBlank() && targets.recent.isNotEmpty()) {
                    item {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                stringResource(Res.string.refresh_search_recent),
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.labelLarge,
                                color = LocalAccent.current.soft,
                            )
                            TextButton(onClick = { targets.recent.clear() }) { Text(stringResource(Res.string.refresh_clear_recent)) }
                        }
                    }
                    itemsIndexed(targets.recent.toList()) { _, term ->
                        Row(
                            Modifier.fillMaxWidth().clickable { targets.activeQuery = term }.heightIn(min = 48.dp).padding(horizontal = 32.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Outlined.History, null, tint = Palette.TextSecondary)
                            Text(term, color = Palette.TextPrimary)
                        }
                    }
                }
                if (sections == 0) {
                    item {
                        Text(
                            stringResource(if (query.isBlank()) Res.string.no_chats else Res.string.no_results),
                            Modifier.padding(24.dp),
                            color = Palette.TextSecondary,
                        )
                    }
                }
                if (active == null || active == Res.string.refresh_shortcuts) {
                    results(Res.string.refresh_shortcuts, links, limit, expanded) { (id, icon, screen) ->
                        Result(icon, stringResource(id), null) { select { vm.screen = screen } }
                    }
                }
                if (active == null || active == Res.string.refresh_conversations) {
                    results(Res.string.refresh_conversations, chats, limit, expanded) { chat ->
                        val folder = when (chat.id) {
                            in settledIds -> stringResource(Res.string.inbox_settled)
                            in snoozedIds -> stringResource(Res.string.inbox_snoozed)
                            else -> null
                        }
                        Result(
                            Icons.Outlined.ChatBubbleOutline,
                            chat.chatTitle.ifBlank { stringResource(Res.string.untitled_chat) },
                            listOfNotNull(folder, chat.preview?.takeIf { it != chat.chatTitle && it != chat.displayTitle }).joinToString(" · "),
                        ) {
                            select { vm.openSession(chat.id) }
                        }
                    }
                    if (query.isNotBlank() && (!history.loadedOnce || history.error != null)) {
                        item {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                when {
                                    history.loading -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = LocalAccent.current.soft)
                                    history.error != null -> {
                                        Text(
                                            stringResource(Res.string.desktop_list_unavailable),
                                            color = Palette.Danger,
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier = Modifier.weight(1f),
                                        )
                                        TextButton(onClick = vm::browseHistory) { Text(stringResource(Res.string.action_retry)) }
                                    }
                                    else -> TextButton(onClick = vm::browseHistory) {
                                        Text(stringResource(Res.string.chat_view_library), color = LocalAccent.current.soft)
                                    }
                                }
                            }
                        }
                    }
                }
                if (active == null || active == Res.string.settings) {
                    results(Res.string.settings, pages, limit, expanded) { page ->
                        Result(page.icon, stringResource(page.title), stringResource(page.summary(vm.features)), page.color) {
                            select { targets.preference = page; vm.screen = Screen.Settings }
                        }
                    }
                }
                if (active == null || active == Res.string.refresh_cached) {
                    results(Res.string.refresh_cached, files, limit, expanded) { file ->
                        Result(
                            if (file.photo) Icons.Outlined.Photo else Icons.Outlined.Description,
                            file.name ?: stringResource(Res.string.library_photo),
                            file.title,
                            BrowseViolet,
                        ) {
                            select { vm.openFileChat(file) }
                        }
                    }
                }
                if (active == null || active == Res.string.skills) {
                    results(Res.string.skills, skills, limit, expanded) { skill ->
                        Result(Icons.AutoMirrored.Outlined.MenuBook, skill.name, skill.description, BrowseGreen) {
                            select { targets.skill = skill.name; vm.screen = Screen.Skills }
                        }
                    }
                }
            }
            VerticalScrollbar(
                rememberScrollbarAdapter(list),
                Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 8.dp, horizontal = 2.dp),
            )
        }
    }
}

private fun <T> LazyListScope.results(
    title: StringResource,
    entries: List<T>,
    limit: Int,
    expanded: MutableList<StringResource>,
    content: @Composable (T) -> Unit,
) {
    if (entries.isEmpty()) return
    item {
        Text(
            stringResource(title),
            Modifier.padding(start = 32.dp, top = 18.dp, bottom = 8.dp).semantics { heading() },
            color = LocalAccent.current.soft,
            style = MaterialTheme.typography.labelLarge,
        )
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
        TextButton(
            onClick = { if (!expanded.remove(title)) expanded.add(title) },
            modifier = Modifier.padding(start = 24.dp).heightIn(min = 48.dp),
        ) {
            Text(
                if (title in expanded) stringResource(Res.string.refresh_fewer)
                else stringResource(Res.string.refresh_see_all, entries.size),
            )
        }
    }
}

@Composable
private fun Result(icon: ImageVector, title: String, detail: String?, tint: Color = BrowseBlue, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 58.dp).padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BrowseBadge(icon, tint)
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = Palette.TextPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!detail.isNullOrBlank()) {
                Text(
                    detail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
