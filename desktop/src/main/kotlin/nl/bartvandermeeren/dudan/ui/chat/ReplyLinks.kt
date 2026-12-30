package nl.bartvandermeeren.dudan.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.chat.UiMessage
import nl.bartvandermeeren.dudan.desktop.chatTitle
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.MainViewModel
import nl.bartvandermeeren.dudan.ui.components.quoteText
import nl.bartvandermeeren.dudan.ui.components.pane
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource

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
    val replies = ReplySource.forMessage(enabled, sessionId, message)?.let { source ->
        MessageReplies(source) { draft, newChat -> vm.replyTo(draft, newChat, position()) }
    }
    val reply = stringResource(Res.string.message_reply_action)
    val newChat = stringResource(Res.string.message_reply_new)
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
    val accent = LocalAccent.current.soft
    Column(actions.fillMaxWidth()) {
        if (message.quoteHidden) {
            Text(stringResource(Res.string.message_reply_missing), color = Palette.TextSecondary,
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 56.dp, end = 24.dp, bottom = 8.dp))
        } else message.quote?.let { quote ->
            Row(
                Modifier.padding(start = 56.dp, end = 24.dp, bottom = 8.dp)
                    .pane(RoundedCornerShape(14.dp), accent.copy(alpha = .10f))
                    .clickable(role = Role.Button, onClickLabel = stringResource(Res.string.quote_go)) {
                        vm.openMessage(quote.sessionId, quote.messageId, position())
                    }
                    .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.AutoMirrored.Outlined.Reply, null, tint = accent, modifier = Modifier.size(18.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(Res.string.message_reply_source), style = MaterialTheme.typography.labelMedium, color = accent)
                    Text(quoteText(quote.excerpt, quote.whole), style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary,
                        maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        CompositionLocalProvider(LocalMessageReplies provides replies, content = content)
        if (message.linkedChats.isNotEmpty()) {
            val sessions by vm.sessions.collectAsState()
            message.linkedChats.forEach { link ->
                // The server only knows stored names. Show the one from the sidebar.
                val name = sessions.items.firstOrNull { it.id == link.sessionId }?.chatTitle ?: link.title
                Row(
                    Modifier.padding(horizontal = 24.dp).clip(RoundedCornerShape(12.dp))
                        .clickable(role = Role.Button) { vm.openLinkedChat(link.sessionId, position()) }
                        .heightIn(min = 48.dp).padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(name.ifBlank { stringResource(Res.string.new_chat) }, color = accent,
                        style = MaterialTheme.typography.labelLarge, maxLines = 2,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = accent, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}
