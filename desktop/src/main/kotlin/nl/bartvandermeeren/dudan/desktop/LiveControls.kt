package nl.bartvandermeeren.dudan.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.win32.StdCallLibrary
import java.util.Locale
import nl.bartvandermeeren.dudan.data.AppSettings
import nl.bartvandermeeren.dudan.desktop.live.ConversationState
import nl.bartvandermeeren.dudan.desktop.live.LiveSessionController
import nl.bartvandermeeren.dudan.desktop.live.LiveConversation
import nl.bartvandermeeren.dudan.desktop.live.LivePhase
import nl.bartvandermeeren.dudan.desktop.live.RecalledFrame
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.components.GlassDefaults
import nl.bartvandermeeren.dudan.ui.theme.Accent
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import nl.bartvandermeeren.dudan.ui.theme.Palette
import nl.bartvandermeeren.dudan.ui.theme.Sky
import org.jetbrains.skia.Image as SkiaImage

internal val FloatingMargin = 14.dp
private val FloatingCardShape = RoundedCornerShape(16.dp)
internal fun liveText(en: String, nl: String) = if (Locale.getDefault().language == "nl") nl else en

internal fun ConversationState.Notice.message() = when (this) {
    ConversationState.Notice.Helper -> liveText(
        "Live couldn’t start. Try again.",
        "Live kon niet starten. Probeer het opnieuw.",
    )
    ConversationState.Notice.Funding -> liveText(
        "Check your OpenAI API key in Dudan Live settings.",
        "Controleer je OpenAI API-sleutel in de Dudan Live-instellingen.",
    )
    ConversationState.Notice.Quota -> liveText(
        "OpenAI usage limit reached. Check the API budget or enable local speech in Live settings.",
        "OpenAI-limiet bereikt. Controleer het API-budget of zet lokale spraak aan in de Live-instellingen.",
    )
    ConversationState.Notice.Connection -> liveText(
        "Check your microphone, OpenAI key, and internet connection, then try again.",
        "Controleer je microfoon, OpenAI-sleutel en internetverbinding en probeer het opnieuw.",
    )
    ConversationState.Notice.Protected -> liveText(
        "No screen image available. Check that Windows is unlocked and the active window allows capture.",
        "Geen schermbeeld beschikbaar. Controleer of Windows ontgrendeld is en het actieve venster opnames toestaat.",
    )
    ConversationState.Notice.ShareFirst -> liveText(
        "Say “Share screen” to let Dudan operate Windows.",
        "Zeg “Deel scherm” om Dudan Windows te laten bedienen.",
    )
    ConversationState.Notice.Handoff -> liveText(
        "Address Clark directly and say which task you mean.",
        "Spreek Clark rechtstreeks aan en noem de taak.",
    )
    ConversationState.Notice.Routing -> liveText(
        "Dudan couldn't process your request. Try again or check your Live settings.",
        "Dudan kon je verzoek niet verwerken. Probeer het opnieuw of controleer je Live-instellingen.",
    )
}

internal fun ConversationState.sessionStatus(phase: LivePhase) = when {
    !connected && localOnly -> liveText("Starting local speech…", "Lokale spraak starten…")
    !connected -> liveText("Connecting…", "Verbinden…")
    paused -> liveText("Microphone paused", "Microfoon gepauzeerd")
    else -> {
        val status = when {
            phase == LivePhase.Confirming -> liveText("Waiting for approval", "Wacht op bevestiging")
            phase == LivePhase.Acting -> liveText("Working", "Bezig")
            thinking > 0 || phase == LivePhase.Thinking -> liveText("Thinking", "Denkt na")
            pendingQuestion.isNotEmpty() -> liveText("Waiting for your answer", "Wacht op je antwoord")
            localOnly -> liveText("Listening locally", "Luistert lokaal")
            else -> liveText("Listening", "Luistert")
        }
        val screen = if (sharing) liveText("screen control on", "schermbediening aan") else liveText("screen private", "scherm privé")
        "$status · $screen"
    }
}

@Composable
internal fun ApplicationScope.LiveControlWindows(vm: MainViewModel) {
    val settings by vm.settings.collectAsState()
    val prefs by vm.prefs.collectAsState()
    LiveControlWindows(vm.live, settings, prefs.textScale) { id ->
        if (vm.liveHandoff.assignments().any { it.id == id }) vm.openLiveClarkThread(id)
    }
}

@Composable
internal fun ApplicationScope.LiveControlWindows(
    live: LiveSessionController, settings: AppSettings, textScale: Float, openClarkThread: ((String) -> Unit)? = null,
) {
    val scale = textScale.coerceAtLeast(1f)
    val session by live.conversation.state.collectAsState()
    val pending by live.approval.collectAsState()
    val signal by live.overlay.collectAsState()
    val pointing by live.pointerVisible.collectAsState()
    val demoMode by live.demoMode.collectAsState()
    val research by live.researchPanel.collectAsState()
    val search = research?.takeIf { it.busy && !session.paused && session.connected }
    val bar = agentBarState(session, pending, signal, pointing)?.let { current ->
        if (search == null || current.mode != BarMode.Listening) current
        else AgentBarState(BarMode.Thinking, liveText("Searching ${search.source}…", "Zoeken op ${search.source}…"))
    }
    if (bar != null) {
        val note = session.clarkNotifications.firstOrNull { it.id == bar.notification }
        // Keep the bar click-through while Dudan is sending desktop input.
        val link: (() -> Unit)? = if (note == null || openClarkThread == null || signal.isWorking) null else ({
            openClarkThread(note.sessionId)
            live.conversation.dismissClarkNotification(note.id)
        })
        AgentBarWindow(bar, signal?.monitor, scale, live.audioLevel, demoMode, live::sendNow, live::armSendKey, link) {
            when {
                bar.notification != null -> live.conversation.dismissClarkNotification(bar.notification)
                session.notice != null -> live.conversation.dismissNotice()
                bar.replyId != 0L -> live.conversation.dismissReply(bar.replyId)
            }
        }
    }

    @Composable
    fun FloatingWindow(
        title: String,
        size: DpSize,
        position: WindowPosition,
        onCloseRequest: () -> Unit,
        recordable: Boolean = false,
        content: @Composable () -> Unit,
    ) {
        val state = rememberWindowState(position = position, size = size)
        LaunchedEffect(position, size) {
            state.position = position
            state.size = size
        }
        Window(
            onCloseRequest = onCloseRequest,
            title = title,
            state = state,
            undecorated = true,
            transparent = true,
            resizable = false,
            alwaysOnTop = true,
            focusable = false,
        ) {
            ExcludeLiveWindow(window, recordable)
            DudanTheme(
                settings.reduceTransparency,
                Accent.from(settings.accent),
                Sky.from(settings.sky),
                textScale,
                settings.harness,
                settings.themeMode,
            ) {
                Box(Modifier.fillMaxSize().padding(FloatingMargin)) {
                    content()
                }
            }
        }
    }

    research?.let { panel ->
        // Keep the window in place across partial results, corrections and pointer movement.
        val bounds = remember(scale) { researchWindowBounds(scale, signal?.monitor) }
        FloatingWindow(
            title = liveText("Dudan Live results", "Dudan Live-resultaten"),
            size = DpSize(bounds.width.dp, bounds.height.dp),
            position = WindowPosition(bounds.x.dp, bounds.y.dp),
            onCloseRequest = live::dismissResearch,
            recordable = demoMode,
        ) {
            LiveResearchPanel(panel, live::researchImage, live::dismissResearch)
        }
    }

    // Explicit recall remains interactive so the user can ask about a selected frame.
    session.preview?.let { frame ->
        key(frame.capturedMs) {
            val size = DpSize(560.dp * scale + FloatingMargin * 2, 400.dp * scale + FloatingMargin * 2)
            FloatingWindow(
                title = liveText("Earlier screen", "Eerder scherm"),
                size = size,
                position = WindowPosition(Alignment.Center),
                onCloseRequest = live.conversation::dismissPreview,
            ) {
                WindowPreview(frame, session.sharing, live.conversation)
            }
        }
    }
}

@Composable
internal fun LiveFloatingCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier
            .shadow(18.dp, FloatingCardShape)
            .clip(FloatingCardShape)
            .background(Palette.MenuSolid)
            .border(GlassDefaults.Border, FloatingCardShape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        content = content,
    )
}

@Composable
internal fun WindowPreview(
    frame: RecalledFrame,
    sharing: Boolean,
    conversation: LiveConversation,
) = WindowPreview(
    frame = frame,
    sharing = sharing,
    onDismiss = conversation::dismissPreview,
    onAsk = conversation::sendPreview,
)

@Composable
internal fun WindowPreview(
    frame: RecalledFrame,
    sharing: Boolean,
    onDismiss: () -> Unit,
    onAsk: (RecalledFrame) -> Unit,
    modifier: Modifier = Modifier,
) {
    LiveFloatingCard(modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                liveText("Earlier screen", "Eerder scherm"),
                style = MaterialTheme.typography.titleSmall,
                color = Palette.TextPrimary,
                modifier = Modifier.weight(1f),
            )
        }
        val bitmap = remember(frame) { SkiaImage.makeFromEncoded(frame.jpeg).toComposeImageBitmap() }
        val previewShape = RoundedCornerShape(10.dp)
        Image(
            bitmap,
            contentDescription = liveText("Earlier screen capture", "Eerder schermbeeld"),
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(previewShape)
                .background(Palette.Code)
                .border(1.dp, Palette.Hairline, previewShape),
        )
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onDismiss) {
                Text(liveText("Close", "Sluiten"), color = Palette.TextSecondary)
            }
            Button(enabled = sharing, onClick = { onAsk(frame) }) {
                Text(liveText("Ask about this screen", "Vraag over dit scherm"))
            }
        }
    }
}

internal interface CaptureAffinity : StdCallLibrary {
    fun GetWindowLongW(hwnd: Pointer, index: Int): Int
    fun SetWindowLongW(hwnd: Pointer, index: Int, value: Int): Int
    fun SetWindowDisplayAffinity(hwnd: Pointer, affinity: Int): Boolean
}

@Composable
private fun ExcludeLiveWindow(window: java.awt.Window, recordable: Boolean) {
    LaunchedEffect(window, recordable) {
        runCatching {
            val api = Native.load("user32", CaptureAffinity::class.java)
            val hwnd = Native.getWindowPointer(window)
            api.SetWindowDisplayAffinity(hwnd, if (recordable) 0 else 0x11)
            // WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW. Keep mouse input for scrolling and links.
            val style = api.GetWindowLongW(hwnd, -20)
            api.SetWindowLongW(hwnd, -20, style or 0x08000000 or 0x80)
        }
    }
}
