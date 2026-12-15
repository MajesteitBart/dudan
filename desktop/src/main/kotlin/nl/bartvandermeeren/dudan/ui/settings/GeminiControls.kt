package nl.bartvandermeeren.dudan.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.desktop.liveText
import nl.bartvandermeeren.dudan.desktop.message
import nl.bartvandermeeren.dudan.desktop.live.LiveService
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.components.CtaButton
import nl.bartvandermeeren.dudan.ui.theme.Palette

@Composable
internal fun GeminiControls(vm: MainViewModel) {
    val prefs by vm.prefs.collectAsState()
    val live by vm.live.state.collectAsState()
    val session by vm.live.conversation.state.collectAsState()
    val saved = prefs.live.geminiApiKey
    var key by remember(saved) { mutableStateOf(saved) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Gemini Live", style = MaterialTheme.typography.titleMedium, color = Palette.TextPrimary)
        Text(liveText(
            "Talk to Gemini and hear its replies. Google receives your audio and charges for the session. You choose whether to share a window.",
            "Praat met Gemini en hoor het antwoord. Google ontvangt je audio en brengt de sessie in rekening. Je kiest zelf of je een venster deelt.",
        ), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
        if (!session.active) {
            FormField(key, { key = it }, liveText("Gemini API key", "Gemini API-sleutel"), password = true)
            if (key != saved) {
                TextButton(onClick = { vm.update { setLivePrefs { it.copy(geminiApiKey = key.trim()) } } }) {
                    Text(liveText("Save Gemini key", "Gemini-sleutel opslaan"))
                }
            }
        }
        session.notice?.let { Text(it.message(), color = Palette.TextPrimary) }
        if (session.active) {
            CtaButton(liveText("End session", "Sessie stoppen"), onClick = vm.live::stopConversation)
        } else {
            val hint = when {
                saved.isBlank() || key != saved -> liveText(
                    "Save your key, then set a limit for Gemini under Paid Live services.",
                    "Sla je sleutel op. Stel daarna bij Betaalde Live-diensten een limiet in voor Gemini.",
                )
                prefs.live.billing.grants[LiveService.Gemini]?.identity != LiveService.Gemini.identity(prefs.live) -> liveText(
                    "Set your Gemini spending limit under Paid Live services.",
                    "Stel je limiet voor Gemini in bij Betaalde Live-diensten.",
                )
                !prefs.live.enabled -> liveText("Turn on Dudan Live to start.", "Zet Dudan Live aan om te beginnen.")
                !live.helperRunning -> liveText("Waiting for the Windows helper.", "Wachten op de Windows-helper.")
                else -> liveText(
                    "To continue in a chat, open it and start Gemini Live from the system tray.",
                    "Wil je verder in een chat? Open de chat en start Gemini Live vanuit het systeemvak.",
                )
            }
            Text(hint, style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
            CtaButton(
                liveText("Start with microphone", "Start met microfoon"),
                enabled = prefs.live.enabled && live.helperRunning && saved.isNotBlank() && key == saved,
                onClick = vm.live::startConversation,
            )
        }
    }
}
