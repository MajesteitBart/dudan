package nl.bartvandermeeren.dudan.openui

import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.Link
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text

enum class Mark { Bold, Italic, Strike, Code, Link }

data class MarkSpan(val start: Int, val end: Int, val mark: Mark, val url: String? = null)

enum class LineKind { Text, Heading, Bullet, Number, Task, Quote;
    val isList get() = this == Bullet || this == Number || this == Task
}

/** What one line is. [level] is a heading's level, or how deep a list item sits. [first] is where a numbered list starts. */
data class RichLine(val kind: LineKind = LineKind.Text, val level: Int = 0, val done: Boolean = false, val soft: Boolean = false, val first: Int = 1)

/**
 * Text with its formatting beside it, as it is edited: no Markdown signs in [text], one [RichLine] for every
 * line and [marks] over ranges of it. Nothing here changes; an edit gives a new one, which makes undo a list.
 */
data class RichText(val text: String, val lines: List<RichLine>, val marks: List<MarkSpan> = emptyList()) {
    private fun lineAt(position: Int): Int = text.substring(0, position.coerceIn(0, text.length)).count { it == '\n' }

    /** The lines that [start]..[end] touches. */
    fun linesIn(start: Int, end: Int): IntRange = lineAt(start)..lineAt(end)

    /** Where line [index] starts in [text]. */
    fun startOf(index: Int): Int {
        var at = 0
        repeat(index) { at = text.indexOf('\n', at) + 1 }
        return at
    }

    /** What applies to all of [start]..[end], or to what is typed at [start] when that is empty. */
    fun marksIn(start: Int, end: Int): Set<Mark> = Mark.entries.filterTo(LinkedHashSet()) { mark ->
        if (start == end) marks.any { it.mark == mark && it.start < start && start <= it.end }
        else (start until end).filter { !text[it].isWhitespace() }.let { at -> at.isNotEmpty() && at.all { i -> marks.any { it.mark == mark && i >= it.start && i < it.end } } }
    }

    /**
     * The text after the user changed it to [input] in the field. [caret] is where the cursor was before, and
     * [typing] what new text should look like when a button said so. The result's text can differ from [input]:
     * Return on an empty list item ends the list, and `- ` at the start of a line begins one.
     */
    fun edit(input: String, caret: Int, typing: Set<Mark>? = null): Pair<RichText, Int?> {
        val next = if ('\r' in input) input.replace("\r\n", "\n").replace('\r', '\n') else input
        if (next == text) return this to null
        // It starts at the cursor or before it. Without that, a Return above another line break would seem to be below it.
        var from = 0
        val most = minOf(text.length, next.length)
        while (from < minOf(most, caret.coerceAtLeast(0)) && text[from] == next[from]) from++
        var tail = 0
        while (tail < most - from && text[text.length - 1 - tail] == next[next.length - 1 - tail]) tail++
        val oldEnd = text.length - tail
        val added = next.substring(from, next.length - tail)
        val removed = text.substring(from, oldEnd)
        val firstLine = lineAt(from)
        val lastLine = lineAt(oldEnd)
        val line = lines[firstLine]
        val lineText = text.lines()[firstLine]
        if (added == "\n" && removed.isEmpty() && lineText.isBlank() && line.kind != LineKind.Text) {
            return copy(lines = lines.with(firstLine) { if (it.kind.isList && it.level > 0) it.copy(level = it.level - 1) else RichLine() }) to from
        }
        if (removed == "\n" && added.isEmpty() && caret >= oldEnd && lines[lastLine].kind != LineKind.Text) {
            return copy(lines = lines.with(lastLine) { RichLine() }) to oldEnd
        }

        val delta = added.length - removed.length
        fun moved(position: Int, start: Boolean) = when {
            position < from || (position == from && !start) -> position
            position >= oldEnd -> position + delta
            else -> if (start) from + added.length else from
        }
        var spans = marks.mapNotNull { span ->
            val grows = typing == null && span.end == from && removed.isEmpty() && span.start < from &&
                span.mark != Mark.Link && '\n' !in added
            val start = if (span.start == from && removed.isEmpty()) span.start + added.length else moved(span.start, start = true)
            span.copy(start = start, end = if (grows) span.end + added.length else moved(span.end, start = false)).takeIf { it.end > it.start }
        }
        if (typing != null && added.isNotEmpty()) {
            val end = from + added.length
            spans = spans.flatMap { it.without(from, end) } + typing.filter { it != Mark.Link }.map { MarkSpan(from, end, it) }
        }
        val breaks = added.count { it == '\n' }
        val merged = if (lastLine > firstLine && from == startOf(firstLine) && breaks == 0) lines[lastLine] else line
        // A new item goes on in the list; under a heading ordinary text starts.
        val after = when {
            breaks == 0 -> emptyList()
            from == startOf(firstLine) && lineText.isNotEmpty() -> List(breaks) { merged }
            line.kind.isList || line.kind == LineKind.Quote -> List(breaks) { line.copy(done = false, soft = false, first = 1) }
            else -> List(breaks) { RichLine() }
        }
        val rows = lines.subList(0, firstLine) + merged + after + lines.subList(lastLine + 1, lines.size)
        val result = RichText(next, rows, spans.joined())
        val end = from + added.length
        return result.shortcut(firstLine, end, added) ?: (result to end.takeIf { input != next })
    }

    /** `- `, `1. `, `[] ` and `# ` typed at the start of plain text. */
    private fun shortcut(index: Int, caret: Int, added: String): Pair<RichText, Int?>? {
        if (added != " " || lines[index].kind != LineKind.Text) return null
        val start = startOf(index)
        val typed = text.substring(start, caret)
        val line = when (typed) {
            "- ", "* " -> RichLine(LineKind.Bullet)
            "1. " -> RichLine(LineKind.Number)
            "[] ", "[ ] " -> RichLine(LineKind.Task)
            "# ", "## ", "### " -> RichLine(LineKind.Heading, typed.length - 1)
            else -> return null
        }
        val rest = text.removeRange(start, caret)
        return RichText(rest, lines.with(index) { line }, marks.mapNotNull { span ->
            span.copy(start = maxOf(start, span.start - typed.length).coerceAtMost(span.start), end = if (span.end <= start) span.end else span.end - typed.length)
                .takeIf { it.end > it.start }
        }) to start
    }

    /** Puts [mark] on all of [start]..[end], or takes it off when it is there already. */
    fun toggle(mark: Mark, start: Int, end: Int): RichText {
        if (start >= end) return this
        val off = mark in marksIn(start, end)
        val rest = marks.flatMap { if (it.mark == mark) it.without(start, end) else listOf(it) }
        return copy(marks = (if (off) rest else rest + MarkSpan(start, end, mark)).joined())
    }

    /** Makes the lines in [start]..[end] [line], or plain text when they all are already. */
    fun setLines(line: RichLine, start: Int, end: Int): RichText {
        val range = linesIn(start, end)
        val same = range.all { lines[it].kind == line.kind && (line.kind != LineKind.Heading || lines[it].level == line.level) }
        return copy(lines = lines.mapIndexed { i, old ->
            when {
                i !in range -> old
                same -> RichLine()
                line.kind.isList && old.kind.isList -> old.copy(kind = line.kind, done = false)
                else -> line
            }
        })
    }

    /** The tags that people know from other editors: a list item sits one deeper, or comes back. */
    fun indent(by: Int, start: Int, end: Int): RichText {
        val range = linesIn(start, end)
        return copy(lines = lines.mapIndexed { i, old ->
            val above = lines.getOrNull(i - 1)?.takeIf { it.kind.isList }?.level ?: -1
            if (i in range && old.kind.isList) old.copy(level = (old.level + by).coerceIn(0, minOf(MAX_DEPTH, above + 1))) else old
        })
    }

    /** The number in front of each line of a numbered list, and 0 for other lines. */
    fun numbers(): List<Int> {
        val at = HashMap<Int, Int>()
        return lines.map { line ->
            if (!line.kind.isList) at.clear() else at.keys.removeAll { it > line.level }
            if (line.kind != LineKind.Number) {
                at.remove(line.level)
                0
            } else (at[line.level]?.plus(1) ?: line.first).also { at[line.level] = it }
        }
    }

    fun toMarkdown(): String {
        val out = StringBuilder()
        val rows = text.lines()
        val numbers = numbers()
        // How far the text of each list level is from the margin.
        val indents = ArrayDeque<Int>()
        var before: RichLine? = null
        for ((i, line) in lines.withIndex()) {
            val row = rows[i]
            if (row.isBlank() && !line.kind.isList) continue
            val start = startOf(i)
            val inline = Inline.write(row, marks.mapNotNull { span ->
                span.copy(start = maxOf(span.start - start, 0), end = minOf(span.end - start, row.length)).takeIf { it.end > it.start }
            }, listItem = line.kind.isList)
            if (line.soft && before != null) {
                out.append("  \n").append(" ".repeat(if (before.kind.isList) indents.lastOrNull() ?: 0 else 0))
                    .append(if (before.kind == LineKind.Quote) "> " else "").append(inline)
                continue
            }
            val previous = before
            if (previous != null) out.append(
                when {
                    line.kind.isList && previous.kind.isList -> "\n"
                    line.kind == LineKind.Quote && previous.kind == LineKind.Quote -> "\n>\n"
                    else -> "\n\n"
                },
            )
            when {
                line.kind.isList -> {
                    while (indents.size > line.level) indents.removeLast()
                    val margin = indents.lastOrNull() ?: 0
                    val marker = if (line.kind == LineKind.Number) "${numbers[i]}. " else "- "
                    indents.addLast(margin + marker.length)
                    out.append(" ".repeat(margin)).append(marker)
                    if (line.kind == LineKind.Task) out.append(if (line.done) "[x] " else "[ ] ")
                }
                else -> {
                    indents.clear()
                    if (line.kind == LineKind.Heading) out.append("#".repeat(line.level.coerceIn(1, 6))).append(' ')
                    if (line.kind == LineKind.Quote) out.append("> ")
                }
            }
            out.append(inline)
            before = line
        }
        return out.toString()
    }

    companion object {
        private const val MAX_DEPTH = 4
        val Empty = RichText("", listOf(RichLine()))

        private fun List<RichLine>.with(index: Int, change: (RichLine) -> RichLine) = mapIndexed { i, line -> if (i == index) change(line) else line }

        private fun MarkSpan.without(from: Int, to: Int): List<MarkSpan> =
            if (end <= from || start >= to) listOf(this)
            else listOf(copy(end = from), copy(start = to)).filter { it.end > it.start }

        internal fun List<MarkSpan>.joined(): List<MarkSpan> {
            val out = mutableListOf<MarkSpan>()
            for (span in sortedWith(compareBy({ it.mark }, { it.url }, { it.start }))) {
                val last = out.lastOrNull()
                if (last != null && last.mark == span.mark && last.url == span.url && span.start <= last.end) {
                    out[out.lastIndex] = last.copy(end = maxOf(last.end, span.end))
                } else out += span
            }
            return out.sortedWith(compareBy({ it.start }, { it.end }, { it.mark }))
        }

        /** The formatted text of [blocks], or null when one of them holds something this can't show or write back. */
        internal fun of(blocks: List<Node>): RichText? {
            val reader = Reader()
            return if (blocks.all(reader::block)) reader.result() else null
        }
    }

    private class Reader {
        private val text = StringBuilder()
        private val lines = mutableListOf<RichLine>()
        private val marks = mutableListOf<MarkSpan>()

        fun result() = if (lines.isEmpty()) Empty else RichText(text.toString(), lines, marks.joined())

        fun block(node: Node): Boolean = when (node) {
            is Paragraph -> line(node, RichLine())
            is Heading -> line(node, RichLine(LineKind.Heading, node.level))
            is BlockQuote -> node.children().all { it is Paragraph && line(it, RichLine(LineKind.Quote)) }
            is BulletList -> list(node, 0, null)
            is OrderedList -> list(node, 0, node.markerStartNumber ?: 1)
            else -> false
        }

        private fun list(node: Node, depth: Int, first: Int?): Boolean = depth <= MAX_DEPTH && node.children().withIndex().all { (index, item) ->
            var parts = (item as ListItem).children()
            val task = parts.firstOrNull() as? TaskItem
            if (task != null) parts = parts.drop(1)
            val row = parts.firstOrNull() as? Paragraph ?: return@all false
            if (task != null && first != null) return@all false
            val kind = if (task != null) LineKind.Task else if (first != null) LineKind.Number else LineKind.Bullet
            line(row, RichLine(kind, depth, task?.checked == true, first = if (index == 0) first ?: 1 else 1)) && parts.drop(1).all { nested ->
                when (nested) {
                    is BulletList -> list(nested, depth + 1, null)
                    is OrderedList -> list(nested, depth + 1, nested.markerStartNumber ?: 1)
                    else -> false
                }
            }
        }

        private fun line(node: Node, line: RichLine): Boolean {
            if (lines.isNotEmpty()) text.append('\n')
            lines += line
            return node.children().all { inline(it) }
        }

        private fun inline(node: Node): Boolean {
            val start = text.length
            fun marked(mark: Mark, url: String? = null): Boolean = node.children().all(::inline).also {
                if (text.length > start) marks += MarkSpan(start, text.length, mark, url)
            }
            return when (node) {
                is Text -> true.also { text.append(node.literal) }
                is SoftLineBreak -> true.also { text.append(' ') }
                is HardLineBreak -> true.also {
                    text.append('\n')
                    lines += lines.last().copy(soft = true)
                }
                is Code -> true.also {
                    text.append(node.literal)
                    marks += MarkSpan(start, text.length, Mark.Code)
                }
                is StrongEmphasis -> marked(Mark.Bold)
                is Emphasis -> marked(Mark.Italic)
                is Strikethrough -> marked(Mark.Strike)
                is Link -> node.title.isNullOrEmpty() && marked(Mark.Link, node.destination)
                else -> false
            }
        }
    }

    /** One line of text and marks as Markdown that reads back as exactly that. */
    private object Inline {
        private val everySign = Regex("([\\\\`*_{}\\[\\]()#+\\-.!~<>&|=:])")
        private val start = Regex("^(#{1,6}(?=\\s|$)|[-+*](?=\\s|$)|>|={2,}|-{2,}|\\[(?=[ xX]\\]))")
        private val number = Regex("^(\\d{1,9})([.)])(?=\\s|$)")

        fun write(text: String, marks: List<MarkSpan>, listItem: Boolean): String {
            // Emphasis can't start or end with a space, so those stay outside it.
            val trimmed = marks.mapNotNull { span ->
                var from = span.start
                var to = span.end
                while (from < to && text[from].isWhitespace()) from++
                while (to > from && text[to - 1].isWhitespace()) to--
                span.copy(start = from, end = to).takeIf { to > from }
            }.joined()
            val wanted = text.trim() to trimmed.map { it.copy(start = it.start - lead(text), end = it.end - lead(text)) }
            for (escape in listOf(::light, ::full)) for (italic in listOf('*', '_')) {
                val out = render(text.trim(), wanted.second, italic, escape, listItem)
                val back = reads(out, listItem)
                if (back != null && back.first == wanted.first && looks(back) == looks(wanted)) return out
            }
            // Formatting that Markdown has no way to write. The words matter more.
            return full(text.trim(), true)
        }

        /** How each letter looks. Whether a space between two bold words is bold itself doesn't show. */
        private fun looks(line: Pair<String, List<MarkSpan>>) = line.first.indices.filter { !line.first[it].isWhitespace() }.map { i ->
            line.second.filter { i >= it.start && i < it.end }.mapTo(HashSet()) { it.mark to it.url }
        }

        private fun lead(text: String) = text.length - text.trimStart().length

        private fun reads(markdown: String, listItem: Boolean): Pair<String, List<MarkSpan>>? {
            val page = TaskLists.parse(if (listItem) "- $markdown" else markdown)
            val rich = of(page.children()) ?: return null
            if (rich.lines.singleOrNull()?.kind != if (listItem) LineKind.Bullet else LineKind.Text) return null
            return rich.text to rich.marks
        }

        private fun light(text: String, first: Boolean): String {
            val out = StringBuilder()
            for ((i, c) in text.withIndex()) {
                val before = text.getOrNull(i - 1)
                val after = text.getOrNull(i + 1)
                val sign = when (c) {
                    '\\', '`' -> true
                    '*', '~' -> !((before == null || before == ' ') && (after == null || after == ' '))
                    '_' -> !(before?.isLetterOrDigit() == true && after?.isLetterOrDigit() == true)
                    '<' -> after?.isLetter() == true || after == '/' || after == '!'
                    '[' -> text.indexOf("](", i) > i
                    '&' -> after?.isLetter() == true || after == '#'
                    else -> false
                }
                if (sign) out.append('\\')
                out.append(c)
            }
            if (!first) return out.toString()
            return out.toString().replace(start) { "\\" + it.value }.replace(number) { it.groupValues[1] + "\\" + it.groupValues[2] }
        }

        private fun full(text: String, @Suppress("UNUSED_PARAMETER") first: Boolean) = text.replace(everySign, "\\\\$1")

        private fun render(text: String, marks: List<MarkSpan>, italic: Char, escape: (String, Boolean) -> String, listItem: Boolean): String {
            val out = StringBuilder()
            val open = ArrayDeque<MarkSpan>()
            fun sign(span: MarkSpan, closing: Boolean) = when (span.mark) {
                Mark.Bold -> "**"
                Mark.Italic -> italic.toString()
                Mark.Strike -> "~~"
                Mark.Code -> "`"
                Mark.Link -> if (closing) "](${span.url.orEmpty().let { if (it.any { c -> c == ' ' || c == '(' || c == ')' }) "<$it>" else it }})" else "["
            }
            val cuts = (marks.flatMap { listOf(it.start, it.end) } + listOf(0, text.length)).distinct().sorted()
            for ((i, at) in cuts.withIndex()) {
                val lost = open.indexOfFirst { it.end <= at }
                val again = mutableListOf<MarkSpan>()
                if (lost >= 0) {
                    // Signs belong against a word, with the space outside them.
                    val spaces = out.takeLastWhile { it == ' ' }.toString().takeIf { open.last().mark != Mark.Code }.orEmpty()
                    out.setLength(out.length - spaces.length)
                    while (open.size > lost) open.removeLast().let { span ->
                        out.append(sign(span, true))
                        if (span.end > at) again += span
                    }
                    out.append(spaces)
                }
                val to = cuts.getOrNull(i + 1)
                val part = if (to == null) "" else text.substring(at, to)
                val opening = marks.filter { it.start == at } + again
                val gap = if (opening.isEmpty() || opening.any { it.mark == Mark.Code }) "" else part.takeWhile { it == ' ' }
                out.append(gap)
                // The one that ends last goes outside. Code is always the innermost.
                for (span in opening.sortedWith(compareBy<MarkSpan> { it.mark == Mark.Code }.thenByDescending { it.end }.thenBy { it.mark })) {
                    out.append(sign(span, false))
                    open.addLast(span)
                }
                val bare = open.lastOrNull()?.mark == Mark.Code || open.any { it.mark == Mark.Link && text.substring(it.start, it.end) == it.url }
                val rest = part.substring(gap.length)
                out.append(if (bare) rest else escape(rest, at == 0 && open.isEmpty() || (at == 0 && listItem)))
            }
            // An address that is its own text is just that address.
            return marks.filter { it.mark == Mark.Link && text.substring(it.start, it.end) == it.url }
                .fold(out.toString()) { s, link -> s.replace("[${link.url}](${link.url})", link.url.orEmpty()) }
        }
    }
}

/** A stretch of a document's Markdown: text to edit, or a table, code or picture that stays as it is. */
data class RichPart(val markdown: String, val rich: RichText?)

/** Markdown as parts to edit. What isn't touched comes back character for character. */
object RichDocument {
    fun read(markdown: String): List<RichPart> {
        val blocks = TaskLists.parse(markdown).children()
        val starts = blocks.map { block ->
            val at = block.sourceSpans.firstOrNull()?.inputIndex ?: return listOf(RichPart(markdown, null))
            markdown.lastIndexOf('\n', (at - 1).coerceAtLeast(0)).let { if (at == 0) 0 else it + 1 }
        }
        if (blocks.isEmpty()) return listOf(RichPart(markdown, RichText.Empty))
        val runs = mutableListOf<MutableList<Int>>()
        for (i in blocks.indices) {
            val editable = RichText.of(listOf(blocks[i])) != null
            if (editable && runs.lastOrNull()?.let { RichText.of(listOf(blocks[it.last()])) != null } == true) runs.last() += i else runs += mutableListOf(i)
        }
        return runs.mapIndexed { r, run ->
            val from = if (r == 0) 0 else starts[run.first()]
            val to = runs.getOrNull(r + 1)?.let { starts[it.first()] } ?: markdown.length
            RichPart(markdown.substring(from, to), RichText.of(run.map { blocks[it] }))
        }
    }

    /** The Markdown of [parts], in which each that differs from [before] is written anew. */
    fun write(before: List<RichPart>, parts: List<RichText?>): String = buildString {
        for ((i, part) in before.withIndex()) {
            val now = parts[i]
            if (now == null || now == part.rich) append(part.markdown) else {
                append(now.toMarkdown())
                append(part.markdown.substring(part.markdown.trimEnd().length).ifEmpty { if (i < before.lastIndex) "\n\n" else "" })
            }
        }
    }
}

internal fun Node.children(): List<Node> = generateSequence(firstChild) { it.next }.toList()
