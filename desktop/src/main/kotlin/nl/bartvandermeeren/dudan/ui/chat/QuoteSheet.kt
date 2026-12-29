package nl.bartvandermeeren.dudan.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.North
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.components.quoteText
import nl.bartvandermeeren.dudan.ui.components.GlassSheet
import nl.bartvandermeeren.dudan.ui.components.SheetAction
import nl.bartvandermeeren.dudan.ui.components.copyToClipboard
import nl.bartvandermeeren.dudan.ui.components.pane
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun QuoteChip(quote: DraftQuote, onClick: () -> Unit) {
    val accent = LocalAccent.current.soft
    Row(
        Modifier.pane(RoundedCornerShape(18.dp), accent.copy(alpha = 0.13f))
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 44.dp).padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(Icons.Outlined.ChatBubbleOutline, stringResource(Res.string.quote), tint = accent, modifier = Modifier.size(19.dp))
        Column(Modifier.weight(1f, fill = false)) {
            quote.fileName?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = Palette.TextSecondary,
                    maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            }
            Text(
                quoteText(quote.excerpt, quote.reference?.whole == true),
                color = accent,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (quote.comment.isNotBlank()) Text(
                quote.comment,
                color = Palette.TextPrimary,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun QuoteSheet(
    quote: DraftQuote,
    onDismiss: () -> Unit,
    onComment: (String) -> Unit,
    onRemove: () -> Unit,
    onGo: (() -> Unit)?,
) {
    val accent = LocalAccent.current
    val excerpt = quoteText(quote.excerpt, quote.reference?.whole == true)
    GlassSheet(onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            Text(
                quote.fileName ?: stringResource(Res.string.quote),
                style = MaterialTheme.typography.titleLarge,
                color = Palette.TextPrimary,
                modifier = Modifier.padding(horizontal = 12.dp),
            )
            Row(Modifier.padding(horizontal = 12.dp, vertical = 16.dp).height(IntrinsicSize.Min)) {
                Box(Modifier.width(3.dp).fillMaxHeight().background(accent.soft, RoundedCornerShape(2.dp)))
                Text(
                    buildAnnotatedString {
                        append(quote.before)
                        withStyle(SpanStyle(color = Palette.TextPrimary, fontWeight = if (quote.reference?.whole == true) null else FontWeight.SemiBold)) {
                            append(excerpt)
                        }
                        append(quote.after)
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    color = Palette.TextSecondary,
                    modifier = Modifier.padding(start = 12.dp),
                )
            }
            if (!quote.unavailable) OutlinedTextField(
                value = quote.comment,
                onValueChange = onComment,
                maxLines = 4,
                label = { Text(stringResource(Res.string.quote_comment)) },
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = accent.color,
                    unfocusedBorderColor = Palette.Outline,
                    focusedContainerColor = Palette.Surface,
                    unfocusedContainerColor = Palette.Surface,
                    cursorColor = accent.soft,
                ),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp).padding(bottom = 8.dp),
            )
            if (onGo != null) SheetAction(Icons.Outlined.North, stringResource(Res.string.quote_go)) {
                onDismiss()
                onGo()
            }
            if (!quote.unavailable) SheetAction(Icons.Outlined.ContentCopy, stringResource(Res.string.quote_copy)) {
                copyToClipboard(quote.excerpt)
                onDismiss()
            }
            SheetAction(Icons.Outlined.Close, stringResource(Res.string.quote_remove)) {
                onDismiss()
                onRemove()
            }
        }
    }
}
