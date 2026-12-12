package nl.bartvandermeeren.dudan.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.chat.FollowUpQueue
import nl.bartvandermeeren.dudan.chat.QueuedFollowUp
import nl.bartvandermeeren.dudan.ui.theme.Palette

/**
 * Messages typed while the agent works, right above the composer, in the order they go out. Each row
 * says what happens to it: it waits, it is being sent into the current turn, or the turn has it.
 * Nothing shows while the queue is empty, so an idle chat stays quiet.
 */
@Composable
fun FollowUpStrip(
    queue: FollowUpQueue,
    busy: Boolean,
    /** The running turn's run; steering needs it. */
    canSteer: Boolean,
    error: String?,
    onSteer: (String) -> Unit,
    onCancel: (String) -> Unit,
    onSendAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (queue.isEmpty) return
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Palette.Card)
            .padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(if (busy) R.string.followup_header_waiting else R.string.followup_header_stopped) + " · " + queue.items.size,
                color = Palette.TextSecondary,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (!busy && queue.waiting.isNotEmpty()) {
                TextAction(stringResource(R.string.followup_send_all), stringResource(R.string.followup_send_all_description), onSendAll, emphasized = true)
            }
        }
        if (error != null) {
            Text(error, color = Palette.TextSecondary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(bottom = 2.dp).semantics { liveRegion = LiveRegionMode.Polite })
        }
        // With the keyboard up the strip gets at most a few rows; the rest scrolls instead of pushing the chat away.
        Column(Modifier.heightIn(max = 168.dp).verticalScroll(rememberScrollState())) {
            queue.items.forEachIndexed { index, item ->
                FollowUpRow(index + 1, item, busy && canSteer, onSteer, onCancel)
            }
        }
    }
}

@Composable
private fun FollowUpRow(position: Int, item: QueuedFollowUp, canSteer: Boolean, onSteer: (String) -> Unit, onCancel: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "$position",
            color = Palette.TextSecondary,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.widthIn(min = 18.dp),
        )
        Text(
            item.text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            color = Palette.TextPrimary,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
        )
        when (item.state) {
            QueuedFollowUp.State.Queued -> {
                if (canSteer) TextAction(stringResource(R.string.followup_steer), stringResource(R.string.followup_steer_description, item.text), { onSteer(item.id) })
                val cancel = stringResource(R.string.followup_cancel_description, item.text)
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(onClickLabel = cancel) { onCancel(item.id) }
                        .semantics { contentDescription = cancel },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = null, tint = Palette.TextSecondary, modifier = Modifier.size(20.dp))
                }
            }
            QueuedFollowUp.State.Steering -> Status(stringResource(R.string.followup_sending)) {
                CircularProgressIndicator(strokeWidth = 2.dp, color = Palette.TextSecondary, modifier = Modifier.size(14.dp))
            }
            QueuedFollowUp.State.Steered -> Status(stringResource(R.string.followup_sent)) {
                Icon(Icons.Rounded.Check, contentDescription = null, tint = Palette.TextSecondary, modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun Status(label: String, icon: @Composable () -> Unit) {
    Row(
        Modifier.padding(end = 12.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        icon()
        Text(label, color = Palette.TextSecondary, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun TextAction(label: String, description: String, onClick: () -> Unit, emphasized: Boolean = false) {
    Box(
        Modifier
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .clickable(onClickLabel = description, onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = description }
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = Palette.TextPrimary,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (emphasized) FontWeight.SemiBold else FontWeight.Medium,
        )
    }
}
