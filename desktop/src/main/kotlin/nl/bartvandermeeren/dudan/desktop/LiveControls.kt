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
import java.util.Base64
import java.util.Locale
import nl.bartvandermeeren.dudan.desktop.live.*
import nl.bartvandermeeren.dudan.desktop.res.*
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.skia.Image as SkiaImage

internal fun liveText(en: String, nl: String) = if (Locale.getDefault().language == "nl") nl else en

internal fun ConversationState.Notice.message() = when (this) {
    ConversationState.Notice.Funding -> liveText("Save your OpenAI API key in Dudan Live settings.", "Sla je OpenAI API-sleutel op bij Dudan Live.")
    ConversationState.Notice.Connection -> liveText("Check your microphone, OpenAI key and internet connection, then try again.", "Controleer je microfoon, OpenAI-sleutel en internetverbinding en probeer het opnieuw.")
    ConversationState.Notice.Protected -> liveText("No screen image available. Check that Windows is unlocked and the active window allows capture.", "Geen schermbeeld beschikbaar. Controleer of Windows ontgrendeld is en het actieve venster opnames toestaat.")
    ConversationState.Notice.ShareFirst -> liveText("Resume screen sharing to use a screenshot.", "Hervat scherm delen om een schermafbeelding te gebruiken.")
    ConversationState.Notice.Routing -> liveText("Dudan couldn't process your request. Try again or check your Live settings.", "Dudan kon je verzoek niet verwerken. Probeer het opnieuw of controleer je Live-instellingen.")
}

internal fun ConversationState.sessionStatus() = when {
    !connected -> liveText("Connecting to OpenAI…", "Verbinden met OpenAI…")
    sharing -> liveText("Mic and screen active", "Microfoon en scherm actief")
    else -> liveText("Mic on, screen paused", "Microfoon aan, scherm gepauzeerd")
}

@Composable
internal fun ApplicationScope.LiveControlWindows(live: LiveSessionController) {
    val session by live.conversation.state.collectAsState()
    val pending by live.approval.collectAsState()
    if (session.active || session.notice != null) {
        Window(
            onCloseRequest = { if (session.active) live.stopConversation() else live.conversation.dismissNotice() },
            title = liveText("Live session with OpenAI", "Livesessie met OpenAI"),
            state = rememberWindowState(position = WindowPosition(Alignment.TopEnd), width = 500.dp, height = 340.dp),
            alwaysOnTop = true, focusable = false,
        ) {
            Surface(Modifier.fillMaxSize()) { ConversationBar(session, live) }
        }
    }
    pending?.let { request ->
        key(request.id) {
            Window(
                onCloseRequest = { live.respond(request.id, false) },
                title = "Dudan Live",
                state = rememberWindowState(width = 700.dp, height = if (request.frame == null) 290.dp else 540.dp),
                alwaysOnTop = true, focusable = false,
            ) {
                Surface(Modifier.fillMaxSize()) { ApprovalContent(request) { live.respond(request.id, it) } }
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
            Surface(Modifier.fillMaxSize()) {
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
                    Text(if (session.sharing) liveText("Pause screen", "Scherm pauzeren")
                        else liveText("Resume screen", "Scherm delen hervatten"))
                }
                if (session.sharing) {
                    Text(liveText("Look back", "Terugkijken"), style = MaterialTheme.typography.labelMedium)
                    for (seconds in listOf(3, 10, 30)) {
                        key(seconds) {
                            TextButton(onClick = { conversation.preview(seconds) }) { Text("-$seconds s") }
                        }
                    }
                }
            }
            val hint = when {
                session.notice != null -> session.notice.message()
                session.missed -> liveText("No image for that moment.", "Geen beeld van dat moment.")
                !session.connected -> null
                session.sharing -> liveText(
                    "Dudan captures your screen every second. OpenAI gets the latest image with each finished phrase.",
                    "Dudan legt elke seconde je scherm vast. OpenAI krijgt bij elke uitgesproken zin het laatste beeld.",
                )
                else -> liveText("OpenAI still transcribes your microphone audio.", "OpenAI blijft je microfoongeluid omzetten in tekst.")
            }
            if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall)
            if (session.transcript.isNotBlank()) {
                SessionText(liveText("You", "Jij"), session.transcript, followSpeech = true)
            }
            if (session.reply.isNotBlank()) {
                SessionText("Astra", session.reply)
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
    val chat = request.kind == LiveApproval.Kind.Handoff
    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(if (chat) liveText("Send this to the original chat?", "Naar de oorspronkelijke chat sturen?")
            else liveText("Check the target and contents", "Controleer het doel en de inhoud"),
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
        Text(request.detail, Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { answer(false) }) { Text(liveText("Cancel", "Annuleren")) }
            Button(onClick = { answer(true) }, enabled = chat || decoded != null) {
                Text(if (chat) liveText("Send this text", "Deze tekst sturen") else liveText("Allow once", "Een keer toestaan"))
            }
        }
    }
}
