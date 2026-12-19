package nl.bartvandermeeren.dudan.ui.components

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow

internal class LinkTarget {
    var url: String? = null
}

internal val LocalLinkTarget = compositionLocalOf<LinkTarget?> { null }

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun LinkText(
    text: AnnotatedString,
    modifier: Modifier,
    style: TextStyle,
    color: Color,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
) {
    val target = LocalLinkTarget.current
    if (target == null || !text.hasLinkAnnotations(0, text.length)) {
        Text(text, modifier, style = style, color = color, maxLines = maxLines, overflow = overflow)
        return
    }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    Text(
        text,
        modifier.onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { event ->
            if (event.buttons.isSecondaryPressed) target.url = layout?.linkAt(event.changes.first().position)
        },
        style = style, color = color, maxLines = maxLines, overflow = overflow,
        onTextLayout = { layout = it },
    )
}

private fun TextLayoutResult.linkAt(position: Offset): String? {
    // The nearest caret can sit on either side of the glyph, or in whitespace beyond the line.
    val caret = getOffsetForPosition(position)
    val text = layoutInput.text
    for (index in caret downTo caret - 1) {
        if (index !in text.indices || !getBoundingBox(index).contains(position)) continue
        val link = text.getLinkAnnotations(index, index + 1).firstOrNull()?.item as? LinkAnnotation.Url
        return link?.url
    }
    return null
}
