package nl.bartvandermeeren.dudan.ui.chat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.graphics.ImageFormat
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.PowerManager
import android.view.Surface
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import java.util.UUID
import kotlinx.coroutines.*
import nl.bartvandermeeren.dudan.MainActivity
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.appContainer
import nl.bartvandermeeren.dudan.data.OutboundAttachment
import nl.bartvandermeeren.dudan.data.PushWakes

/** One user-initiated player. Only the video surface belongs to the activity. */
internal class PlaybackService : Service() {
    companion object {
        private const val CHANNEL = "media_playback"
        private const val NOTIFICATION = 7304
        private const val START = "start"
        private const val STOP = "stop"
        private const val TOGGLE = "toggle"

        // Never accept a URI, credential or attachment from an Intent. A process restart
        // invalidates both the in-memory request and its notification controls.
        var current by mutableStateOf<Media.Returned?>(null)
            private set

        fun open(context: Context, file: OutboundAttachment) {
            val server = context.appContainer.chatSettings.value?.server ?: return
            val request = Media.Returned(file, PushWakes.accountOf(server), UUID.randomUUID().toString())
            current?.let(::close)
            current = request
            try {
                context.startForegroundService(Intent(context, PlaybackService::class.java).setAction(START).setIdentifier(request.token))
            } catch (_: RuntimeException) {
                request.failure = R.string.media_error
            }
        }

        fun close(request: Media.Returned) {
            if (request !== current) return
            current = null
            request.service?.finish()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()
    private var resumeAfterFocus = false
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attributes).setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> if (resumeAfterFocus) play()
                AudioManager.AUDIOFOCUS_LOSS -> pause()
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                    if (playing) pause(transient = true)
            }
        }.build()
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { pause() }
    }

    private lateinit var request: Media.Returned
    private lateinit var session: MediaSession
    private val player = MediaPlayer()
    private var released = false
    private var surface: Surface? = null
    private var silentVideo = false
    private var offscreen: ImageReader? = null
    var duration by mutableIntStateOf(0)
        private set
    var focusDenied by mutableStateOf(false)
        private set
    var playing by mutableStateOf(false)
        private set
    var aspect by mutableFloatStateOf(0f)
        private set
    val position get() = if (released || duration == 0) 0 else player.currentPosition.coerceIn(0, duration)

    private val openApp by lazy {
        PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.media_channel), NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val item = current
        if (item == null || released || item.completed || item.failure != null) {
            // Close can win the race with delivery of the initial foreground start.
            if (intent?.action == START && !::request.isInitialized) {
                startForeground(NOTIFICATION, Notification.Builder(this, CHANNEL)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(getString(R.string.media_channel)).build())
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        when (intent?.action) {
            START -> if (intent.identifier == item.token && !::request.isInitialized) begin(item)
            item.token + STOP -> close(item)
            item.token + TOGGLE -> if (playing) pause() else play()
        }
        return START_NOT_STICKY
    }

    private fun begin(item: Media.Returned) {
        request = item
        session = MediaSession(this, "Dudan playback").apply {
            setSessionActivity(openApp)
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = play()
                override fun onPause() = pause()
                override fun onSeekTo(pos: Long) = seek(pos)
                override fun onStop() = close(item)
                override fun onCustomAction(action: String, extras: android.os.Bundle?) {
                    if (action == STOP) close(item)
                }
            })
            isActive = true
        }
        ContextCompat.registerReceiver(this, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        item.service = this
        publish()
        scope.launch {
            appContainer.chatSettings.collect { settings ->
                if (settings == null || PushWakes.accountOf(settings.server) != item.account) close(item)
            }
        }
        scope.launch {
            try {
                val server = appContainer.settings.current().server
                if (PushWakes.accountOf(server) != item.account) return@launch close(item)
                withVerifiedFile(this@PlaybackService, appContainer.apiFor(server), item.file) { temp ->
                    // MediaPlayer duplicates the descriptor. The verified temporary file can
                    // be unlinked immediately, even during playback or a later seek.
                    temp.inputStream().use { input ->
                        withContext(Dispatchers.Main.immediate) { prepare(input.fd) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(problemFor(e, R.string.media_error))
            }
        }
    }

    private fun prepare(fd: java.io.FileDescriptor) {
        player.setAudioAttributes(attributes)
        player.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK)
        player.setOnErrorListener { _, _, _ -> fail(R.string.media_error); true }
        player.setOnVideoSizeChangedListener { _, width, height ->
            if (width > 0 && height > 0) aspect = width.toFloat() / height
        }
        player.setOnPreparedListener {
            if (released) return@setOnPreparedListener
            if (it.duration <= 0) return@setOnPreparedListener fail(R.string.media_error)
            duration = it.duration
            silentVideo = it.trackInfo.none { track -> track.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO }
            if (silentVideo && surface == null) detachVideo()
            session.setMetadata(MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, request.file.name)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, duration.toLong()).build())
            play()
        }
        player.setOnSeekCompleteListener { if (!released) publishState() }
        player.setOnCompletionListener {
            if (!released) {
                request.completed = true
                finish()
            }
        }
        player.setDataSource(fd)
        player.prepareAsync()
    }

    fun attach(value: Surface) {
        if (released) return
        surface = value
        player.setSurface(value)
        if (!playing && duration > 0) seek(position.toLong())
    }

    fun detach(value: Surface) {
        if (surface !== value || released) return
        surface = null
        detachVideo()
    }

    private fun detachVideo() {
        // With no audio track, dropping the only decoder also stops the playback
        // clock. Drain video frames until the activity supplies a visible surface.
        if (!silentVideo) {
            player.setSurface(null)
            return
        }
        val sink = offscreen ?: ImageReader.newInstance(
            player.videoWidth.coerceAtLeast(1), player.videoHeight.coerceAtLeast(1),
            ImageFormat.PRIVATE, 2, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE
        ).also { reader ->
            reader.setOnImageAvailableListener({ if (!released) it.acquireLatestImage()?.close() }, null)
            offscreen = reader
        }
        player.setSurface(sink.surface)
    }

    fun play() {
        if (released || duration == 0 || playing) return
        resumeAfterFocus = false
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            focusDenied = true
            publishState()
            return
        }
        focusDenied = false
        player.start()
        playing = true
        publish()
    }

    fun pause(transient: Boolean = false) {
        if (released || duration == 0) return
        resumeAfterFocus = transient
        if (playing) player.pause()
        playing = false
        if (!transient) audio.abandonAudioFocusRequest(focus)
        publish()
    }

    fun seek(ms: Long) {
        if (released || duration == 0) return
        player.seekTo(ms.coerceIn(0, duration.toLong()), MediaPlayer.SEEK_CLOSEST)
    }

    private fun publishState() {
        val state = when {
            duration == 0 -> PlaybackState.STATE_BUFFERING
            playing -> PlaybackState.STATE_PLAYING
            else -> PlaybackState.STATE_PAUSED
        }
        val controls = if (duration == 0) 0L else PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SEEK_TO
        session.setPlaybackState(PlaybackState.Builder()
            .setActions(controls or PlaybackState.ACTION_STOP)
            .addCustomAction(STOP, getString(R.string.media_stop), R.drawable.ic_playback_stop)
            .setState(state, position.toLong(), if (playing) 1f else 0f).build())
    }

    @Suppress("DEPRECATION")
    private fun publish() {
        publishState()
        fun action(command: String) = PendingIntent.getService(this, 0,
            Intent(this, PlaybackService::class.java).setAction(request.token + command), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(request.file.name)
            .setContentIntent(openApp)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .setOngoing(playing)
            .setDeleteIntent(action(STOP))
        if (duration == 0) notification.setContentText(getString(R.string.media_loading))
        else notification.addAction(
            if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
            getString(when {
                !playing -> request.file.playLabel ?: R.string.media_play
                request.file.playLabel == R.string.media_play_audio -> R.string.media_pause_audio
                else -> R.string.media_pause
            }), action(TOGGLE))
        notification.addAction(R.drawable.ic_playback_stop, getString(R.string.media_stop), action(STOP))
        notification.setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken)
            .setShowActionsInCompactView(*if (duration == 0) intArrayOf(0) else intArrayOf(0, 1)))
        startForeground(NOTIFICATION, notification.build())
    }

    private fun fail(message: Int) {
        if (released) return
        request.failure = message
        finish()
    }

    private fun finish() {
        release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun release() {
        if (released) return
        released = true
        scope.cancel()
        player.release()
        offscreen?.close()
        audio.abandonAudioFocusRequest(focus)
        if (::session.isInitialized) {
            unregisterReceiver(noisy)
            session.release()
            request.service = null
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (::request.isInitialized) close(request)
    }

    override fun onDestroy() {
        if (!released && ::request.isInitialized && current === request) current = null
        release()
        super.onDestroy()
    }
}
