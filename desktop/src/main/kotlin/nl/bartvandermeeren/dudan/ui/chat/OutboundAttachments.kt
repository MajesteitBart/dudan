package nl.bartvandermeeren.dudan.ui.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.OutboundAttachment
import nl.bartvandermeeren.dudan.desktop.DesktopFiles
import nl.bartvandermeeren.dudan.desktop.platform.LocalFileReveal
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.components.FileKind
import nl.bartvandermeeren.dudan.ui.components.ImageCodec
import nl.bartvandermeeren.dudan.ui.components.ImageLimits
import nl.bartvandermeeren.dudan.ui.components.formatBytes
import nl.bartvandermeeren.dudan.ui.components.pane
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.skia.Image as SkiaImage

private const val PREVIEW_MAX_DIMENSION = 1600
internal const val LIBRARY_THUMBNAIL_DIMENSION = 512

private data class CachedPreview(val skia: SkiaImage, val bitmap: ImageBitmap)

/** Decoded previews by SHA-256, so scrolling back to an image doesn't download it again. */
private val previewCache = object : LinkedHashMap<String, CachedPreview>(32, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPreview>?) = size > 32
}

private val noPreview = java.util.Collections.synchronizedSet(mutableSetOf<String>())
private val previewDecodes = Semaphore(1)

/** The folder of the profile on screen, which also holds the temporary copies of its returned files. */
internal val LocalProfileDir = staticCompositionLocalOf<File> { error("Returned files need a profile; see DudanSurface") }

/**
 * Files the agent returned with an answer; see docs/outbound-attachments.md. Images render inline
 * at their own aspect ratio and open in MediaViewer/PhotoEditor when clicked; every file has
 * Save file + Show in folder.
 */
@Composable
fun OutboundAttachments(
    api: HermesApi,
    sessionId: String,
    attachments: List<OutboundAttachment>,
    saves: AttachmentSaves,
    onUse: AcceptPhoto? = null,
    onRead: ((OutboundAttachment) -> Unit)? = null,
) {
    // Metadata names its chat; a file listed under another chat doesn't show in this one.
    attachments.filter { it.sessionId == sessionId }.forEach { file ->
        key(file.inputId, file.index, file.sha256) { OutboundAttachmentItem(api, file, saves, onRead, onUse) }
    }
}

/** The saves of one message list. They run until the list leaves the screen, which is when the chat closes. */
@Composable
fun rememberAttachmentSaves(): AttachmentSaves {
    val scope = rememberCoroutineScope()
    return remember(scope) { AttachmentSaves(scope) }
}

/**
 * Saves of returned files. A file downloads beside the name the user picked and replaces it only once
 * its size and SHA-256 check out, so a failed save never leaves half a file, or costs the one it would
 * have overwritten.
 */
@Stable
class AttachmentSaves(private val scope: CoroutineScope) {
    sealed interface State {
        data object Saving : State
        data class Saved(val file: File) : State
        data class Failed(val message: StringResource) : State
    }

    private data class Key(val sessionId: String, val inputId: String, val index: Int, val sha256: String)

    private val states = mutableStateMapOf<Key, State>()

    private fun keyOf(file: OutboundAttachment) = Key(file.sessionId, file.inputId, file.index, file.sha256)

    operator fun get(file: OutboundAttachment): State? = states[keyOf(file)]

    /** Saves [file] as [target]. While a save of the same file runs, another doesn't start. */
    fun start(api: HermesApi, file: OutboundAttachment, target: File) {
        val key = keyOf(file)
        if (states[key] == State.Saving) return
        states[key] = State.Saving
        scope.launch {
            states[key] = try {
                save(api, file, target)
                State.Saved(target)
            } catch (e: CancellationException) {
                states.remove(key)
                throw e
            } catch (e: Exception) {
                State.Failed(problemFor(e, Res.string.attachment_save_failed))
            }
        }
    }

    private suspend fun save(api: HermesApi, file: OutboundAttachment, target: File) {
        val partial = withContext(Dispatchers.IO) { File.createTempFile(".dudan-", ".part", target.absoluteFile.parentFile) }
        try {
            api.downloadAttachment(file, partial)
            withContext(Dispatchers.IO) { Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING) }
        } finally {
            withContext(Dispatchers.IO) { partial.delete() }
        }
    }
}

@Composable
private fun OutboundAttachmentItem(
    api: HermesApi,
    file: OutboundAttachment,
    saves: AttachmentSaves,
    onRead: ((OutboundAttachment) -> Unit)?,
    onUse: AcceptPhoto?,
) {
    var expanded by remember { mutableStateOf<Media?>(null) }
    expanded?.let { MediaViewer(it, onClose = { expanded = null }, onUse = onUse) }

    val wantsPreview = !file.isMarkdown && file.previewable && file.sha256 !in noPreview
    var preview by remember { mutableStateOf(if (wantsPreview) synchronized(previewCache) { previewCache[file.sha256] } else null) }
    var loading by remember { mutableStateOf(wantsPreview && preview == null) }
    var previewProblem by remember { mutableStateOf<StringResource?>(null) }
    var retry by remember { mutableIntStateOf(0) }

    val state = saves[file]
    val saving = state == AttachmentSaves.State.Saving
    val title = stringResource(Res.string.attachment_save)
    val profile = LocalProfileDir.current

    LaunchedEffect(api, file, retry) {
        if (!wantsPreview || preview != null) return@LaunchedEffect
        loading = true
        previewProblem = null
        try {
            val decoded = withVerifiedFile(profile, api, file) { temp ->
                previewDecodes.withPermit { decodePreview(temp, PREVIEW_MAX_DIMENSION) }
            }
            synchronized(previewCache) { previewCache[file.sha256] = decoded }
            preview = decoded
        } catch (e: CancellationException) {
            throw e
        } catch (_: NoPreview) {
            noPreview += file.sha256
        } catch (e: Exception) {
            previewProblem = problemFor(e, Res.string.attachment_unavailable)
        } finally {
            loading = false
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(
            Modifier
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .pane(RoundedCornerShape(20.dp), Palette.ChromeSolid)
                .then(
                    when {
                        file.isMarkdown && onRead != null -> Modifier.clickable(onClickLabel = stringResource(Res.string.attachment_read)) { onRead(file) }
                        preview != null -> Modifier.clickable(onClickLabel = stringResource(Res.string.media_view)) {
                            expanded = Media.Photo { preview?.skia }
                        }
                        DesktopFiles.safeVideoExtension(file.mime) != null -> Modifier.clickable(onClickLabel = stringResource(Res.string.media_play)) {
                            expanded = Media.ReturnedVideo(api, file)
                        }
                        else -> Modifier
                    },
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            preview?.let { item ->
                Image(
                    item.bitmap,
                    contentDescription = file.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .heightIn(max = 320.dp)
                        .aspectRatio(item.bitmap.width.toFloat() / item.bitmap.height.coerceAtLeast(1)),
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FileKind(file.mime, file.name)
                Column(Modifier.weight(1f)) {
                    Text(file.name, style = MaterialTheme.typography.labelLarge, color = Palette.TextPrimary, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    val size = formatBytes(file.size)
                    Text(if (file.isMarkdown && onRead != null) stringResource(Res.string.attachment_read) + " \u00b7 $size" else size,
                        style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
                }
                val reveal = LocalFileReveal.current
                if (state is AttachmentSaves.State.Saved && reveal != null) {
                    TextButton(onClick = { reveal.show(state.file) }) {
                        Text(stringResource(Res.string.desktop_show_in_folder))
                    }
                }
                TextButton(
                    onClick = { DesktopFiles.saveAs(title, file.name)?.let { saves.start(api, file, it) } },
                    enabled = !saving,
                ) {
                    Text(title)
                }
            }
            if (loading || saving) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        previewProblem?.let { message ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(message), style = MaterialTheme.typography.bodySmall, color = Palette.Danger, modifier = Modifier.weight(1f, fill = false))
                if (message != Res.string.attachment_gone) {
                    TextButton(onClick = { retry++ }) { Text(stringResource(Res.string.action_retry)) }
                }
            }
        }
        when (state) {
            is AttachmentSaves.State.Failed -> if (state.message != previewProblem) {
                Text(stringResource(state.message), style = MaterialTheme.typography.bodySmall, color = Palette.Danger)
            }
            is AttachmentSaves.State.Saved -> Text(stringResource(Res.string.attachment_saved), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
            AttachmentSaves.State.Saving, null -> Unit
        }
    }
}

internal fun problemFor(error: Exception, otherwise: StringResource): StringResource =
    if (error is HermesApi.HermesException && error.status in setOf(404, 410)) Res.string.attachment_gone else otherwise

/**
 * Downloads [file] into a private temporary file in [profile], runs [use] on the verified copy off the main thread,
 * and deletes it again even when cancelled or failing.
 */
internal suspend fun <T> withVerifiedFile(profile: File, api: HermesApi, file: OutboundAttachment, use: suspend (File) -> T): T {
    val temp = withContext(Dispatchers.IO) { AttachmentTemp.create(profile, file.mime) }
    try {
        api.downloadAttachment(file, temp)
        withContext(Dispatchers.IO) { DesktopFiles.markFromWeb(temp) }
        return withContext(Dispatchers.IO) { use(temp) }
    } finally {
        temp.delete()
    }
}

/** Grid previews use the same size, digest and pixel checks as the chat, with a tighter data budget. */
internal suspend fun libraryThumbnail(profile: File, api: HermesApi, file: OutboundAttachment): ImageBitmap? {
    if (!file.previewable || file.size > 2L * 1024 * 1024) return null
    synchronized(previewCache) { previewCache[file.sha256]?.bitmap }?.let { return it }
    return withVerifiedFile(profile, api, file) { temp ->
        previewDecodes.withPermit { decodePreview(temp, LIBRARY_THUMBNAIL_DIMENSION).bitmap }
    }
}

private object AttachmentTemp {
    private val swept = mutableSetOf<File>()

    @Synchronized
    fun create(profile: File, mime: String): File {
        val dir = File(profile, "cache/attachments").apply { mkdirs() }
        if (swept.add(dir)) dir.listFiles()?.forEach { it.delete() }
        val ext = DesktopFiles.safeTempExtension(mime)
        return File.createTempFile("attachment-", ".$ext", dir)
    }
}

private class NoPreview(message: String) : IOException(message)

private fun decodePreview(file: File, maxDimension: Int): CachedPreview {
    val maxPixels = file.inputStream().buffered().use(ImageLimits::maxPixels)
    val bytes = file.readBytes()
    val raw = runCatching { SkiaImage.makeFromEncoded(bytes) }.getOrNull() ?: throw NoPreview("Invalid image")
    if (!ImageLimits.allows(raw.width, raw.height, maxPixels)) throw NoPreview("Unsupported image size")
    val scaled = ImageCodec.decodeSkiaImage(bytes, maxDimension) ?: throw NoPreview("Decode failed")
    return CachedPreview(scaled, scaled.toComposeImageBitmap())
}
