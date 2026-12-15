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
            "Talk with Gemini while it sees your screen. You can pause screen sharing anytime.",
            "Praat met Gemini terwijl het je scherm ziet. Je kunt scherm delen op elk moment pauzeren.",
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
                    "Save your Gemini API key to start.",
                    "Sla je Gemini API-sleutel op om te starten.",
                )
                !prefs.live.enabled -> liveText("Turn on Dudan Live to start.", "Zet Dudan Live aan om te beginnen.")
                !live.helperRunning -> liveText("Waiting for the Windows helper.", "Wachten op de Windows-helper.")
                else -> null
            }
            if (hint != null) {
                Text(hint, style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
            }
            CtaButton(
                liveText("Start with microphone", "Start met microfoon"),
                enabled = prefs.live.enabled && live.helperRunning && saved.isNotBlank() && key == saved,
                onClick = vm.live::startConversation,
            )
        }
    }
}
