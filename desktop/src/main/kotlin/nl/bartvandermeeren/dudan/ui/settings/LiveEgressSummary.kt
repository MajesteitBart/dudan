package nl.bartvandermeeren.dudan.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import nl.bartvandermeeren.dudan.desktop.live.EgressGate
import nl.bartvandermeeren.dudan.desktop.live.EgressKind
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun LiveEgressSummary(gate: EgressGate) {
    val totals by gate.summary.collectAsState()
    val numbers = remember { NumberFormat.getIntegerInstance() }
    Text(
        stringResource(Res.string.desktop_live_egress),
        Modifier.padding(top = 8.dp),
        style = MaterialTheme.typography.labelMedium,
        color = Palette.TextSecondary,
    )
    if (totals.isEmpty()) {
        Text(stringResource(Res.string.desktop_live_egress_empty), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
        return
    }
    for ((host, entries) in totals.groupBy { it.host }) {
        Column(Modifier.padding(vertical = 3.dp)) {
            Text(host, style = MaterialTheme.typography.labelMedium, color = Palette.TextPrimary)
            for (entry in entries) {
                val kind = when (entry.kind) {
                    EgressKind.Text -> Res.string.desktop_live_egress_text
                    EgressKind.Image -> Res.string.desktop_live_egress_image
                    EgressKind.Audio -> Res.string.desktop_live_egress_audio
                }
                Text(
                    stringResource(Res.string.desktop_live_egress_totals,
                        stringResource(kind), numbers.format(entry.items), numbers.format(entry.bytes)),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.TextSecondary,
                )
            }
        }
    }
    Text(stringResource(Res.string.desktop_live_egress_note), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
}
