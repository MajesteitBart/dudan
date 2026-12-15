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
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.chat.FollowUpNotice
import nl.bartvandermeeren.dudan.chat.FollowUpQueue
import nl.bartvandermeeren.dudan.chat.QueuedFollowUp
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.components.GlassDialog
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource

/**
 * Messages typed while the agent works, right above the composer, in the order they go out. Each row
 * waits here until the server confirms the steer. Accepted steers appear with the reply.
 * Nothing shows while the queue is empty, so an idle chat stays quiet.
 */
@Composable
fun FollowUpStrip(
    queue: FollowUpQueue,
    busy: Boolean,
    canSteer: Boolean,
    error: FollowUpNotice?,
    checking: Boolean,
    onSteer: (String) -> Unit,
    onCancel: (String) -> Unit,
    onSendAll: () -> Unit,
    onDismissFailed: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val failed = queue.admitting?.takeUnless { busy }
    val rows = failed?.items.orEmpty() + queue.items.filterNot { it.state == QueuedFollowUp.State.Steered }
    val uncertain = failed != null || error == FollowUpNotice.Unconfirmed
    if (rows.isEmpty() && error == null) return

    var inspect by remember { mutableStateOf<String?>(null) }
    rows.firstOrNull { it.id == inspect }?.let { row ->
        val locked = row in failed?.items.orEmpty()
        GlassDialog(
            onDismissRequest = { inspect = null },
            title = { Text(stringResource(if (locked) Res.string.followup_unknown else Res.string.followup_header)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (locked) Text(stringResource(Res.string.followup_discard_warning), modifier = Modifier.padding(bottom = 16.dp))
                    SelectionContainer { Text(if (locked) failed!!.text else row.text) }
                }
            },
            confirmButton = {
                TextButton(onClick = { inspect = null }) { Text(stringResource(Res.string.action_close)) }
            },
            dismissButton = {
                if (locked) TextButton(onClick = { inspect = null; onDismissFailed() }) {
                    Text(stringResource(Res.string.followup_discard))
                }
            },
        )
    }

    var removing by remember { mutableStateOf<String?>(null) }
    queue.waiting.firstOrNull { it.id == removing }?.let { row ->
        GlassDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(Res.string.followup_remove)) },
            text = { Text(row.text, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = {
                TextButton(onClick = { removing = null; onCancel(row.id) }) { Text(stringResource(Res.string.action_remove)) }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(stringResource(Res.string.cancel)) } },
        )
    }

    Column(
        modifier
            .fillMaxWidth()
            .heightIn(max = 184.dp)
            .then(if (uncertain) Modifier.clip(RoundedCornerShape(18.dp)).background(Palette.WarningPane) else Modifier)
            .padding(start = if (uncertain) 12.dp else 0.dp, top = 4.dp),
    ) {
        Row(Modifier.heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
            if (uncertain) Icon(Icons.Rounded.Warning, null, Modifier.padding(end = 6.dp).size(18.dp), tint = Palette.SparkAmber)
            Text(
                stringResource(
                    when {
                        checking -> Res.string.followup_checking
                        uncertain -> Res.string.followup_unknown
                        busy -> Res.string.followup_header_waiting
                        else -> Res.string.followup_header_stopped
                    },
                ) + if (rows.isEmpty()) "" else " · " + rows.size,
                color = Palette.TextSecondary,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (!busy && !checking && (failed != null || error == FollowUpNotice.Unconfirmed)) {
                TextAction(stringResource(Res.string.action_retry), stringResource(Res.string.followup_retry), onSendAll, emphasized = true)
            } else if (!busy && !checking && !queue.unresolved && queue.waiting.isNotEmpty()) {
                TextAction(stringResource(Res.string.followup_send_all), stringResource(Res.string.followup_send_all_description), onSendAll, emphasized = true)
            }
        }
        if (error != null && !checking) {
            val notice = when (error) {
                FollowUpNotice.Refused -> Res.string.followup_refused
                FollowUpNotice.Unconfirmed -> Res.string.followup_check_failed
                FollowUpNotice.AdmissionFailed -> Res.string.followup_send_failed
            }
            Text(
                stringResource(notice),
                color = Palette.TextSecondary,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(bottom = 2.dp).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        // Keep the newest message beside the composer when the queue grows past its height limit.
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState(), reverseScrolling = true)) {
            rows.forEachIndexed { index, item ->
                key(item.id) {
                    HorizontalDivider(color = Palette.Hairline)
                    FollowUpRow(
                        position = index + 1,
                        item = item,
                        canSteer = busy && canSteer,
                        locked = item in failed?.items.orEmpty(),
                        uncertain = uncertain,
                        onInspect = { inspect = item.id },
                        onSteer = onSteer,
                        onCancel = { removing = it },
                    )
                }
            }
        }
    }
}

@Composable
private fun FollowUpRow(
    position: Int,
    item: QueuedFollowUp,
    canSteer: Boolean,
    locked: Boolean,
    uncertain: Boolean,
    onInspect: () -> Unit,
    onSteer: (String) -> Unit,
    onCancel: (String) -> Unit,
) {
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "$position",
            color = Palette.TextSecondary,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.widthIn(min = 18.dp),
        )
        Text(
            item.text,
            softWrap = false,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = Palette.TextPrimary,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f)
                .clipToBounds()
                .clickable(onClickLabel = stringResource(Res.string.followup_read), onClick = onInspect)
                .heightIn(min = 44.dp)
                .padding(horizontal = 6.dp)
                .wrapContentHeight(Alignment.CenterVertically),
        )
        if (locked) return@Row
        when (item.state) {
            QueuedFollowUp.State.Queued -> {
                if (canSteer) TextAction(
                    stringResource(Res.string.chat_steer),
                    stringResource(Res.string.followup_steer_description, item.text),
                    { onSteer(item.id) },
                )
                val cancel = stringResource(Res.string.followup_cancel_description, item.text)
                Box(
                    Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .clickable { onCancel(item.id) }
                        .semantics { contentDescription = cancel },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = null, tint = Palette.TextSecondary, modifier = Modifier.size(20.dp))
                }
            }
            QueuedFollowUp.State.Steering -> if (!uncertain) Status(stringResource(Res.string.followup_sending)) {
                CircularProgressIndicator(strokeWidth = 2.dp, color = Palette.TextSecondary, modifier = Modifier.size(14.dp))
            }
            QueuedFollowUp.State.Steered -> Unit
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
            .heightIn(min = 44.dp)
            .widthIn(min = 48.dp, max = 160.dp)
            .clip(CircleShape)
            .then(if (emphasized) Modifier.background(LocalAccent.current.color) else Modifier)
            .clickable(onClick = onClick)
            .clearAndSetSemantics { contentDescription = description }
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (emphasized) LocalAccent.current.on else LocalAccent.current.soft,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (emphasized) FontWeight.SemiBold else FontWeight.Medium,
        )
    }
}
