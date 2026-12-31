package nl.bartvandermeeren.dudan.ui.chat

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Reply
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.chat.UiMessage
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.components.quoteText
import nl.bartvandermeeren.dudan.ui.components.pane
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette

internal val LocalMessageReplies = compositionLocalOf<MessageReplies?> { null }

@Composable
internal fun ReplyLinks(
    vm: MainViewModel,
    enabled: Boolean,
    sessionId: String,
    message: UiMessage,
    position: () -> MessagePosition?,
    content: @Composable () -> Unit,
) {
    if (!enabled) {
        content()
        return
    }
    val currentPosition by rememberUpdatedState(position)
    val replies = remember(vm, sessionId, message) {
        ReplySource.forMessage(enabled, sessionId, message)?.let { source ->
            MessageReplies(source) { draft, newChat -> vm.replyTo(draft, newChat, currentPosition()) }
        }
    }
    val reply = stringResource(R.string.message_reply_action)
    val newChat = stringResource(R.string.message_reply_new)
    val actions = if (replies == null) Modifier else Modifier
        .semantics {
            customActions = listOf(
                CustomAccessibilityAction(reply) { replies.whole(false); true },
                CustomAccessibilityAction(newChat) { replies.whole(true); true },
            )
        }
        .onKeyEvent {
            if (it.key != Key.R || !it.isCtrlPressed || it.type != KeyEventType.KeyDown) false
            else { replies.whole(it.isShiftPressed); true }
        }
        .focusable()
        .swipeToReply(replies)
    val accent = LocalAccent.current.soft
    Column(actions.fillMaxWidth()) {
        if (message.quoteHidden) {
            Text(stringResource(R.string.message_reply_missing), color = Palette.TextSecondary,
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 56.dp, end = 24.dp, bottom = 8.dp))
        } else message.quote?.let { quote ->
            Row(
                Modifier.padding(start = 56.dp, end = 24.dp, bottom = 8.dp)
                    .pane(RoundedCornerShape(14.dp), accent.copy(alpha = .10f))
                    .clickable(role = Role.Button, onClickLabel = stringResource(R.string.quote_go)) {
                        vm.openMessage(quote.sessionId, quote.messageId, position())
                    }
                    .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.AutoMirrored.Outlined.Reply, null, tint = accent, modifier = Modifier.size(18.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.message_reply_source), style = MaterialTheme.typography.labelMedium, color = accent)
                    Text(quoteText(quote.excerpt, quote.whole), style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary,
                        maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        CompositionLocalProvider(LocalMessageReplies provides replies, content = content)
        if (message.linkedChats.isNotEmpty()) {
            val sessions by vm.sessions.collectAsStateWithLifecycle()
            message.linkedChats.forEach { link ->
                // The server only knows stored names. Show the one from the chat list.
                val name = sessions.items.firstOrNull { it.id == link.sessionId }?.displayTitle ?: link.title
                Row(
                    Modifier.padding(horizontal = 24.dp).clip(RoundedCornerShape(12.dp))
                        .clickable(role = Role.Button) { vm.openLinkedChat(link.sessionId, position()) }
                        .heightIn(min = 48.dp).padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(name.ifBlank { stringResource(R.string.new_chat) }, color = accent,
                        style = MaterialTheme.typography.labelLarge, maxLines = 2,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = accent, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

/** In units of the reply threshold. Follow the finger, then resist the pull beyond it. */
internal fun replyTranslation(pull: Float): Float =
    if (pull <= 1f) pull.coerceAtLeast(0f) else 1f + (pull - 1f) / (1f + 2f * (pull - 1f))

@Composable
private fun Modifier.swipeToReply(replies: MessageReplies): Modifier {
    var pull by remember { mutableFloatStateOf(0f) }
    var touchY by remember { mutableFloatStateOf(0f) }
    val latest by rememberUpdatedState(replies)
    val haptics = LocalHapticFeedback.current
    val accent = LocalAccent.current.soft
    val arrow = rememberVectorPainter(Icons.AutoMirrored.Outlined.Reply)
    val threshold = 64.dp
    val displacement by animateFloatAsState(
        targetValue = replyTranslation(pull),
        animationSpec = if (pull > 0f) snap() else spring(dampingRatio = .8f, stiffness = Spring.StiffnessMediumLow),
        label = "Reply return",
    )
    val emphasis by animateFloatAsState(
        targetValue = if (pull >= 1f) 1f else 0f,
        animationSpec = spring(dampingRatio = .65f, stiffness = Spring.StiffnessMedium),
        label = "Reply ready",
    )
    return pointerInput(Unit) {
        val distance = threshold.toPx()
        detectHorizontalDragGestures(
            onDragStart = { touchY = it.y },
            onDragCancel = { pull = 0f },
            onDragEnd = {
                val reply = pull >= 1f
                pull = 0f
                if (reply) latest.whole(false)
            },
        ) { _, delta ->
            val next = (pull + delta / distance).coerceAtLeast(0f)
            if (pull < 1f && next >= 1f) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            pull = next
        }
    }.drawWithContent {
        val progress = displacement.coerceIn(0f, 1f)
        if (progress > 0f) {
            // Keep the cue near the finger, even on a brief taller than the viewport.
            val radius = 19.dp.toPx() * progress * (1f + .12f * emphasis)
            val margin = radius.coerceAtMost(size.height / 2)
            val center = Offset(threshold.toPx() * displacement / 2, touchY.coerceIn(margin, size.height - margin))
            drawCircle(accent.copy(alpha = (.12f + .14f * emphasis) * progress), radius, center)
            val side = 1.15f * radius
            translate(center.x - side / 2, center.y - side / 2) {
                with(arrow) { draw(Size(side, side), alpha = progress, colorFilter = ColorFilter.tint(accent)) }
            }
        }
        drawContent()
    }.graphicsLayer { translationX = threshold.toPx() * displacement.coerceAtLeast(0f) }
}
