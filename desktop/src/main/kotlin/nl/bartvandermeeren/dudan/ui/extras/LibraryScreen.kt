package nl.bartvandermeeren.dudan.ui.extras

import androidx.compose.foundation.Image
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.staggeredgrid.*
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.CollectionsBookmark
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.chat.*
import nl.bartvandermeeren.dudan.chat.LibraryFile
import nl.bartvandermeeren.dudan.chat.LibraryPager
import nl.bartvandermeeren.dudan.chat.UiMessage
import nl.bartvandermeeren.dudan.chat.fileContext
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.contentImages
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.openui.CardChoices
import nl.bartvandermeeren.dudan.openui.CardKind
import nl.bartvandermeeren.dudan.openui.SavedCard
import nl.bartvandermeeren.dudan.ui.ChatPanelButton
import nl.bartvandermeeren.dudan.ui.LocalChatPanel
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.chat.AcceptPhoto
import nl.bartvandermeeren.dudan.ui.chat.LIBRARY_THUMBNAIL_DIMENSION
import nl.bartvandermeeren.dudan.ui.chat.Media
import nl.bartvandermeeren.dudan.ui.chat.MediaViewer
import nl.bartvandermeeren.dudan.ui.chat.OutboundAttachments
import nl.bartvandermeeren.dudan.ui.chat.libraryThumbnail
import nl.bartvandermeeren.dudan.ui.chat.rememberAttachmentSaves
import nl.bartvandermeeren.dudan.ui.components.*
import nl.bartvandermeeren.dudan.ui.components.CtaButton
import nl.bartvandermeeren.dudan.ui.components.ImageCodec
import nl.bartvandermeeren.dudan.ui.components.Markdown
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.components.fileIcon
import nl.bartvandermeeren.dudan.ui.components.glass
import nl.bartvandermeeren.dudan.ui.components.pane
import nl.bartvandermeeren.dudan.ui.openui.CardPicture
import nl.bartvandermeeren.dudan.ui.openui.DocumentPane
import nl.bartvandermeeren.dudan.ui.openui.LocalOpenUiHost
import nl.bartvandermeeren.dudan.ui.openui.LocalSavedCards
import nl.bartvandermeeren.dudan.ui.openui.OpenUiHost
import nl.bartvandermeeren.dudan.ui.openui.SavedCardsHost
import nl.bartvandermeeren.dudan.ui.openui.label
import nl.bartvandermeeren.dudan.ui.openui.openExternalUrl
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import nl.bartvandermeeren.dudan.ui.windowControlsPadding
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.skia.Image as SkiaImage

/** Keep one library while the account and browsing scope are unchanged. Nothing is written to disk. */
internal class LibraryCache(
    api: HermesApi,
    val server: HermesApi.ServerConfig,
    val source: String?,
    val chat: Pair<String, String>?,
    val activity: Map<String, Pair<Int, Double?>>,
    unnamed: String,
) {
    /** Answers with documents, lists or designs in them, by chat and row. */
    val replies = mutableStateMapOf<Pair<String, String>, LibraryReply>()
    val pager = LibraryPager(api, source, unnamed, chat) { replies[it.chat to it.row] = it }
    val entries = mutableStateMapOf<List<Any>, LibraryFile>()
    var loaded = false
    var more by mutableStateOf(true)
    var incomplete by mutableStateOf(false)
    val images = LibraryImages(api)
}

internal class ByteBudgetCache<K, V>(private val maxBytes: Int, private val bytesOf: (V) -> Int) {
    private val map = LinkedHashMap<K, V>(32, 0.75f, true)
    private var total = 0

    @Synchronized
    fun get(key: K): V? = map[key]

    @Synchronized
    fun put(key: K, value: V) {
        val size = bytesOf(value)
        map.remove(key)?.let { total -= bytesOf(it) }
        if (size > maxBytes) return
        map[key] = value
        total += size
        val it = map.entries.iterator()
        while (total > maxBytes && it.hasNext()) {
            val eldest = it.next()
            total -= bytesOf(eldest.value)
            it.remove()
        }
    }
}

/** Where the user is in the library. It stays when they go to a chat and come back. */
@Stable
internal class LibraryView {
    var query by mutableStateOf("")
    var filter by mutableIntStateOf(0)
    /** Only what is from this chat. */
    var from by mutableStateOf<String?>(null)
    var open by mutableStateOf<List<Any>?>(null)
    val grid = LazyStaggeredGridState()
    var artifacts by mutableStateOf<List<LibraryArtifact>>(emptyList())
}

/** One thing in the library: something the agent made to keep, or a file. */
private class LibraryItem(val artifact: LibraryArtifact?, val file: LibraryFile?) {
    val key: List<Any> get() = artifact?.key ?: file!!.key
    val chat get() = artifact?.chat ?: file!!.chat
    val chatTitle get() = artifact?.title ?: file!!.title
    val seconds get() = if (artifact != null) artifact.seconds else file!!.seconds
}

internal class LibraryImages(val api: HermesApi) {
    val slots = Semaphore(2)
    // Keep the layout stable when returning to a photo whose bitmap has been evicted.
    val ratios = ConcurrentHashMap<List<Any>, Float>()
    val sources = ByteBudgetCache<List<Any>, String>(12 * 1024 * 1024) { it.length * 2 }
    val previews = ByteBudgetCache<List<Any>, ImageBitmap>(10 * 1024 * 1024) { it.width * it.height * 4 }

    suspend fun source(file: LibraryFile): String? {
        sources.get(file.key)?.let { return it }
        val id = file.row ?: return null
        // New arrivals can shift an offset. Never show another row in place of the requested photo.
        val page = api.libraryPage(file.chat, file.offset, 1, file.fromStart).first
        return page.firstOrNull { it.id == id && it.displayKind != "hidden" && it.role in setOf("assistant", "user") }
            ?.content.contentImages().getOrNull(file.position)?.takeIf { it.startsWith("data:image/") }
    }
}

private val filters = listOf(Res.string.browse_all, Res.string.library_documents, Res.string.library_lists, Res.string.library_designs, Res.string.attach_photos, Res.string.skill_files)

@Composable
internal fun LibraryScreen(vm: MainViewModel, settings: AppSettings, thisChat: Boolean, onBack: () -> Unit) {
    val unnamed = stringResource(Res.string.library_unnamed)
    val source = if (settings.showAllChannels) null else "api_server"
    val chat = remember(thisChat) {
        if (thisChat) {
            val current = vm.currentId.value
            current to vm.sessions.value.items.find { it.id == current }?.displayTitle.orEmpty().ifBlank { unnamed }
        } else null
    }
    var refresh by remember { mutableIntStateOf(0) }
    val cache = remember(settings.server, source, chat, refresh) {
        // Compare the sidebar snapshot on entry only. New messages should appear without a manual refresh.
        val activity = vm.sessions.value.items.filter { chat == null || it.id == chat.first }
            .associate { it.id to (it.messageCount to it.lastActive) }
        vm.library?.takeIf {
            refresh == 0 && it.server == settings.server && it.source == source && it.chat == chat && it.activity == activity
        } ?: LibraryCache(vm.api.forServer(settings.server), settings.server, source, chat, activity, unnamed)
            .also { vm.library = it }
    }
    val images = cache.images
    val view = remember(chat) { vm.libraryViews.getOrPut(chat?.first) { LibraryView() } }
    var request by remember(cache) { mutableIntStateOf(0) }
    var checking by remember(cache) { mutableStateOf(!cache.loaded) }
    var failed by remember(cache) { mutableStateOf(false) }
    LaunchedEffect(cache, request) {
        if (cache.loaded && request == 0) return@LaunchedEffect
        checking = true
        failed = false
        try {
            cache.pager.load(!cache.loaded, { file, source -> images.sources.put(file.key, source) }) { added ->
                for (file in added) if (file.key !in cache.entries) cache.entries[file.key] = file
                cache.more = cache.pager.hasMore
                cache.incomplete = cache.pager.incomplete
            }
            cache.loaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        } finally {
            checking = false
        }
    }

    // The latest version of each document, list and design, with what the user wrote and ticked in it.
    val changes by vm.engine.cardChanges.collectAsState()
    val current by vm.conversation.collectAsState()
    LaunchedEffect(cache, cache.replies.size, changes, current.messages.size, current.isBusy) {
        val found = cache.replies.values.toList()
        // Chats in memory can be ahead of what was read. Only the ones this list shows count.
        val eligible = if (chat != null) setOf(chat.first) else vm.sessions.value.items.mapTo(HashSet()) { it.id }
        val loaded = vm.engine.loadedCards().filterKeys { it in eligible }
        view.artifacts = withContext(Dispatchers.Default) { libraryArtifacts(found, vm.engine::storedChoices, loaded) }
    }
    val kinds = mapOf(
        CardKind.Document to stringResource(Res.string.openui_document) + " doc docs document",
        CardKind.Card to stringResource(Res.string.library_list) + " list checklist",
        CardKind.Design to stringResource(Res.string.library_design) + " design board",
    )
    val items by remember(cache, view, kinds) {
        derivedStateOf {
            val query = view.query
            val made = view.artifacts.filter { item ->
                (view.filter == 0 || view.filter == when (item.card.kind) { CardKind.Document -> 1; CardKind.Card -> 2; CardKind.Design -> 3 }) &&
                    (query.isBlank() || matchesWords(query, item.card.title, item.title, kinds[item.card.kind], item.words))
            }.map { LibraryItem(it, null) }
            val files = cache.entries.values.filter { file ->
                (view.filter == 0 || (view.filter >= 4 && file.photo == (view.filter == 4))) && file.matches(query)
            }.map { LibraryItem(null, it) }
            (made + files).sortedByDescending { it.seconds ?: 0.0 }
        }
    }
    val shown = view.from?.let { from -> items.filter { it.chat == from } } ?: items
    // Filtering can leave just the footer. Fetch one batch when the user scrolls to the end.
    val paging = remember(cache, view) {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (consumed.y < 0 && !view.grid.canScrollForward && !checking && !failed && cache.loaded && cache.more) {
                    request++
                }
                return Offset.Zero
            }
        }
    }
    val open = view.open
    val artifact = open?.let { key -> view.artifacts.firstOrNull { it.key == key } }
    val file = open?.let { key -> cache.entries[key] }
    val panel = LocalChatPanel.current
    val wide = panel != null
    val focus = LocalFocusManager.current

    val list: @Composable () -> Unit = {
        Column(Modifier.fillMaxSize()) {
            if (wide) Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(Res.string.library_title), Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge, color = Palette.TextPrimary)
                LibraryRefresh(checking) { refresh++ }
            }
            BrowseSearch(view.query, stringResource(Res.string.library_find), inset = 12.dp) { view.query = it }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp).selectableGroup()) {
                filters.forEachIndexed { index, label ->
                    val active = view.filter == index
                    val shape = if (active) Modifier.pane(CircleShape, LocalAccent.current.soft.copy(alpha = .14f)) else Modifier.clip(CircleShape)
                    Box(shape.selectable(active, role = Role.Tab) { focus.clearFocus(); view.filter = index }.heightIn(min = 48.dp).padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center) {
                        Text(stringResource(label), style = MaterialTheme.typography.labelLarge, color = if (active) LocalAccent.current.soft else Palette.TextSecondary, maxLines = 1)
                    }
                }
            }
            LibraryScope(items, view, chat?.second, unnamed)
            LazyVerticalStaggeredGrid(
                columns = StaggeredGridCells.Adaptive(220.dp), state = view.grid, modifier = Modifier.weight(1f).fillMaxWidth().nestedScroll(paging),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalItemSpacing = 12.dp,
            ) {
                if (shown.isEmpty()) item(span = StaggeredGridItemSpan.FullLine) {
                    Text(stringResource(when {
                        checking && !cache.loaded -> Res.string.library_searching
                        cache.more -> Res.string.library_no_recent
                        view.query.isNotBlank() || view.filter != 0 || view.from != null -> Res.string.browse_empty
                        else -> Res.string.library_none
                    }), Modifier.padding(12.dp), color = Palette.TextSecondary)
                }
                items(shown, key = { it.key.joinToString("\n") }) { item ->
                    LibraryCard(item, images, item.key == open, unnamed) {
                        focus.clearFocus()
                        view.open = item.key
                    }
                }
                if (!checking && (failed || cache.incomplete)) item(span = StaggeredGridItemSpan.FullLine) {
                    BrowseFailure(Res.string.library_partial) { if (failed) request++ else refresh++ }
                }
                if (!failed && cache.more && (!checking || cache.loaded)) item(span = StaggeredGridItemSpan.FullLine) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        if (checking) Text(stringResource(Res.string.library_loading_more), color = Palette.TextSecondary)
                        else TextButton(onClick = { request++ }, modifier = Modifier.glass(RoundedCornerShape(24.dp)).heightIn(min = 48.dp),
                            contentPadding = PaddingValues(horizontal = 24.dp)) {
                            Text(stringResource(Res.string.library_load_more), color = Palette.TextPrimary)
                        }
                    }
                }
                if (thisChat) item(span = StaggeredGridItemSpan.FullLine) {
                    TextButton(onClick = { vm.screen = Screen.Library }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(Res.string.library_more)) }
                }
            }
        }
    }
    val detail: @Composable () -> Unit = {
        when {
            artifact != null -> LibraryArtifactPane(vm, settings, artifact, wide)
            file != null -> LibraryFilePane(vm, settings, file, images)
        }
    }
    if (panel != null) {
        // Full screen first gives the list back, and then Back leaves.
        LibraryBack { if (open != null && !panel.visible) panel.toggle() else if (open != null) view.open = null else onBack() }
        SectionPanes(list) {
            if (artifact != null || file != null) detail() else Column(Modifier.fillMaxSize().libraryInsets()) {
                Row(Modifier.heightIn(min = 56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) { ChatPanelButton() }
                Column(Modifier.weight(1f).fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Icon(Icons.Outlined.CollectionsBookmark, null, Modifier.size(40.dp), tint = Palette.TextTertiary.copy(alpha = .6f))
                    Text(stringResource(Res.string.library_pick), Modifier.padding(top = 16.dp), color = Palette.TextSecondary, textAlign = TextAlign.Center)
                }
            }
        }
    } else if (artifact != null || file != null) {
        LibraryBack { view.open = null }
        Box(Modifier.fillMaxSize().background(Palette.Background)) {
            CompositionLocalProvider(LocalLibraryBack provides { view.open = null }) { detail() }
        }
    } else ScreenFrame(stringResource(Res.string.library_title), onBack, action = { LibraryRefresh(checking) { refresh++ } }) { list() }
}

/** Back from an open item to the list, on a screen that shows one at a time. */
private val LocalLibraryBack = compositionLocalOf<(() -> Unit)?> { null }

@Composable
private fun LibraryLeading() {
    val back = LocalLibraryBack.current
    if (back == null) ChatPanelButton()
    else PlainIconButton(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(Res.string.action_back), onClick = back, iconSize = 24.dp)
}

@Composable
private fun LibraryRefresh(checking: Boolean, onRefresh: () -> Unit) {
    if (checking) CircularProgressIndicator(Modifier.padding(12.dp).size(24.dp), strokeWidth = 2.dp)
    else PlainIconButton(Icons.Rounded.Refresh, stringResource(Res.string.browse_refresh), onClick = onRefresh, iconSize = 22.dp)
}

/** Which chat the list is about, and how much is in it. */
@Composable
private fun LibraryScope(items: List<LibraryItem>, view: LibraryView, only: String?, unnamed: String) {
    var menu by remember { mutableStateOf(false) }
    val chats = remember(items) { items.distinctBy { it.chat }.map { it.chat to it.chatTitle.ifBlank { unnamed } } }
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 20.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            Row(
                Modifier.clip(CircleShape).then(if (only == null) Modifier.clickable(role = Role.Button) { menu = true } else Modifier)
                    .heightIn(min = 48.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(only ?: view.from?.let { from -> chats.firstOrNull { it.first == from }?.second } ?: stringResource(Res.string.library_scope),
                    Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
                if (only == null) Icon(Icons.Rounded.ExpandMore, null, Modifier.size(20.dp), tint = Palette.TextSecondary)
            }
            GlassDropdownMenu(menu, { menu = false }, Modifier.heightIn(max = 420.dp)) {
                DropdownMenuItem(text = { Text(stringResource(Res.string.library_scope)) }, onClick = { menu = false; view.from = null })
                for ((id, title) in chats) DropdownMenuItem(text = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) }, onClick = { menu = false; view.from = id })
            }
        }
        Text("${items.count { view.from == null || it.chat == view.from }}", style = MaterialTheme.typography.labelLarge, color = LocalAccent.current.soft)
    }
}

@Composable
private fun LibraryCard(item: LibraryItem, images: LibraryImages, open: Boolean, unnamed: String, onOpen: () -> Unit) {
    val shape = RoundedCornerShape(22.dp)
    val accent = LocalAccent.current.soft
    val name = item.artifact?.card?.title ?: item.file!!.label()
    val kind = item.artifact?.let { stringResource(it.card.kind.label) } ?: stringResource(if (item.file!!.photo) Res.string.library_photo else Res.string.library_file)
    val line = listOfNotNull(kind, recency(item.seconds)).joinToString(" · ")
    val from = item.chatTitle.ifBlank { unnamed }
    Column(
        Modifier.fillMaxWidth().clip(shape).pane(shape, if (open) Palette.Card else Palette.ChromeSolid, outline = if (open) accent else Palette.Hairline)
            .clickable(role = Role.Button, onClick = onOpen)
            .clearAndSetSemantics {
                contentDescription = "$name, $line, $from"
                selected = open
                role = Role.Button
                onClick { onOpen(); true }
            }
            .padding(8.dp),
    ) {
        val picture = Modifier.fillMaxWidth().height(132.dp).clip(RoundedCornerShape(15.dp)).background(Palette.Background)
        if (item.artifact != null) CardPicture(item.artifact.card, picture)
        else if (item.file!!.photo) Box(picture, contentAlignment = Alignment.Center) { LibraryImage(images, item.file) }
        Row(Modifier.padding(horizontal = 8.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (item.file != null && !item.file.photo) LibraryIcon(item.file)
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleMedium, color = Palette.TextPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(line, style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(from, style = MaterialTheme.typography.bodySmall, color = Palette.TextTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** How long ago, the way people say it. */
@Composable
private fun recency(seconds: Double?): String? {
    val at = ((seconds ?: return null) * 1000).toLong()
    val ago = System.currentTimeMillis() - at
    return when {
        ago < 60_000 -> stringResource(Res.string.library_now)
        ago < 3_600_000 -> stringResource(Res.string.library_minutes, (ago / 60_000).toInt())
        ago < 20 * 3_600_000L -> DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(at))
        else -> DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(at))
    }
}

/** A document, list or design from any chat, as complete as it is beside that chat. */
@Composable
private fun LibraryArtifactPane(vm: MainViewModel, settings: AppSettings, item: LibraryArtifact, wide: Boolean) {
    val panel = LocalChatPanel.current
    val latest by rememberUpdatedState(item)
    val links = libraryLinks()
    val host = remember(vm, item.chat, item.card.id) {
        // A button in it writes a message. From here that goes to the message box, so nothing is sent to a chat out of sight.
        OpenUiHost(send = { text ->
            vm.openArtifact(latest.chat, latest.card, beside = wide)
            vm.composerText = listOf(vm.composerText.trimEnd(), text).filter { it.isNotEmpty() }.joinToString("\n\n")
            vm.focusComposer = true
            true
        }, openUrl = links)
    }
    val cards = remember(vm, item, settings.server) {
        fun change(id: String, change: (SavedCard) -> CardChoices?) =
            vm.settings.value?.server == settings.server && vm.engine.changeCard(item.chat, id, item.replies, change)
        SavedCardsHost(
            cards = mapOf(item.card.id to item.card),
            save = { card, group, picks -> vm.engine.saveCard(item.chat, card, group, picks, item.replies) },
            show = { vm.openArtifact(item.chat, it, beside = wide) },
            change = ::change,
            ask = { card, text -> vm.askAbout(item.chat, card, text, beside = wide) },
            chat = item.chat,
            drafts = vm.drafts,
        )
    }
    CompositionLocalProvider(LocalOpenUiHost provides host, LocalSavedCards provides cards) {
        key(item.key) {
            DocumentPane(
                item.card, onClose = null, Modifier.fillMaxSize().background(Palette.Background).libraryInsets(),
                full = panel?.visible == false, onFull = panel?.toggle, leading = { LibraryLeading() },
                onChat = { vm.openArtifact(item.chat, item.card, beside = wide) },
            )
        }
    }
}

@Composable
private fun LibraryFilePane(vm: MainViewModel, settings: AppSettings, selected: LibraryFile, images: LibraryImages) {
    val saves = rememberAttachmentSaves()
    Column(Modifier.fillMaxSize().libraryInsets()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).windowControlsPadding().padding(start = 4.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            LibraryLeading()
            Text(selected.label(), Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium, color = Palette.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        HorizontalDivider(color = Palette.Hairline)
        key(selected.key) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(listOfNotNull(selected.title, selected.dateLabel()).joinToString(" · "), color = Palette.TextSecondary, style = MaterialTheme.typography.bodyMedium)
                when {
                    selected.attachment != null -> OutboundAttachments(images.api, selected.chat, listOfNotNull(selected.attachment), saves, vm::usePhoto)
                    selected.videoDigest != null -> Text(stringResource(Res.string.media_missing), color = Palette.TextSecondary, style = MaterialTheme.typography.bodyMedium)
                    selected.name == null -> LibraryImage(images, selected, full = true, onUse = vm::usePhoto)
                    else -> Text(stringResource(Res.string.library_ref), color = Palette.TextSecondary, style = MaterialTheme.typography.bodyMedium)
                }
                CtaButton(stringResource(Res.string.library_open), onClick = { vm.openFileChat(selected) })
                if (selected.caption.isNotBlank()) Markdown(selected.caption, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

private fun Modifier.libraryInsets() = this

@Composable
private fun LibraryBack(@Suppress("UNUSED_PARAMETER") onBack: () -> Unit) = Unit // Windows has no system Back; the arrow and Escape do this.

@Composable
private fun libraryLinks(): (String) -> Unit = ::openExternalUrl

/** A chat can have many more rows than the active conversation window. Keep this excerpt read-only. */
@Composable
internal fun OlderFileMessage(vm: MainViewModel, settings: AppSettings, file: LibraryFile, onLatest: () -> Unit) {
    val api = remember { vm.api.forServer(settings.server) }
    var excerpt by remember { mutableStateOf<List<UiMessage>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val saves = rememberAttachmentSaves()
    val listState = rememberLazyListState()
    LaunchedEffect(retry) {
        failed = false
        try {
            excerpt = withContext(Dispatchers.IO) { api.fileContext(file) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    ScreenFrame(
        null,
        onLatest,
        header = {
            Text(file.title, style = MaterialTheme.typography.titleLarge, color = Palette.TextPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        },
    ) {
        Box(Modifier.fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize(), state = listState, verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
                item {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(Res.string.library_earlier), Modifier.weight(1f), color = Palette.TextSecondary)
                        TextButton(onClick = onLatest, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(Res.string.library_latest)) }
                    }
                }
                if (failed) item { BrowseFailure(Res.string.library_moved) { retry++ } }
                else if (excerpt == null) item { LoadingOrError(true, null) {} }
                items(excerpt.orEmpty().filter { it.text.isNotBlank() || file.belongsTo(it) }) { row ->
                    Column(Modifier.listCard().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            stringResource(if (row.role == nl.bartvandermeeren.dudan.chat.Role.User) Res.string.library_sent else Res.string.library_received),
                            style = MaterialTheme.typography.labelLarge,
                            color = LocalAccent.current.soft,
                        )
                        if (file.belongsTo(row)) {
                            when {
                                file.attachment != null -> OutboundAttachments(api, file.chat, listOfNotNull(file.attachment), saves, vm::usePhoto)
                                file.videoDigest != null -> Text(stringResource(Res.string.media_missing), color = Palette.TextSecondary, style = MaterialTheme.typography.bodyMedium)
                                file.name == null -> LibraryImage(remember { LibraryImages(api) }, file, full = true, onUse = vm::usePhoto)
                                else -> Text(file.label(), style = MaterialTheme.typography.titleMedium, color = Palette.TextPrimary)
                            }
                        }
                        if (row.text.isNotBlank()) SelectionContainer {
                            if (row.role == nl.bartvandermeeren.dudan.chat.Role.Assistant) Markdown(row.text)
                            else Text(row.text, color = Palette.TextPrimary)
                        }
                    }
                }
            }
            VerticalScrollbar(
                rememberScrollbarAdapter(listState),
                Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 8.dp, horizontal = 2.dp),
            )
        }
    }
}

private fun LibraryFile.video() = Media.Video(name.orEmpty()) { null }

@Composable
private fun LibraryFile.label() = name?.ifBlank { null } ?: stringResource(Res.string.library_photo)

private fun LibraryFile.dateLabel() = seconds?.let {
    DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date((it * 1000).toLong()))
}

@Composable
private fun LibraryIcon(file: LibraryFile) {
    BrowseBadge(
        fileIcon(file.mime, file.name.orEmpty()),
        when {
            file.mime == "application/pdf" -> Color(0xFFD04B58)
            file.mime.startsWith("audio/") -> BrowseViolet
            file.mime.startsWith("video/") -> BrowseOrange
            else -> BrowseBlue
        },
    )
}

@Composable
private fun LibraryImage(
    images: LibraryImages,
    file: LibraryFile,
    full: Boolean = false,
    gallery: Boolean = false,
    onUse: AcceptPhoto? = null,
) {
    var loading by remember(file) { mutableStateOf(true) }
    var bitmap by remember(file) { mutableStateOf(if (full) null else images.previews.get(file.key)) }
    LaunchedEffect(file) {
        try {
            if (bitmap == null) bitmap = images.slots.withPermit {
                withContext(Dispatchers.IO) {
                    val reply = file.attachment
                    if (reply != null) libraryThumbnail(images.api, reply)
                    else if (file.name == null) images.source(file)?.let {
                        ImageCodec.decodeSkiaImage(it, if (full) 1600 else LIBRARY_THUMBNAIL_DIMENSION)?.toComposeImageBitmap()
                    } else null
                }
            }
            if (!full) bitmap?.let {
                images.ratios[file.key] = it.width.toFloat() / it.height.coerceAtLeast(1)
                images.previews.put(file.key, it)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The detail screen offers verified download and retry for a returned file.
        } finally {
            loading = false
        }
    }
    val image = bitmap
    if (full && image == null && !loading) {
        Text(stringResource(Res.string.library_preview_failed), color = Palette.TextSecondary)
        return
    }
    val ratio = image?.let { it.width.toFloat() / it.height.coerceAtLeast(1) } ?: images.ratios[file.key] ?: 1f
    val frame = when {
        full -> Modifier.heightIn(max = 520.dp).aspectRatio(ratio).clip(RoundedCornerShape(14.dp))
        // Bound unusually tall screenshots and panoramas in the grid only.
        gallery -> Modifier.fillMaxWidth().aspectRatio(ratio.coerceIn(0.4f, 2.5f))
        else -> Modifier.fillMaxSize()
    }
    var expanded by remember(file) { mutableStateOf(false) }
    if (expanded && image != null) {
        MediaViewer(
            remember(image) { Media.Photo { SkiaImage.makeFromBitmap(image.asSkiaBitmap()) } },
            onClose = { expanded = false },
            onUse = onUse,
        )
    }
    Box(
        if (full && image != null) frame.clickable(onClickLabel = stringResource(Res.string.media_view)) { expanded = true } else frame,
        contentAlignment = Alignment.Center,
    ) {
        if (image != null) Image(image, null, Modifier.fillMaxSize(), contentScale = if (full) ContentScale.Fit else ContentScale.Crop)
        else if (loading) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        else LibraryIcon(file)
    }
}
