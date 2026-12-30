package nl.bartvandermeeren.dudan.ui.openui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.CheckBox
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FormatBold
import androidx.compose.material.icons.rounded.FormatItalic
import androidx.compose.material.icons.rounded.FormatListNumbered
import androidx.compose.material.icons.rounded.FormatStrikethrough
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import org.jetbrains.compose.resources.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.openui.LineKind
import nl.bartvandermeeren.dudan.openui.Mark
import nl.bartvandermeeren.dudan.openui.RichDocument
import nl.bartvandermeeren.dudan.openui.RichLine
import nl.bartvandermeeren.dudan.openui.RichPart
import nl.bartvandermeeren.dudan.openui.RichText
import nl.bartvandermeeren.dudan.openui.SavedCard
import nl.bartvandermeeren.dudan.openui.SavedCards
import nl.bartvandermeeren.dudan.ui.components.GlassDropdownMenu
import nl.bartvandermeeren.dudan.ui.components.Markdown
import nl.bartvandermeeren.dudan.ui.components.pane
import nl.bartvandermeeren.dudan.ui.theme.GoogleSansCode
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette

/**
 * A document while the user writes in it. It outlives the pane, so folding the phone or going from the chat to
 * the library keeps the cursor and undo. [source] is the version it was started from.
 */
@Stable
internal class DocumentDraft(card: SavedCard) {
    class Field(rich: RichText) {
        var rich by mutableStateOf(rich)
        var value by mutableStateOf(TextFieldValue(rich.text))
        /** What the next letters look like, once a button was pressed without a selection. */
        var typing by mutableStateOf<Set<Mark>?>(null)
    }

    private class Step(val texts: List<RichText>, val focused: Int, val selection: TextRange)

    val source = card.source
    /** The document's texts by their place in it, cut into what can be edited and what stays as it is. */
    val parts: Map<Int, List<Pair<RichPart, Field?>>> = card.texts().mapValues { (_, text) ->
        RichDocument.read(text).map { part -> part to part.rich?.let(::Field) }
    }
    private val fields = parts.values.flatten().mapNotNull { it.second }
    var focused by mutableStateOf<Field?>(null)
    /** Goes up with every change, and [saved] follows once it is kept. */
    var version by mutableIntStateOf(0)
        private set
    var saved = 0
    private val undone = ArrayDeque<Step>()
    private val done = ArrayDeque<Step>()
    private var last = 0L
    var canUndo by mutableStateOf(false)
        private set
    var canRedo by mutableStateOf(false)
        private set

    fun texts(): Map<Int, String> = parts.mapValues { (_, list) -> RichDocument.write(list.map { it.first }, list.map { it.second?.rich }) }

    private fun step() = Step(fields.map { it.rich }, fields.indexOf(focused), focused?.value?.selection ?: TextRange.Zero)

    private fun changed() {
        version++
        canUndo = done.isNotEmpty()
        canRedo = undone.isNotEmpty()
    }

    /** Remembers how it was. Letters typed in one go are undone in one go. */
    private fun keep(together: Boolean) {
        val now = System.currentTimeMillis()
        if (!together || now - last > 900 || done.isEmpty()) {
            done.addLast(step())
            if (done.size > 200) done.removeFirst()
        }
        last = if (together) now else 0
        undone.clear()
    }

    fun type(field: Field, next: TextFieldValue) {
        val before = field.value
        if (next.text == field.rich.text) {
            if (next.selection != before.selection) field.typing = null
            field.value = next
            return
        }
        focused = field
        val (rich, caret) = field.rich.edit(next.text, before.selection.end, field.typing)
        keep(together = kotlin.math.abs(next.text.length - before.text.length) == 1 && !next.text.endsWith('\n') && before.selection.collapsed)
        field.rich = rich
        field.value = if (rich.text == next.text) next else TextFieldValue(rich.text, TextRange((caret ?: next.selection.end).coerceIn(0, rich.text.length)))
        changed()
    }

    private fun change(edit: (RichText, TextRange) -> RichText) {
        val field = focused ?: return
        val next = edit(field.rich, field.value.selection)
        if (next == field.rich) return
        keep(together = false)
        field.rich = next
        changed()
    }

    fun toggle(mark: Mark) {
        val field = focused ?: return
        val selection = field.value.selection
        if (selection.collapsed) field.typing = marks().let { if (mark in it) it - mark else it + mark }
        else change { text, range -> text.toggle(mark, range.min, range.max) }
    }

    fun line(line: RichLine) = change { text, range -> text.setLines(line, range.min, range.max) }
    fun indent(by: Int) = change { text, range -> text.indent(by, range.min, range.max) }

    fun marks(): Set<Mark> = focused?.let { it.typing ?: it.rich.marksIn(it.value.selection.min, it.value.selection.max) }.orEmpty()
    fun line(): RichLine? = focused?.let { field -> field.rich.lines.getOrNull(field.rich.linesIn(field.value.selection.min, field.value.selection.min).first) }
    fun selection(): String = focused?.let { it.rich.text.substring(it.value.selection.min, it.value.selection.max) }.orEmpty().trim()

    fun undo() = go(done, undone)
    fun redo() = go(undone, done)

    private fun go(from: ArrayDeque<Step>, to: ArrayDeque<Step>) {
        val step = from.removeLastOrNull() ?: return
        to.addLast(step())
        fields.forEachIndexed { i, field ->
            val text = step.texts[i]
            if (field.rich != text) {
                field.rich = text
                field.value = TextFieldValue(text.text, if (i == step.focused) step.selection.coerce(text.text.length) else TextRange(text.text.length))
            }
        }
        fields.getOrNull(step.focused)?.let { focused = it }
        last = 0
        changed()
    }

    private fun TextRange.coerce(length: Int) = TextRange(start.coerceIn(0, length), end.coerceIn(0, length))
}

/** One text of a document, as it reads, with a cursor in it. */
@Composable
internal fun RichFields(draft: DocumentDraft, part: Int, label: String) {
    val colors = MarkColors(LocalAccent.current.soft, Palette.TextSecondary, Palette.InlineCode)
    val type = MaterialTheme.typography
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        for ((source, field) in draft.parts[part].orEmpty()) {
            // Tables, code and pictures show between the text and can't be typed in.
            if (field == null) Markdown(remember(source) { SavedCards.document(source.markdown) }) else BasicTextField(
                value = field.value,
                onValueChange = { draft.type(field, it) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 32.dp)
                    .onFocusChanged { if (it.isFocused) draft.focused = field }
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) false else when {
                            event.key == Key.Tab -> { draft.indent(if (event.isShiftPressed) -1 else 1); true }
                            !event.isCtrlPressed -> false
                            event.key == Key.Z -> { if (event.isShiftPressed) draft.redo() else draft.undo(); true }
                            event.key == Key.Y -> { draft.redo(); true }
                            event.key == Key.B -> { draft.toggle(Mark.Bold); true }
                            event.key == Key.I -> { draft.toggle(Mark.Italic); true }
                            else -> false
                        }
                    }
                    .semantics { contentDescription = label },
                // Without a fixed line height, a heading gets the room it needs.
                textStyle = type.bodyLarge.copy(color = Palette.TextPrimary, lineHeight = TextUnit.Unspecified),
                cursorBrush = SolidColor(LocalAccent.current.soft),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                visualTransformation = remember(field.rich, colors) { RichLook(field.rich, colors) },
            )
        }
    }
}

private data class MarkColors(val link: Color, val quiet: Color, val code: Color)

/** Draws the formatting beside the text into it: bullets, numbers and room between paragraphs aren't in the text itself. */
private data class RichLook(val rich: RichText, val colors: MarkColors) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        // For a frame the field can hold a text whose formatting is still on its way.
        if (text.text != rich.text) return TransformedText(text, OffsetMapping.Identity)
        val rows = rich.text.split('\n')
        val numbers = rich.numbers()
        val starts = IntArray(rows.size)
        val shown = IntArray(rows.size)
        val out = buildAnnotatedString {
            var at = 0
            for ((i, row) in rows.withIndex()) {
                val line = rich.lines[i]
                if (i > 0) {
                    append('\n')
                    val previous = rich.lines[i - 1]
                    if (!line.soft && !(line.kind.isList && previous.kind.isList)) {
                        pushStyle(SpanStyle(fontSize = 7.sp))
                        append('\n')
                        pop()
                    }
                }
                val sign = when (line.kind) {
                    LineKind.Bullet -> "•  "
                    LineKind.Number -> "${numbers[i]}.  "
                    LineKind.Task -> if (line.done) "☑  " else "☐  "
                    LineKind.Quote -> "▎ "
                    else -> ""
                }
                if (sign.isNotEmpty()) {
                    pushStyle(SpanStyle(color = colors.quiet))
                    append("\u2003".repeat(if (line.kind.isList) line.level * 2 else 0) + sign)
                    pop()
                }
                starts[i] = at
                shown[i] = length
                pushStyle(
                    when (line.kind) {
                        // As Markdown draws them, so nothing jumps between reading and writing.
                        LineKind.Heading -> when (line.level) {
                            1 -> SpanStyle(fontSize = 25.sp, fontWeight = FontWeight.Medium)
                            2 -> SpanStyle(fontSize = 22.sp, fontWeight = FontWeight.Medium)
                            3 -> SpanStyle(fontSize = 19.sp, fontWeight = FontWeight.Medium)
                            else -> SpanStyle(fontWeight = FontWeight.SemiBold)
                        }
                        LineKind.Quote -> SpanStyle(color = colors.quiet)
                        else -> SpanStyle()
                    },
                )
                append(row)
                pop()
                at += row.length + 1
            }
            for (span in rich.marks) {
                val style = when (span.mark) {
                    Mark.Bold -> SpanStyle(fontWeight = FontWeight.Bold)
                    Mark.Italic -> SpanStyle(fontStyle = FontStyle.Italic)
                    Mark.Strike -> SpanStyle(textDecoration = TextDecoration.LineThrough)
                    Mark.Code -> SpanStyle(fontFamily = GoogleSansCode, background = colors.code)
                    Mark.Link -> SpanStyle(color = colors.link)
                }
                for (i in rows.indices) {
                    val from = maxOf(span.start, starts[i])
                    val to = minOf(span.end, starts[i] + rows[i].length)
                    if (from < to) addStyle(style, shown[i] + from - starts[i], shown[i] + to - starts[i])
                }
            }
        }
        return TransformedText(out, object : OffsetMapping {
            override fun originalToTransformed(offset: Int): Int {
                val i = starts.indexOfLast { it <= offset }.coerceAtLeast(0)
                return shown[i] + (offset - starts[i]).coerceAtMost(rows[i].length)
            }

            override fun transformedToOriginal(offset: Int): Int {
                val i = shown.indexOfLast { it <= offset }
                if (i < 0) return 0
                val end = shown[i] + rows[i].length
                // On the bullet of the next line, or in the gap above it, is at the start of that line.
                return if (offset > end && i < rows.lastIndex) starts[i + 1] else starts[i] + (offset - shown[i]).coerceAtMost(rows[i].length)
            }
        })
    }
}

/** What can be done where the cursor is. It never takes the keyboard away from the text. */
@Composable
internal fun FormatBar(draft: DocumentDraft, modifier: Modifier = Modifier, onAsk: ((String) -> Unit)?) {
    val shape = RoundedCornerShape(24.dp)
    val marks = draft.marks()
    val line = draft.line()
    var styles by remember { mutableStateOf(false) }
    Row(
        modifier.clip(shape).pane(shape, Palette.MenuSolid, outline = Palette.Hairline).horizontalScroll(rememberScrollState())
            .padding(horizontal = 4.dp).focusProperties { canFocus = false },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BarButton(Icons.AutoMirrored.Rounded.Undo, stringResource(Res.string.editor_undo), enabled = draft.canUndo) { draft.undo() }
        BarButton(Icons.AutoMirrored.Rounded.Redo, stringResource(Res.string.editor_redo), enabled = draft.canRedo) { draft.redo() }
        VerticalDivider(Modifier.heightIn(max = 24.dp).padding(horizontal = 4.dp), color = Palette.Hairline)
        if (onAsk != null && draft.selection().isNotEmpty()) AskButton { onAsk(draft.selection()) }
        Box {
            Row(
                Modifier.clip(RoundedCornerShape(16.dp)).focusProperties { canFocus = false }.clickable(role = Role.Button) { styles = true }
                    .heightIn(min = 48.dp).padding(start = 12.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (line?.kind == LineKind.Heading) stringResource(Res.string.editor_heading, line.level) else stringResource(Res.string.editor_text),
                    style = MaterialTheme.typography.labelLarge, color = Palette.TextPrimary, maxLines = 1,
                )
                Icon(Icons.Rounded.ExpandMore, stringResource(Res.string.editor_style), Modifier.size(20.dp), tint = Palette.TextSecondary)
            }
            GlassDropdownMenu(styles, { styles = false }) {
                DropdownMenuItem(text = { Text(stringResource(Res.string.editor_text)) }, onClick = {
                    styles = false
                    if (line?.kind == LineKind.Heading) draft.line(line)
                })
                for (level in 1..3) DropdownMenuItem(
                    text = { Text(stringResource(Res.string.editor_heading, level), style = when (level) { 1 -> MaterialTheme.typography.headlineSmall; 2 -> MaterialTheme.typography.titleLarge; else -> MaterialTheme.typography.titleMedium }) },
                    onClick = { styles = false; if (line?.kind != LineKind.Heading || line.level != level) draft.line(RichLine(LineKind.Heading, level)) },
                )
            }
        }
        BarButton(Icons.Rounded.FormatBold, stringResource(Res.string.editor_bold), Mark.Bold in marks) { draft.toggle(Mark.Bold) }
        BarButton(Icons.Rounded.FormatItalic, stringResource(Res.string.editor_italic), Mark.Italic in marks) { draft.toggle(Mark.Italic) }
        BarButton(Icons.Rounded.FormatStrikethrough, stringResource(Res.string.editor_strike), Mark.Strike in marks) { draft.toggle(Mark.Strike) }
        BarButton(Icons.Rounded.Code, stringResource(Res.string.editor_code), Mark.Code in marks) { draft.toggle(Mark.Code) }
        VerticalDivider(Modifier.heightIn(max = 24.dp).padding(horizontal = 4.dp), color = Palette.Hairline)
        BarButton(Icons.AutoMirrored.Rounded.FormatListBulleted, stringResource(Res.string.editor_bullets), line?.kind == LineKind.Bullet) { draft.line(RichLine(LineKind.Bullet)) }
        BarButton(Icons.Rounded.FormatListNumbered, stringResource(Res.string.editor_numbers), line?.kind == LineKind.Number) { draft.line(RichLine(LineKind.Number)) }
        BarButton(Icons.Rounded.CheckBox, stringResource(Res.string.editor_tasks), line?.kind == LineKind.Task) { draft.line(RichLine(LineKind.Task)) }
    }
}

@Composable
internal fun BarButton(icon: ImageVector, label: String, active: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val accent = LocalAccent.current.soft
    Box(
        Modifier.size(48.dp).padding(3.dp).clip(RoundedCornerShape(14.dp)).background(if (active) accent.copy(alpha = .2f) else Color.Transparent)
            .focusProperties { canFocus = false }.semantics { selected = active }.clickable(enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, Modifier.size(22.dp), tint = if (active) accent else if (enabled) Palette.Icon else Palette.Icon.copy(alpha = .35f)) }
}
