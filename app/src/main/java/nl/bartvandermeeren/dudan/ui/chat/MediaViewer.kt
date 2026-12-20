package nl.bartvandermeeren.dudan.ui.chat

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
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
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.data.OutboundAttachment
import nl.bartvandermeeren.dudan.ui.components.Attachment
import nl.bartvandermeeren.dudan.ui.components.ImageCodec
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent

/** An explicit type wins. Only unknown binary payloads can fall back to a final extension. */
internal val OutboundAttachment.playbackMime: String?
    get() = when (mime) {
        "application/octet-stream", "binary/octet-stream" -> when (name.substringAfterLast('.', "").lowercase()) {
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "3gp" -> "video/3gpp"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "ogg", "oga", "opus" -> "audio/ogg"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            else -> null
        }
        else -> mime.takeIf { it.startsWith("audio/") || it.startsWith("video/") }
    }

internal val OutboundAttachment.playLabel: Int?
    get() = when (playbackMime?.substringBefore('/')) {
        "audio" -> R.string.media_play_audio
        "video" -> R.string.media_play
        else -> null
    }

internal sealed interface Media {
    class Photo(val draftId: Long? = null, val load: suspend (Context) -> Bitmap?) : Media
    class Video(val name: String, val local: suspend () -> Uri?) : Media
    class Returned(val file: OutboundAttachment, val account: String, val token: String) : Media {
        var service by mutableStateOf<PlaybackService?>(null)
        var failure by mutableStateOf<Int?>(null)
        var completed by mutableStateOf(false)
    }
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
                    var source by remember { mutableStateOf<Uri?>(null) }
                    var failure by remember { mutableStateOf<Int?>(null) }
                    LaunchedEffect(Unit) {
                        try {
                            when (media) {
                                is Media.Photo -> image = withContext(Dispatchers.IO) { media.load(context) }
                                    ?: error("No image")
                                is Media.Video -> {
                                    source = withContext(Dispatchers.IO) { media.local() }
                                    if (source == null) failure = R.string.media_missing
                                }
                                is Media.Returned -> Unit
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            failure = problemFor(e, R.string.media_error)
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
                                    is Media.Returned -> media.file.name
                                    else -> stringResource(R.string.library_photo)
                                }, Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                            }
                            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                val uri = source
                                val problem = (media as? Media.Returned)?.failure ?: failure
                                when {
                                    problem != null -> Column(Modifier.padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(stringResource(problem))
                                        if (problem != R.string.media_missing && problem != R.string.attachment_gone) TextButton(onClick = {
                                            if (media is Media.Returned) PlaybackService.open(context, media.file) else retry++
                                        }) {
                                            Text(stringResource(R.string.action_retry), color = accent)
                                        }
                                    }
                                    media is Media.Returned -> {
                                        val service = media.service
                                        when {
                                            media.completed -> TextButton(onClick = { PlaybackService.open(context, media.file) }) {
                                                Text(stringResource(R.string.media_replay), color = accent)
                                            }
                                            service != null -> ReturnedPlayback(service, media.file.playbackMime?.startsWith("audio/") == true)
                                            else -> CircularProgressIndicator(color = accent)
                                        }
                                    }
                                    uri != null -> Playback(uri) {
                                        failure = R.string.media_error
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

@Composable
private fun ReturnedPlayback(service: PlaybackService, audio: Boolean) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var position by remember(service) { mutableIntStateOf(service.position) }
    LaunchedEffect(service, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                position = service.position
                delay(180)
            }
        }
    }
    Column(if (audio) Modifier.fillMaxWidth() else Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(if (audio) Modifier.height(160.dp) else Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            if (!audio) {
                AndroidView(modifier = Modifier.aspectRatio(service.aspect.takeIf { it > 0 } ?: (16f / 9f)), factory = { context ->
                    SurfaceView(context).apply {
                        holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(holder: SurfaceHolder) = service.attach(holder.surface)
                            override fun surfaceDestroyed(holder: SurfaceHolder) = service.detach(holder.surface)
                            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
                        })
                    }
                })
            }
            if (service.duration == 0) CircularProgressIndicator(color = LocalAccent.current.soft)
            else if (audio) Icon(Icons.Rounded.GraphicEq, null, Modifier.size(112.dp), tint = LocalAccent.current.soft)
        }
        if (service.focusDenied) Text(stringResource(R.string.media_focus_error), Modifier.padding(horizontal = 24.dp))
        Controls(audio, service.playing, position, service.duration,
            toggle = { if (service.playing) service.pause() else service.play() },
            seekTo = { service.seek(it.toLong()) })
    }
}

@Composable
private fun Playback(uri: Uri, onError: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var player by remember { mutableStateOf<VideoView?>(null) }
    var duration by remember { mutableIntStateOf(0) }
    var position by remember { mutableIntStateOf(0) }
    var playing by remember { mutableStateOf(false) }
    var ended by remember { mutableStateOf(false) }
    // Only the original tap requests playback. Surface recreation must respect a pause.
    var startOnReady by remember { mutableStateOf(true) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        startOnReady = false
        player?.pause()
        playing = false
    }
    LaunchedEffect(player) {
        while (true) {
            player?.let {
                playing = it.isPlaying
                if (it.duration > 0 && !ended) position = it.currentPosition.coerceIn(0, duration)
            }
            delay(180)
        }
    }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            AndroidView(modifier = Modifier.fillMaxSize(), factory = { context ->
                FrameLayout(context).apply {
                    val view = VideoView(context)
                    addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
                    player = view
                    view.setOnErrorListener { _, _, _ -> onError(); true }
                    view.setOnPreparedListener {
                        duration = it.duration.coerceAtLeast(1)
                        if (position > 0) view.seekTo(position)
                        if (startOnReady && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.start()
                        startOnReady = false
                    }
                    view.setOnCompletionListener { ended = true; position = duration }
                    view.setVideoURI(uri)
                }
            }, onRelease = { frame ->
                (frame.getChildAt(0) as VideoView).apply {
                    setOnPreparedListener(null)
                    setOnCompletionListener(null)
                    setOnErrorListener(null)
                    stopPlayback()
                }
                player = null
            })
            if (duration == 0) CircularProgressIndicator(color = LocalAccent.current.soft)
        }
        Controls(false, playing, position, duration, toggle = {
            player?.let {
                if (it.isPlaying) it.pause() else {
                    if (ended) it.seekTo(0)
                    ended = false
                    it.start()
                }
            }
        }, seekTo = { position = it; ended = false; player?.seekTo(it) })
    }
}

@Composable
private fun Controls(audio: Boolean, playing: Boolean, position: Int, duration: Int, toggle: () -> Unit, seekTo: (Int) -> Unit) {
    var seek by remember { mutableStateOf<Float?>(null) }
    Row(Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(enabled = duration > 0, onClick = toggle) {
            Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                stringResource(when {
                    audio && playing -> R.string.media_pause_audio
                    audio -> R.string.media_play_audio
                    playing -> R.string.media_pause
                    else -> R.string.media_play
                }))
        }
        Text(clock(seek?.toInt() ?: position), style = MaterialTheme.typography.labelMedium)
        Slider(value = seek ?: position.toFloat(), onValueChange = { seek = it }, enabled = duration > 0,
            onValueChangeFinished = {
                seek?.let { seekTo(it.toInt()) }
                seek = null
            }, valueRange = 0f..duration.coerceAtLeast(1).toFloat(), modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
            colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = LocalAccent.current.soft))
        Text(clock(duration), style = MaterialTheme.typography.labelMedium)
    }
}

private fun clock(ms: Int) = "${ms / 60000}:${(ms / 1000 % 60).toString().padStart(2, '0')}"
