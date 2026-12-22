package nl.bartvandermeeren.dudan.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.OutboundAttachment
import nl.bartvandermeeren.dudan.desktop.DesktopFiles
import nl.bartvandermeeren.dudan.desktop.platform.LocalFileReveal
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.components.Attachment
import nl.bartvandermeeren.dudan.ui.components.ImageCodec
import nl.bartvandermeeren.dudan.ui.components.LocalWindowChrome
import nl.bartvandermeeren.dudan.ui.components.Overlay
import nl.bartvandermeeren.dudan.ui.components.windowDragRegion
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.skia.Image

internal sealed interface Media {
    class Photo(val draftId: Long? = null, val load: suspend () -> Image?) : Media
    class Video(val name: String, val local: suspend () -> File?) : Media
    class ReturnedVideo(val api: HermesApi, val file: OutboundAttachment) : Media
}

internal fun Attachment.media(): Media? {
    if (file == null) {
        return Media.Photo(id) {
            skiaImage
                ?: sourceFile?.let { ImageCodec.decodeSkiaImage(it, 2048) }
                ?: image?.let { ImageCodec.decodeSkiaImage(it.bytes, 2048) }
        }
    }
    return if (file.mime.startsWith("video/") && sourceFile != null) Media.Video(file.name) { sourceFile } else null
}

internal fun historyPhoto(source: String) = Media.Photo {
    // A transcript must never supply a device-local path.
    if (source.startsWith("data:image/") || source.startsWith("https://") || source.startsWith("http://")) {
        ImageCodec.decodeSkiaImage(source, 2048)
    } else null
}

internal typealias AcceptPhoto = (Long?, Image, String) -> Boolean

@Composable
internal fun MediaViewer(media: Media, onClose: () -> Unit, onUse: AcceptPhoto? = null) {
    var retry by remember(media) { mutableIntStateOf(0) }
    var back by remember(media) { mutableStateOf(onClose) }
    val profile = LocalProfileDir.current
    Overlay(onDismiss = { back() }, scrim = Color.Black.copy(alpha = 0.85f), fullBleed = true) {
        val accent = LocalAccent.current.soft
        val base = Color(0xff080b11)
        CompositionLocalProvider(LocalContentColor provides Color.White) {
            Box(
                Modifier.fillMaxSize().background(base)
                    .background(Brush.verticalGradient(listOf(accent.copy(alpha = .14f), Color.Transparent, accent.copy(alpha = .1f)))),
                contentAlignment = Alignment.Center,
            ) {
                key(media, retry) {
                    var image by remember { mutableStateOf<Image?>(null) }
                    var video by remember { mutableStateOf<File?>(null) }
                    var failure by remember { mutableStateOf<StringResource?>(null) }
                    LaunchedEffect(Unit) {
                        try {
                            when (media) {
                                is Media.Photo -> image = withContext(Dispatchers.IO) { media.load() } ?: error("No image")
                                is Media.Video -> {
                                    video = withContext(Dispatchers.IO) { media.local() }
                                    if (video == null) failure = Res.string.media_missing
                                }
                                is Media.ReturnedVideo -> withVerifiedFile(profile, media.api, media.file) { temp ->
                                    withContext(Dispatchers.Main) { video = temp }
                                    awaitCancellation()
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            failure = Res.string.media_error
                        }
                    }
                    val loaded = image
                    if (loaded != null && media is Media.Photo) {
                        PhotoEditor(loaded, media.draftId, onUse, onClose) { back = it }
                    } else {
                        val chromeEnd = LocalWindowChrome.current.controlsWidth
                        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                            Row(
                                Modifier.fillMaxWidth()
                                    .padding(start = 8.dp, end = 8.dp + chromeEnd, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, stringResource(Res.string.action_close)) }
                                Text(
                                    when (media) {
                                        is Media.Video -> media.name
                                        is Media.ReturnedVideo -> media.file.name
                                        else -> stringResource(Res.string.library_photo)
                                    },
                                    Modifier.weight(1f).windowDragRegion().padding(horizontal = 8.dp, vertical = 10.dp),
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.MiddleEllipsis,
                                )
                            }
                            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                val file = video
                                val problem = failure
                                when {
                                    problem != null -> Column(Modifier.padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(stringResource(problem))
                                        if (problem != Res.string.media_missing) TextButton(onClick = { retry++ }) {
                                            Text(stringResource(Res.string.action_retry), color = accent)
                                        }
                                    }
                                    file != null -> Column(
                                        Modifier.padding(28.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(14.dp),
                                    ) {
                                        Icon(Icons.Outlined.Movie, null, tint = accent, modifier = Modifier.size(56.dp))
                                        Text(
                                            when (media) {
                                                is Media.Video -> media.name
                                                is Media.ReturnedVideo -> media.file.name
                                                else -> file.name
                                            },
                                            style = MaterialTheme.typography.titleMedium,
                                            color = Color.White,
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                            Button(
                                                onClick = { DesktopFiles.openMedia(file) },
                                                colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.Black),
                                            ) {
                                                Icon(Icons.AutoMirrored.Outlined.OpenInNew, null, modifier = Modifier.size(18.dp))
                                                Text(stringResource(Res.string.desktop_video_open), modifier = Modifier.padding(start = 6.dp))
                                            }
                                            val reveal = LocalFileReveal.current
                                            if (media is Media.Video && reveal != null) {
                                                OutlinedButton(onClick = { reveal.show(file) }) {
                                                    Icon(Icons.Outlined.FolderOpen, null, modifier = Modifier.size(18.dp))
                                                    Text(stringResource(Res.string.desktop_show_in_folder), modifier = Modifier.padding(start = 6.dp))
                                                }
                                            }
                                        }
                                    }
                                    else -> CircularProgressIndicator(color = accent)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
