package nl.bartvandermeeren.dudan.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.win32.StdCallLibrary
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.theme.Accent
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import nl.bartvandermeeren.dudan.ui.theme.Sky
import java.util.Base64
import java.util.Locale
import nl.bartvandermeeren.dudan.desktop.live.*
import nl.bartvandermeeren.dudan.desktop.res.*
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.skia.Image as SkiaImage

internal fun liveText(en: String, nl: String) = if (Locale.getDefault().language == "nl") nl else en

internal fun ConversationState.Notice.message() = when (this) {
    ConversationState.Notice.Funding -> liveText("Check your OpenAI key and planner choice.", "Controleer je OpenAI-sleutel en plannerkeuze.")
    ConversationState.Notice.Connection -> liveText("Check your microphone, OpenAI key and internet connection, then try again.", "Controleer je microfoon, OpenAI-sleutel en internetverbinding en probeer het opnieuw.")
    ConversationState.Notice.Protected -> liveText("No screen image available. Check that Windows is unlocked and the active window allows capture.", "Geen schermbeeld beschikbaar. Controleer of Windows ontgrendeld is en het actieve venster opnames toestaat.")
    ConversationState.Notice.ShareFirst -> liveText("Share your screen first to control Windows.", "Deel eerst je scherm om Windows te bedienen.")
    ConversationState.Notice.Handoff -> liveText("Address Clark directly and say which task you mean.", "Spreek Clark rechtstreeks aan en noem de taak.")
    ConversationState.Notice.Routing -> liveText("Dudan couldn't process your request. Try again or check your Live settings.", "Dudan kon je verzoek niet verwerken. Probeer het opnieuw of controleer je Live-instellingen.")
}

internal fun ConversationState.sessionStatus() = when {
    !connected -> liveText("Connecting to OpenAI…", "Verbinden met OpenAI…")
    sharing -> liveText("Mic and screen active", "Microfoon en scherm actief")
    else -> liveText("Microphone on", "Microfoon aan")
}

@Composable
internal fun ApplicationScope.LiveControlWindows(vm: MainViewModel) {
    val live = vm.live
    val settings by vm.settings.collectAsState()
    val prefs by vm.prefs.collectAsState()
    @Composable fun Content(body: @Composable () -> Unit) {
        DudanTheme(
            settings.reduceTransparency, Accent.from(settings.accent), Sky.from(settings.sky),
            prefs.textScale, settings.harness, settings.themeMode,
        ) { Surface(Modifier.fillMaxSize(), content = body) }
    }

    val session by live.conversation.state.collectAsState()
    val pending by live.approval.collectAsState()
    if (session.active || session.notice != null) {
        Window(
            onCloseRequest = { if (session.active) live.stopConversation() else live.conversation.dismissNotice() },
            title = liveText("Live session with OpenAI", "Livesessie met OpenAI"),
            state = rememberWindowState(position = WindowPosition(Alignment.TopEnd), width = 500.dp * prefs.textScale.coerceAtLeast(1f), height = 322.dp * prefs.textScale.coerceAtLeast(1f)),
            alwaysOnTop = true, focusable = false,
        ) {
            ExcludeLiveWindow(window)
            Content { ConversationBar(session, live) }
        }
    }
    pending?.let { request ->
        key(request.id) {
            Window(
                onCloseRequest = { live.respond(request.id, false) },
                title = "Dudan Live",
                state = rememberWindowState(width = 820.dp, height = 610.dp),
                alwaysOnTop = true, focusable = false,
            ) {
                ExcludeLiveWindow(window)
                Content { ApprovalContent(request) { live.respond(request.id, it) } }
            }
        }
    }
    session.preview?.let { frame ->
        Window(
            onCloseRequest = live.conversation::dismissPreview,
            title = liveText("Earlier screen", "Eerder scherm"),
            state = rememberWindowState(width = 720.dp, height = 490.dp),
            alwaysOnTop = true, focusable = false,
        ) {
            ExcludeLiveWindow(window)
            Content {
                WindowPreview(frame, session.sharing, live.conversation)
            }
        }
    }
}

@Composable
internal fun WindowPreview(frame: RecalledFrame, sharing: Boolean, conversation: LiveConversation) {
    Column(Modifier.padding(16.dp)) {
        val bitmap = remember(frame) { SkiaImage.makeFromEncoded(frame.jpeg).toComposeImageBitmap() }
        Image(bitmap, null, Modifier.weight(1f).fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = conversation::dismissPreview) { Text(liveText("Close", "Sluiten")) }
            Button(enabled = sharing, onClick = { conversation.sendPreview(frame) }) {
                Text(liveText("Ask Astra about this image", "Vraag Astra naar dit beeld"))
            }
        }
    }
}

@Composable
internal fun ConversationBar(session: ConversationState, live: LiveSessionController) {
    val conversation = live.conversation
    if (!session.active) {
        Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState())) {
            Text(liveText("Session closed", "Sessie gesloten"), style = MaterialTheme.typography.titleMedium)
            session.notice?.let { Text(it.message()) }
            TextButton(onClick = conversation::dismissNotice) { Text(liveText("Close", "Sluiten")) }
        }
    } else {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(session.sessionStatus(), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Button(onClick = live::stopConversation) { Text(stringResource(Res.string.desktop_live_session_stop)) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(enabled = session.connected, onClick = {
                    if (session.sharing) conversation.stopSharing() else conversation.share()
                }) {
                    Text(if (session.sharing) liveText("Stop sharing", "Delen stoppen")
                        else liveText("Share screen", "Scherm delen"))
                }
                if (session.sharing) {
                    Spacer(Modifier.weight(1f))
                    Text(liveText("Look back", "Terugkijken"), style = MaterialTheme.typography.labelMedium)
                    for (seconds in listOf(3, 10, 30)) {
                        key(seconds) {
                            TextButton(onClick = { conversation.preview(seconds) }) { Text("-$seconds s") }
                        }
                    }
                }
                else if (session.connected && session.shareCode != null) {
                    Text(liveText("or say “Share screen ${session.shareCode}”", "of zeg “Deel scherm ${session.shareCode}”"),
                        style = MaterialTheme.typography.labelMedium)
                }
            }
            val hint = when {
                session.notice != null && session.notice != ConversationState.Notice.ShareFirst -> session.notice.message()
                session.missed -> liveText("No image for that moment.", "Geen beeld van dat moment.")
                !session.connected -> null
                session.sharing -> liveText(
                    "Dudan can control Windows. Recent images stay in memory for up to five minutes.",
                    "Dudan kan Windows bedienen. Beelden blijven maximaal vijf minuten in het geheugen.",
                )
                else -> liveText(
                    "Share to let Dudan control Windows and send screen images to OpenAI for your requests.",
                    "Deel je scherm om Dudan Windows te laten bedienen en beelden naar OpenAI te sturen.",
                )
            }
            if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall)
            if (session.receipt.isNotBlank()) Text(session.receipt, style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary)
            if (session.transcript.isNotBlank()) {
                SessionText(liveText("You", "Jij"), session.transcript, followSpeech = true)
            }
            if (session.reply.isNotBlank()) {
                SessionText("Dudan", session.reply)
            }
        }
    }
}

// Keep both speakers and the controls in view. Speech follows the latest words,
// while a long answer opens at the beginning so it can be read at the user's pace.
@Composable
private fun ColumnScope.SessionText(speaker: String, text: String, followSpeech: Boolean = false) {
    val scroll = rememberScrollState()
    Row(Modifier.fillMaxWidth().weight(1f, fill = false).padding(top = 8.dp)) {
        Text(speaker, style = MaterialTheme.typography.labelLarge, modifier = Modifier.width(52.dp))
        Box(Modifier.weight(1f)) {
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(end = 12.dp).verticalScroll(scroll, reverseScrolling = followSpeech),
            )
            if (scroll.maxValue > 0) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(scroll),
                    reverseLayout = followSpeech,
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                )
            }
        }
    }
}

@Composable
internal fun ApprovalContent(request: LiveApproval, answer: (Boolean) -> Unit) {
    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(liveText("Check the target and contents", "Controleer het doel en de inhoud"),
            style = MaterialTheme.typography.titleLarge)
        val decoded = remember(request.id) {
            request.frame?.let {
                runCatching { SkiaImage.makeFromEncoded(Base64.getDecoder().decode(it.jpegB64)).toComposeImageBitmap() }.getOrNull()
            }
        }
        if (decoded != null) Image(decoded, null, Modifier.fillMaxWidth().weight(2f).drawWithContent {
            drawContent()
            request.target?.let { (x, y) ->
                val scale = minOf(size.width / decoded.width, size.height / decoded.height)
                val center = Offset(
                    size.width / 2 + (x - decoded.width / 2f) * scale,
                    size.height / 2 + (y - decoded.height / 2f) * scale,
                )
                drawCircle(Color.White, 12.dp.toPx(), center, style = Stroke(5.dp.toPx()))
                drawCircle(Color.Red, 12.dp.toPx(), center, style = Stroke(2.dp.toPx()))
            }
        })
        Text(liveText("To allow once, say “Approve ${request.code}”", "Zeg “Bevestig ${request.code}” om één keer toe te staan."))
        Text(request.detail, Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { answer(false) }) { Text(liveText("Cancel", "Annuleren")) }
            Button(onClick = { answer(true) }, enabled = decoded != null) {
                Text(liveText("Allow once", "Een keer toestaan"))
            }
        }
    }
}


// Keep the transcript and approval code out of subsequent screen captures on supported Windows versions.
private interface CaptureAffinity : StdCallLibrary {
    fun SetWindowDisplayAffinity(hwnd: Pointer, affinity: Int): Boolean
}

@Composable
private fun ExcludeLiveWindow(window: java.awt.Window) {
    LaunchedEffect(window) {
        runCatching {
            Native.load("user32", CaptureAffinity::class.java)
                .SetWindowDisplayAffinity(Native.getWindowPointer(window), 0x11)
        }
    }
}
