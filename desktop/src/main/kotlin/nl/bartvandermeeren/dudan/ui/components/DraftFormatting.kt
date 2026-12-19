package nl.bartvandermeeren.dudan.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextDecoration
import nl.bartvandermeeren.dudan.ui.theme.GoogleSansCode
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.node.*
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser

internal enum class DraftFormat(val mark: String, val block: Boolean = false) {
    Bold("**"), Italic("_"), Strike("~~"), Code("`"),
    Heading("## ", true), Bullet("- ", true), Quote("> ", true),
}

internal fun TextFieldValue.insertDraft(replacement: String): TextFieldValue {
    val start = selection.min
    return TextFieldValue(text.replaceRange(start, selection.max, replacement), TextRange(start + replacement.length))
}

/** Keep Markdown as the draft, including when switching chats or queuing a follow-up. */
internal fun TextFieldValue.formatDraft(format: DraftFormat): TextFieldValue {
    val start = selection.min
    val end = selection.max
    if (format.block) {
        val first = text.lastIndexOf('\n', start - 1) + 1
        val last = if (end > start && text[end - 1] == '\n') end - 1
            else text.indexOf('\n', end).takeIf { it >= 0 } ?: text.length
        val lines = text.substring(first, last).split('\n')
        val remove = lines.all { it.startsWith(format.mark) }
        val content = lines.joinToString("\n") { if (remove) it.removePrefix(format.mark) else format.mark + it }
        val next = if (selection.collapsed) {
            val delta = if (remove) -format.mark.length else format.mark.length
            TextRange(maxOf(first, start + delta))
        } else TextRange(first, first + content.length)
        return TextFieldValue(text.replaceRange(first, last, content), next)
    }
    val raw = text.substring(start, end)
    val mark = if (format == DraftFormat.Code && '\n' in raw) "```" else format.mark
    val open = if (mark == "```") "$mark\n" else mark
    val close = if (mark == "```") "\n$mark" else mark
    val wrapped = start >= open.length && text.startsWith(open, start - open.length) && text.startsWith(close, end)
    if (wrapped) return TextFieldValue(
        text.replaceRange(start - open.length, end + close.length, raw),
        TextRange(start - open.length, end - open.length),
    )
    if (raw.length >= open.length + close.length && raw.startsWith(open) && raw.endsWith(close)) {
        val inner = raw.substring(open.length, raw.length - close.length)
        return TextFieldValue(text.replaceRange(start, end, inner), TextRange(start, start + inner.length))
    }
    if (format == DraftFormat.Code) {
        val before = if (mark.length > 1 && start > 0 && text[start - 1] != '\n') "\n" else ""
        val after = if (mark.length > 1 && end < text.length && text[end] != '\n') "\n" else ""
        val inside = start + before.length + open.length
        return TextFieldValue(text.replaceRange(start, end, before + open + raw + close + after),
            TextRange(inside, inside + raw.length))
    }
    val leading = raw.takeWhile { it.isWhitespace() }.length
    val body = raw.trim()
    val content = raw.replaceRange(leading, leading + body.length, open + body + close)
    val inside = start + leading + open.length
    return TextFieldValue(text.replaceRange(start, end, content), TextRange(inside, inside + body.length))
}

private val listPrefix = Regex("""^(\s*)([-+*>]|(\d{1,8})[.)])\s+""")

internal fun TextFieldValue.lineBreak(): TextFieldValue {
    if (!selection.collapsed) return insertDraft("\n")
    val start = text.lastIndexOf('\n', selection.start - 1) + 1
    val line = text.substring(start, selection.start)
    val prefix = listPrefix.find(line) ?: return insertDraft("\n")
    if (line == prefix.value && (selection.start == text.length || text[selection.start] == '\n')) {
        return TextFieldValue(text.removeRange(start, selection.start), TextRange(start))
    }
    val number = prefix.groupValues[3]
    val next = if (number.isEmpty()) prefix.value else prefix.value.replaceFirst(number, (number.toInt() + 1).toString())
    return insertDraft("\n$next")
}

private val draftParser = Parser.builder()
    .extensions(listOf(StrikethroughExtension.create()))
    .includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES)
    .build()

/** Format in place with one-to-one offsets, so moving the caret never skips a source character. */
internal class DraftHighlight(private val skills: Set<String>, private val accent: Color) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val result = AnnotatedString.Builder(highlightSkillTags(text, skills, accent))
        val root = draftParser.parse(text.text)
        var node = root.firstChild
        while (node != null) {
            val style = when (node) {
                is StrongEmphasis, is Heading -> SpanStyle(fontWeight = FontWeight.Bold)
                is Emphasis, is BlockQuote -> SpanStyle(fontStyle = FontStyle.Italic)
                is Strikethrough -> SpanStyle(textDecoration = TextDecoration.LineThrough)
                is FencedCodeBlock, is IndentedCodeBlock, is Code -> SpanStyle(fontFamily = GoogleSansCode, background = Palette.InlineCode)
                is Link -> SpanStyle(color = accent, textDecoration = TextDecoration.Underline)
                else -> null
            }
            if (style != null) for (span in node.sourceSpans) {
                result.addStyle(style, span.inputIndex, span.inputIndex + span.length)
            }
            if (node.firstChild != null) {
                node = node.firstChild
            } else {
                while (node != null && node.next == null) node = node.parent
                node = node?.next
            }
        }
        return TransformedText(result.toAnnotatedString(), OffsetMapping.Identity)
    }
}
