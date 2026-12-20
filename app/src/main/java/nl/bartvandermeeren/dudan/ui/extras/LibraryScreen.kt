package nl.bartvandermeeren.dudan.ui.extras

import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.staggeredgrid.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import nl.bartvandermeeren.dudan.ui.chat.Media
import nl.bartvandermeeren.dudan.ui.chat.MediaViewer
import nl.bartvandermeeren.dudan.ui.chat.playbackMime
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.chat.*
import nl.bartvandermeeren.dudan.data.PushWakes
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.contentImages
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.LocalChatPanel
import nl.bartvandermeeren.dudan.ui.Screen
import nl.bartvandermeeren.dudan.ui.chat.LIBRARY_THUMBNAIL_DIMENSION
import nl.bartvandermeeren.dudan.ui.chat.OutboundAttachments
import nl.bartvandermeeren.dudan.ui.chat.libraryThumbnail
import nl.bartvandermeeren.dudan.ui.chat.rememberAttachmentSaves
import nl.bartvandermeeren.dudan.ui.components.*
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import java.text.DateFormat
import java.util.Date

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

internal class LibraryImages(val api: HermesApi) {
    val slots = Semaphore(2)
    // Keep the layout stable when returning to a photo whose bitmap has been evicted.
    val ratios = mutableMapOf<List<Any>, Float>()
    val sources = object : LruCache<List<Any>, String>(12 * 1024 * 1024) {
        override fun sizeOf(key: List<Any>, value: String) = value.length * 2
    }
    val previews = object : LruCache<List<Any>, ImageBitmap>(10 * 1024 * 1024) {
        override fun sizeOf(key: List<Any>, value: ImageBitmap) = value.width * value.height * 4
    }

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
    val unnamed = stringResource(R.string.library_unnamed)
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
        BrowseSearch(query, stringResource(if (thisChat) R.string.library_this_search else R.string.library_search)) {
            query = it
            sourceChat = null
            open = null
        }
        BrowseFilters(listOf(R.string.browse_all, R.string.attach_photos, R.string.skill_files), filter) {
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
                    DirectoryRow(stringResource(R.string.library_scope), activeChat == null, count = matching.size) {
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
            cache.pager.load(!cache.loaded, { file, source -> images.sources.put(file.key, source) }) { added ->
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
    playing?.let { MediaViewer(it, onClose = { playing = null }) }
    val selected = open
    if (selected != null) {
        ScreenFrame(stringResource(R.string.library_title), onBack = { open = null }, sidebar = directory) {
            Column(Modifier.fillMaxSize()) {
                BrowsePager(shown.indexOf(selected), shown.size) { open = shown[it] }
                key(selected.key) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp).listCard().padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        if (selected.attachment == null) Text(selected.label(), color = Palette.TextPrimary, style = MaterialTheme.typography.titleLarge)
                        Text(listOfNotNull(selected.title, selected.dateLabel()).joinToString(" · "),
                            color = Palette.TextSecondary, style = MaterialTheme.typography.bodyMedium)
                        when {
                            selected.attachment != null -> OutboundAttachments(images.api, selected.chat, listOfNotNull(selected.attachment), saves)
                            selected.videoDigest != null -> TextButton(onClick = { playing = selected.video(vm, settings) }) {
                                Text(stringResource(R.string.media_play))
                            }
                            selected.name == null -> LibraryImage(images, selected, full = true)
                            else -> Text(stringResource(R.string.library_ref), color = Palette.TextSecondary, style = MaterialTheme.typography.bodyMedium)
                        }
                        CtaButton(stringResource(R.string.library_open), onClick = { vm.openFileChat(selected) })
                        if (selected.caption.isNotBlank()) Markdown(selected.caption, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
        return
    }

    ScreenFrame(stringResource(R.string.library_title), onBack, sidebar = directory, action = {
        if (checking) CircularProgressIndicator(Modifier.padding(12.dp).size(24.dp), strokeWidth = 2.dp)
        else PlainIconButton(Icons.Rounded.Refresh, stringResource(R.string.browse_refresh), onClick = { refresh++ })
    }) {
        Column(Modifier.fillMaxSize().imePadding()) {
            if (!wide) controls()
            Row(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(byChat[activeChat]?.first()?.title ?: when {
                    cache.more -> stringResource(R.string.library_recent)
                    thisChat -> stringResource(R.string.library_chat)
                    else -> stringResource(R.string.library_scope)
                }, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
                Text(if (checking && shown.isEmpty()) stringResource(R.string.library_searching)
                    else stringResource(R.string.library_count, shown.size),
                    style = MaterialTheme.typography.labelLarge, color = LocalAccent.current.soft)
            }
            val gallery = filter == 1
            val gap = if (gallery) 7.dp else 10.dp
            RefreshList(checking, { refresh++ }, Modifier.weight(1f)) {
                LazyVerticalStaggeredGrid(columns = StaggeredGridCells.Adaptive(if (gallery) 145.dp else 320.dp), state = grid,
                    modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(gap), verticalItemSpacing = gap) {
                    if (shown.isEmpty() && !checking && !failed && !cache.incomplete) item(span = StaggeredGridItemSpan.FullLine) {
                        Text(stringResource(when {
                            cache.more -> R.string.library_no_recent
                            entries.isEmpty() -> R.string.library_empty
                            else -> R.string.browse_empty
                        }),
                            Modifier.padding(12.dp), color = Palette.TextSecondary)
                    }
                    items(shown, key = { it.key }) { file ->
                        val name = file.label()
                        val date = file.dateLabel()
                        // A tall photo can be on screen before its caption enters the viewport.
                        val cell = Modifier.fillMaxWidth().glass(RoundedCornerShape(if (gallery) 16.dp else 22.dp))
                            .clickable(role = Role.Button) {
                                focus.clearFocus()
                                open = file
                                if (file.videoDigest != null) playing = file.video(vm, settings)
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
                        BrowseFailure(R.string.library_partial) { if (failed) request++ else refresh++ }
                    }
                    if (!checking && !failed && cache.more) item(span = StaggeredGridItemSpan.FullLine) {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            TextButton(onClick = { request++ }, modifier = Modifier.glass(RoundedCornerShape(24.dp)).heightIn(min = 48.dp),
                                contentPadding = PaddingValues(horizontal = 24.dp)) {
                                Text(stringResource(R.string.library_load_more), color = Palette.TextPrimary)
                            }
                        }
                    }
                    if (thisChat) item(span = StaggeredGridItemSpan.FullLine) {
                        TextButton(onClick = { vm.screen = Screen.Library }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(stringResource(R.string.library_more))
                        }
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
    ScreenFrame(null, onLatest, header = {
        Text(file.title, style = MaterialTheme.typography.titleLarge, color = Palette.TextPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }) {
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.library_earlier), Modifier.weight(1f), color = Palette.TextSecondary)
                    TextButton(onClick = onLatest, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.library_latest)) }
                }
            }
            if (failed) item { BrowseFailure(R.string.library_moved) { retry++ } }
            else if (excerpt == null) item { LoadingOrError(true, null) {} }
            items(excerpt.orEmpty().filter { it.text.isNotBlank() || file.belongsTo(it) }) { row ->
                Column(Modifier.listCard().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(if (row.role == nl.bartvandermeeren.dudan.chat.Role.User) R.string.library_sent else R.string.library_received),
                        style = MaterialTheme.typography.labelLarge, color = LocalAccent.current.soft)
                    if (file.belongsTo(row)) {
                        when {
                            file.attachment != null -> OutboundAttachments(api, file.chat, listOfNotNull(file.attachment), saves)
                            file.videoDigest != null -> {
                                var show by remember { mutableStateOf(false) }
                                TextButton(onClick = { show = true }) { Text(stringResource(R.string.media_play)) }
                                if (show) MediaViewer(remember { file.video(vm, settings) }, onClose = { show = false })
                            }
                            file.name == null -> LibraryImage(remember { LibraryImages(api) }, file, full = true)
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
    }
}

private fun LibraryFile.video(vm: MainViewModel, settings: AppSettings) = Media.Video(name.orEmpty()) {
    vm.videos.findDigest(PushWakes.accountOf(settings.server), chat, videoDigest.orEmpty())?.let(android.net.Uri::fromFile)
}

@Composable
private fun LibraryFile.label() = name?.ifBlank { null } ?: stringResource(R.string.library_photo)

private fun LibraryFile.dateLabel() = seconds?.let {
    DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date((it * 1000).toLong()))
}

// The same three lines in every cell keep rows aligned as the system font size changes.
@Composable
private fun FileLabel(name: String, chat: String, date: String?, modifier: Modifier) {
    Column(modifier) {
        Text(name, style = MaterialTheme.typography.titleMedium, color = Palette.TextPrimary,
            maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
        Text(chat, style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(date.orEmpty(), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun LibraryIcon(file: LibraryFile) {
    val mime = file.attachment?.playbackMime ?: file.mime
    BrowseBadge(fileIcon(mime, file.name.orEmpty()), when {
        mime == "application/pdf" -> Color(0xFFD04B58)
        mime.startsWith("audio/") -> BrowseViolet
        mime.startsWith("video/") -> BrowseOrange
        else -> BrowseBlue
    })
}

@Composable
private fun LibraryImage(images: LibraryImages, file: LibraryFile, full: Boolean = false, gallery: Boolean = false) {
    val context = LocalContext.current
    var loading by remember(file) { mutableStateOf(true) }
    var bitmap by remember(file) { mutableStateOf(if (full) null else images.previews.get(file.key)) }
    LaunchedEffect(file) {
        try {
            if (bitmap == null) bitmap = images.slots.withPermit {
                withContext(Dispatchers.IO) {
                    val reply = file.attachment
                    if (reply != null) libraryThumbnail(context, images.api, reply)
                    else if (file.name == null) images.source(file)?.let {
                        ImageCodec.decodeThumbnail(context, it, if (full) 1600 else LIBRARY_THUMBNAIL_DIMENSION)?.asImageBitmap()
                    } else null
                }
            }
            if (!full) bitmap?.let {
                images.ratios[file.key] = it.width.toFloat() / it.height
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
        Text(stringResource(R.string.library_preview_failed), color = Palette.TextSecondary)
        return
    }
    val ratio = image?.let { it.width.toFloat() / it.height } ?: images.ratios[file.key] ?: 1f
    val frame = when {
        full -> Modifier.heightIn(max = 520.dp).aspectRatio(ratio).clip(RoundedCornerShape(14.dp))
        // Bound unusually tall screenshots and panoramas in the grid only.
        gallery -> Modifier.fillMaxWidth().aspectRatio(ratio.coerceIn(0.4f, 2.5f))
        else -> Modifier.fillMaxSize()
    }
    var expanded by remember(file) { mutableStateOf(false) }
    if (expanded && image != null) {
        MediaViewer(remember(image) { Media.Photo { image.asAndroidBitmap() } }, onClose = { expanded = false })
    }
    Box(if (full && image != null) frame.clickable(onClickLabel = stringResource(R.string.media_view)) { expanded = true } else frame,
        contentAlignment = Alignment.Center) {
        if (image != null) Image(image, null, Modifier.fillMaxSize(), contentScale = if (full) ContentScale.Fit else ContentScale.Crop)
        else if (loading) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        else LibraryIcon(file)
    }
}
