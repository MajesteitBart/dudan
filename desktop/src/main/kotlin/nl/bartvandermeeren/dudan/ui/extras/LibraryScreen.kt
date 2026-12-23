package nl.bartvandermeeren.dudan.ui.extras

import androidx.compose.foundation.Image
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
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
import nl.bartvandermeeren.dudan.chat.LibraryFile
import nl.bartvandermeeren.dudan.chat.LibraryPager
import nl.bartvandermeeren.dudan.chat.UiMessage
import nl.bartvandermeeren.dudan.chat.fileContext
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.contentImages
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.LocalChatPanel
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.chat.AcceptPhoto
import nl.bartvandermeeren.dudan.ui.chat.LIBRARY_THUMBNAIL_DIMENSION
import nl.bartvandermeeren.dudan.ui.chat.LocalProfileDir
import nl.bartvandermeeren.dudan.ui.chat.Media
import nl.bartvandermeeren.dudan.ui.chat.MediaViewer
import nl.bartvandermeeren.dudan.ui.chat.OutboundAttachments
import nl.bartvandermeeren.dudan.ui.chat.libraryThumbnail
import nl.bartvandermeeren.dudan.ui.chat.rememberAttachmentSaves
import nl.bartvandermeeren.dudan.ui.components.CtaButton
import nl.bartvandermeeren.dudan.ui.components.ImageCodec
import nl.bartvandermeeren.dudan.ui.components.Markdown
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.components.fileIcon
import nl.bartvandermeeren.dudan.ui.components.glass
import nl.bartvandermeeren.dudan.ui.components.pane
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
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
    val pager = LibraryPager(api, source, unnamed, chat)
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
    val focus = LocalFocusManager.current
    val grid = rememberLazyStaggeredGridState()
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableIntStateOf(0) }
    var open by remember { mutableStateOf<LibraryFile?>(null) }
    var request by remember(cache) { mutableIntStateOf(0) }
    var checking by remember(cache) { mutableStateOf(!cache.loaded) }
    var failed by remember(cache) { mutableStateOf(false) }
    val entries = cache.entries
    val saves = rememberAttachmentSaves()
    val wide = LocalChatPanel.current != null
    var sourceChat by rememberSaveable { mutableStateOf<String?>(null) }
    val matching by remember(cache) {
        derivedStateOf {
            entries.values.filter { (filter == 0 || it.photo == (filter == 1)) && it.matches(query) }
                .sortedByDescending { it.seconds }
        }
    }
    val byChat = remember(matching) { matching.groupBy { it.chat } }
    val activeChat = sourceChat?.takeIf { wide && it in byChat }
    val shown = byChat[activeChat] ?: matching
    LaunchedEffect(query, filter, activeChat) { if (open == null) grid.scrollToItem(0) }

    val controls: @Composable () -> Unit = {
        BrowseSearch(query, stringResource(if (thisChat) Res.string.library_this_search else Res.string.library_search)) {
            query = it
            sourceChat = null
            open = null
        }
        BrowseFilters(listOf(Res.string.browse_all, Res.string.attach_photos, Res.string.skill_files), filter) {
            filter = it
            sourceChat = null
            open = null
        }
    }
    val directory: @Composable () -> Unit = {
        Column(Modifier.fillMaxSize()) {
            controls()
            LazyColumn {
                if (!thisChat) item {
                    DirectoryRow(stringResource(Res.string.library_scope), activeChat == null, count = matching.size) {
                        sourceChat = null
                        open = null
                    }
                }
                items(byChat.keys.toList(), key = { it }) { id ->
                    val files = byChat.getValue(id)
                    DirectoryRow(files.first().title.ifBlank { unnamed }, thisChat || activeChat == id, count = files.size) {
                        sourceChat = id
                        open = null
                    }
                }
            }
        }
    }

    LaunchedEffect(cache, request) {
        if (cache.loaded && request == 0) return@LaunchedEffect
        checking = true
        failed = false
        try {
            cache.pager.load(!cache.loaded, { file, src -> images.sources.put(file.key, src) }) { added ->
                for (file in added) if (file.key !in entries) entries[file.key] = file
                cache.more = cache.pager.hasMore
                cache.incomplete = cache.pager.incomplete
            }
            cache.loaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
            cache.loaded = false
        } finally {
            checking = false
        }
    }

    var playing by remember(cache) { mutableStateOf<Media?>(null) }
    playing?.let { MediaViewer(it, onClose = { playing = null }, onUse = vm::usePhoto) }

    val selected = open
    if (selected != null) {
        ScreenFrame(stringResource(Res.string.library_title), onBack = { open = null }, sidebar = directory) {
            Column(Modifier.fillMaxSize()) {
                BrowsePager(shown.indexOf(selected), shown.size) { open = shown[it] }
                key(selected.key) {
                    val scroll = rememberScrollState()
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        Column(
                            Modifier.verticalScroll(scroll).padding(bottom = 16.dp).listCard().padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            if (selected.attachment == null) {
                                Text(selected.label(), color = Palette.TextPrimary, style = MaterialTheme.typography.titleLarge)
                            }
                            Text(
                                listOfNotNull(selected.title, selected.dateLabel()).joinToString(" · "),
                                color = Palette.TextSecondary,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            when {
                                selected.attachment != null -> OutboundAttachments(images.api, selected.chat, listOfNotNull(selected.attachment), saves, vm::usePhoto)
                                selected.videoDigest != null -> Text(stringResource(Res.string.media_missing), color = Palette.TextSecondary, style = MaterialTheme.typography.bodyMedium)
                                selected.name == null -> LibraryImage(images, selected, full = true, onUse = vm::usePhoto)
                                else -> Text(stringResource(Res.string.library_ref), color = Palette.TextSecondary, style = MaterialTheme.typography.bodyMedium)
                            }
                            CtaButton(stringResource(Res.string.library_open), onClick = { vm.openFileChat(selected) })
                            if (selected.caption.isNotBlank()) Markdown(selected.caption, style = MaterialTheme.typography.bodyMedium)
                        }
                        VerticalScrollbar(
                            rememberScrollbarAdapter(scroll),
                            Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 8.dp, horizontal = 2.dp),
                        )
                    }
                }
            }
        }
        return
    }

    ScreenFrame(
        stringResource(Res.string.library_title),
        onBack,
        sidebar = directory,
        action = {
            if (checking) CircularProgressIndicator(Modifier.padding(12.dp).size(24.dp), strokeWidth = 2.dp)
            else PlainIconButton(Icons.Rounded.Refresh, stringResource(Res.string.browse_refresh), onClick = { refresh++ })
        },
    ) {
        Column(Modifier.fillMaxSize()) {
            if (!wide) controls()
            Row(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    byChat[activeChat]?.first()?.title ?: when {
                        cache.more -> stringResource(Res.string.library_recent)
                        thisChat -> stringResource(Res.string.library_chat)
                        else -> stringResource(Res.string.library_scope)
                    },
                    Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.TextSecondary,
                )
                Text(
                    if (checking && shown.isEmpty()) stringResource(Res.string.library_searching)
                    else stringResource(Res.string.library_count, shown.size),
                    style = MaterialTheme.typography.labelLarge,
                    color = LocalAccent.current.soft,
                )
            }
            val gallery = filter == 1
            val gap = if (gallery) 7.dp else 10.dp
            LazyVerticalStaggeredGrid(
                columns = StaggeredGridCells.Adaptive(if (gallery) 145.dp else 320.dp),
                state = grid,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(16.dp),
                horizontalArrangement = Arrangement.spacedBy(gap),
                verticalItemSpacing = gap,
            ) {
                if (shown.isEmpty() && !checking && !failed && !cache.incomplete) item(span = StaggeredGridItemSpan.FullLine) {
                    Text(
                        stringResource(
                            when {
                                cache.more -> Res.string.library_no_recent
                                entries.isEmpty() -> Res.string.library_empty
                                else -> Res.string.browse_empty
                            },
                        ),
                        Modifier.padding(12.dp),
                        color = Palette.TextSecondary,
                    )
                }
                items(shown, key = { it.key }) { file ->
                    val name = file.label()
                    val date = file.dateLabel()
                    // A tall photo can be on screen before its caption enters the viewport.
                    val cell = Modifier.fillMaxWidth().glass(RoundedCornerShape(if (gallery) 16.dp else 22.dp))
                        .clickable(role = Role.Button) {
                            focus.clearFocus()
                            open = file
                        }
                        .clearAndSetSemantics { contentDescription = listOfNotNull(name, file.title, date).joinToString(", ") }
                    if (gallery) {
                        Column(cell) {
                            LibraryImage(images, file, gallery = true)
                            FileLabel(name, file.title, date, Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
                        }
                    } else {
                        Row(cell.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(gap)) {
                            if (file.photo) Box(Modifier.size(60.dp).pane(RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
                                LibraryImage(images, file)
                            } else LibraryIcon(file)
                            FileLabel(name, file.title, date, Modifier.weight(1f))
                        }
                    }
                }
                if (!checking && (failed || cache.incomplete)) item(span = StaggeredGridItemSpan.FullLine) {
                    BrowseFailure(Res.string.library_partial) { if (failed) request++ else refresh++ }
                }
                if (!checking && !failed && cache.more) item(span = StaggeredGridItemSpan.FullLine) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        TextButton(
                            onClick = { request++ },
                            modifier = Modifier.glass(RoundedCornerShape(24.dp)).heightIn(min = 48.dp),
                            contentPadding = PaddingValues(horizontal = 24.dp),
                        ) {
                            Text(stringResource(Res.string.library_load_more), color = Palette.TextPrimary)
                        }
                    }
                }
                if (thisChat) item(span = StaggeredGridItemSpan.FullLine) {
                    TextButton(onClick = { vm.screen = Screen.Library }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(Res.string.library_more))
                    }
                }
            }
        }
    }
}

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

// The same three lines in every cell keep rows aligned as the text size changes.
@Composable
private fun FileLabel(name: String, chat: String, date: String?, modifier: Modifier) {
    Column(modifier) {
        Text(
            name,
            style = MaterialTheme.typography.titleMedium,
            color = Palette.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
        )
        Text(
            chat,
            style = MaterialTheme.typography.bodySmall,
            color = Palette.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            date.orEmpty(),
            style = MaterialTheme.typography.bodySmall,
            color = Palette.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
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
    val profile = LocalProfileDir.current
    LaunchedEffect(file) {
        try {
            if (bitmap == null) bitmap = images.slots.withPermit {
                withContext(Dispatchers.IO) {
                    val reply = file.attachment
                    if (reply != null) libraryThumbnail(profile, images.api, reply)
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
