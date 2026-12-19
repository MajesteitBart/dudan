package nl.bartvandermeeren.dudan.ui.components

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.chat.HoverLabel
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

@Composable
private fun Tool(icon: ImageVector, label: StringResource, active: Boolean = false, onClick: () -> Unit) {
    val name = stringResource(label)
    val color = if (active) LocalAccent.current.soft else Palette.TextSecondary
    HoverLabel(name) {
        PlainIconButton(
            icon, name, onClick, size = 34.dp, iconSize = 19.dp, tint = color,
            modifier = Modifier.background(if (active) color.copy(alpha = .14f) else Color.Transparent, CircleShape),
        )
    }
}

@Composable
internal fun DraftControls(
    formatting: Boolean, expanded: Boolean, preview: Boolean, hasText: Boolean,
    onFormat: () -> Unit, onExpand: () -> Unit, onPreview: () -> Unit,
) {
    // Keep Edit under the pointer when Preview replaces the field.
    if (preview) Spacer(Modifier.size(34.dp))
    else Tool(Icons.Rounded.TextFormat, Res.string.draft_format, formatting, onFormat)
    if (hasText || preview) {
        if (preview) Tool(Icons.Rounded.Edit, Res.string.draft_edit, true, onPreview)
        else Tool(Icons.Rounded.Visibility, Res.string.draft_preview, onClick = onPreview)
    }
    if (expanded) Tool(Icons.Rounded.CloseFullscreen, Res.string.draft_collapse, onClick = onExpand)
    else Tool(Icons.Rounded.OpenInFull, Res.string.draft_expand, onClick = onExpand)
}

@Composable
internal fun FormatTools(apply: (DraftFormat) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 4.dp).horizontalScroll(rememberScrollState())) {
        Tool(Icons.Rounded.FormatBold, Res.string.draft_bold) { apply(DraftFormat.Bold) }
        Tool(Icons.Rounded.FormatItalic, Res.string.draft_italic) { apply(DraftFormat.Italic) }
        Tool(Icons.Rounded.StrikethroughS, Res.string.draft_strike) { apply(DraftFormat.Strike) }
        Tool(Icons.Rounded.Code, Res.string.draft_code) { apply(DraftFormat.Code) }
        Tool(Icons.Rounded.Title, Res.string.draft_heading) { apply(DraftFormat.Heading) }
        Tool(Icons.AutoMirrored.Rounded.FormatListBulleted, Res.string.draft_list) { apply(DraftFormat.Bullet) }
        Tool(Icons.Rounded.FormatQuote, Res.string.draft_quote) { apply(DraftFormat.Quote) }
    }
}

@Composable
internal fun DraftPreview(text: String, modifier: Modifier) {
    val scroll = rememberScrollState()
    Box(modifier) {
        Markdown(text, Modifier.fillMaxWidth().verticalScroll(scroll).padding(end = 10.dp))
        Box(Modifier.matchParentSize()) {
            VerticalScrollbar(
                rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                style = LocalScrollbarStyle.current.copy(
                    unhoverColor = Palette.TextSecondary.copy(alpha = .8f), hoverColor = Palette.TextPrimary,
                ),
            )
        }
    }
}
