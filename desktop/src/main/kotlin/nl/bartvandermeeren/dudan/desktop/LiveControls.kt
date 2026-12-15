package nl.bartvandermeeren.dudan.desktop

import androidx.compose.foundation.Image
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
import org.jetbrains.skia.Image as SkiaImage

internal fun liveText(en: String, nl: String) = if (Locale.getDefault().language == "nl") nl else en

internal fun ConversationState.Notice.message() = when (this) {
    ConversationState.Notice.Idle -> liveText("Session ended after 90 seconds of inactivity.", "Sessie na 90 seconden zonder activiteit afgesloten.")
    ConversationState.Notice.Funding -> liveText("Check the Gemini key and spending limit.", "Controleer de Gemini-sleutel en uitgavenlimiet.")
    ConversationState.Notice.Connection -> liveText("Session ended. Check audio, key and connection before starting again.", "Sessie afgelopen. Controleer geluid, sleutel en verbinding voordat je opnieuw begint.")
    ConversationState.Notice.Protected -> liveText("Sharing stopped. Choose an eligible foreground window.", "Delen gestopt. Kies een toegestaan venster op de voorgrond.")
    ConversationState.Notice.Expired -> liveText("Session ended after ten minutes.", "Sessie na tien minuten afgesloten.")
    ConversationState.Notice.ShareFirst -> liveText("Share a window before asking for screen actions.", "Deel eerst een venster om het te laten bedienen.")
    ConversationState.Notice.Limit -> liveText("Session limit reached. Check usage.", "Sessielimiet bereikt. Controleer je verbruik.")
}

@Composable
internal fun ApplicationScope.LiveControlWindows(live: LiveSessionController) {
    val session by live.conversation.state.collectAsState()
    val pending by live.approval.collectAsState()
    if (session.active || session.notice != null) {
        Window(
            onCloseRequest = { if (session.active) live.stopConversation() else live.conversation.dismissNotice() },
            title = "Gemini Live",
            state = rememberWindowState(position = WindowPosition(Alignment.TopEnd), width = 460.dp, height = 218.dp),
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
            title = if (session.sharing) liveText("Earlier window", "Eerder venster")
                else liveText("Check the window before sharing", "Controleer het venster voor het delen"),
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
        Row {
            TextButton(onClick = conversation::dismissPreview) { Text(liveText("Close", "Sluiten")) }
            if (!sharing) Button(onClick = { conversation.confirmWindow(frame) }) {
                Text(liveText("Share this window", "Dit venster delen"))
            } else Button(onClick = { conversation.sendPreview(frame) }) {
                Text(liveText("Ask Gemini about this image", "Vraag Gemini naar dit beeld"))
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
        return
    }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(when {
                !session.connected -> liveText("Connecting...", "Verbinden...")
                session.sharing -> liveText("Mic and window shared", "Microfoon en venster gedeeld")
                else -> liveText("Microphone on", "Microfoon aan")
            }, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Button(onClick = live::stopConversation) { Text(liveText("End session", "Sessie stoppen")) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = session.connected, onClick = {
                if (session.sharing) conversation.stopSharing() else conversation.share()
            }) {
                Text(if (session.sharing) liveText("Stop sharing", "Delen stoppen")
                    else liveText("Share active window", "Actief venster delen"))
            }
            if (session.sharing) {
                for (seconds in listOf(3, 10, 30)) {
                    TextButton(onClick = { conversation.preview(seconds) }) { Text("-$seconds s") }
                }
            }
        }
        Text(when {
            session.missed -> liveText("No image for that moment.", "Geen beeld van dat moment.")
            session.notice != null -> session.notice.message()
            session.sharing -> liveText("Review recent images locally with the time buttons.", "Bekijk recente beelden lokaal met de tijdknoppen.")
            else -> liveText("Choose a window first. Google and the screen planner can see its contents.", "Kies eerst een venster. Google en de schermplanner kunnen de inhoud zien.")
        }, style = MaterialTheme.typography.bodySmall, modifier = Modifier.verticalScroll(rememberScrollState()))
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
