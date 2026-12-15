package nl.bartvandermeeren.dudan.ui.chat

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.VideoView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.OutboundAttachment
import nl.bartvandermeeren.dudan.ui.components.Attachment
import nl.bartvandermeeren.dudan.ui.components.ImageCodec
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent

internal sealed interface Media {
    class Photo(val draftId: Long? = null, val load: suspend (Context) -> Bitmap?) : Media
    class Video(val name: String, val local: suspend () -> Uri?) : Media
    class ReturnedVideo(val api: HermesApi, val file: OutboundAttachment) : Media
}

internal fun Attachment.media(): Media? {
    if (file == null) return Media.Photo(id) { context -> bitmap ?: uri?.let { ImageCodec.decodeUri(context, it, 2048) } }
    return if (file.mime.startsWith("video/") && uri?.scheme == "content") Media.Video(file.name) { uri } else null
}

internal fun historyPhoto(source: String) = Media.Photo { context ->
    // A transcript must never supply a device-local URI.
    if (source.startsWith("data:image/") || source.startsWith("https://") || source.startsWith("http://"))
        ImageCodec.decodeThumbnail(context, source, 2048) else null
}

internal typealias AcceptPhoto = (Long?, Bitmap, String) -> Boolean

@Composable
internal fun MediaViewer(media: Media, onClose: () -> Unit, onUse: AcceptPhoto? = null) {
    val context = LocalContext.current
    var retry by remember(media) { mutableIntStateOf(0) }
    var back by remember(media) { mutableStateOf(onClose) }
    Dialog(onDismissRequest = { back() }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val accent = LocalAccent.current.soft
        val base = Color(0xff080b11)
        CompositionLocalProvider(LocalContentColor provides Color.White) {
            Box(Modifier.fillMaxSize().background(base)
                .background(Brush.verticalGradient(listOf(accent.copy(alpha = .14f), Color.Transparent, accent.copy(alpha = .1f))))
                .safeDrawingPadding(), contentAlignment = Alignment.Center) {
                key(media, retry) {
                    var image by remember { mutableStateOf<Bitmap?>(null) }
                    var video by remember { mutableStateOf<Uri?>(null) }
                    var failure by remember { mutableStateOf<Int?>(null) }
                    LaunchedEffect(Unit) {
                        try {
                            when (media) {
                                is Media.Photo -> image = withContext(Dispatchers.IO) { media.load(context) }
                                    ?: error("No image")
                                is Media.Video -> {
                                    video = withContext(Dispatchers.IO) { media.local() }
                                    if (video == null) failure = R.string.media_missing
                                }
                                is Media.ReturnedVideo -> withVerifiedFile(context, media.api, media.file) { temp ->
                                    withContext(Dispatchers.Main) { video = Uri.fromFile(temp) }
                                    // Keep the verified file alive for seeks and surface recreation.
                                    awaitCancellation()
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            failure = R.string.media_error
                        }
                    }
                    val bitmap = image
                    if (bitmap != null && media is Media.Photo) {
                        PhotoEditor(bitmap, media.draftId, onUse, onClose) { back = it }
                    } else {
                        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, stringResource(R.string.action_close)) }
                                Text(when (media) {
                                    is Media.Video -> media.name
                                    is Media.ReturnedVideo -> media.file.name
                                    else -> stringResource(R.string.library_photo)
                                }, Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                            }
                            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                val uri = video
                                val problem = failure
                                when {
                                    problem != null -> Column(Modifier.padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(stringResource(problem))
                                        if (problem != R.string.media_missing) TextButton(onClick = { retry++ }) {
                                            Text(stringResource(R.string.action_retry), color = accent)
                                        }
                                    }
                                    uri != null -> VideoPlayer(uri) { failure = R.string.media_error }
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

@Composable
private fun VideoPlayer(uri: Uri, onError: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var player by remember { mutableStateOf<VideoView?>(null) }
    var duration by remember { mutableIntStateOf(0) }
    var position by remember { mutableIntStateOf(0) }
    var seek by remember { mutableStateOf<Float?>(null) }
    var playing by remember { mutableStateOf(false) }
    var ended by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { player?.pause() }
    LaunchedEffect(player) {
        while (true) {
            player?.let {
                playing = it.isPlaying
                if (duration > 0 && !ended) position = it.currentPosition.coerceIn(0, duration)
            }
            delay(180)
        }
    }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            AndroidView(modifier = Modifier.fillMaxSize(), factory = { context ->
                FrameLayout(context).apply {
                    val view = VideoView(context)
                    addView(view, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
                    player = view
                    view.setOnErrorListener { _, _, _ -> onError(); true }
                    view.setOnPreparedListener {
                        duration = it.duration.coerceAtLeast(1)
                        if (position > 0) view.seekTo(position)
                        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.start()
                    }
                    view.setOnCompletionListener { ended = true; position = duration }
                    view.setVideoURI(uri)
                }
            }, onRelease = { frame ->
                (frame.getChildAt(0) as VideoView).stopPlayback()
                player = null
            })
            if (duration == 0) CircularProgressIndicator(color = LocalAccent.current.soft)
        }
        Row(Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(enabled = duration > 0, onClick = {
                player?.let {
                    if (it.isPlaying) it.pause() else {
                        if (ended) it.seekTo(0)
                        ended = false
                        it.start()
                    }
                }
            }) {
                Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    stringResource(if (playing) R.string.media_pause else R.string.media_play))
            }
            Text(clock(seek?.toInt() ?: position), style = MaterialTheme.typography.labelMedium)
            Slider(value = seek ?: position.toFloat(), onValueChange = { seek = it }, enabled = duration > 0,
                onValueChangeFinished = {
                    seek?.let { position = it.toInt(); ended = false; player?.seekTo(position) }
                    seek = null
                }, valueRange = 0f..duration.coerceAtLeast(1).toFloat(), modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
                colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = LocalAccent.current.soft))
            Text(clock(duration), style = MaterialTheme.typography.labelMedium)
        }
    }
}

private fun clock(ms: Int) = "${ms / 60000}:${(ms / 1000 % 60).toString().padStart(2, '0')}"
