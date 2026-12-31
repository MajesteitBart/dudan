package nl.bartvandermeeren.dudan.openui

import org.commonmark.ext.autolink.AutolinkExtension
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.Code
import org.commonmark.node.CustomNode
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.Text
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser

/**
 * A list item with a box. It is the first child of its ListItem, in place of the box the agent typed.
 * [group] and [item] name it the way a check box group in a saved card would.
 */
class TaskItem internal constructor(
    val group: String,
    val item: String,
    /** What the agent wrote. The user's own choice, when there is one, is in the card. */
    val checked: Boolean,
    internal val box: String,
    internal val at: Int,
) : CustomNode()

/**
 * Task lists in the Markdown of saved cards and documents: `- [ ] Dog food`, `- [x] Eggs` and the
 * same with ☐, ☑ or ☒. An item is named by its text, within the headings above it. Code stays code.
 */
internal object TaskLists {
    private const val GROUP = "tasks"
    private val box = Regex("^(\\[[ xX]](?=\\s)|[\\u2610-\\u2612]\\uFE0F?)\\s*")
    private val parser = Parser.builder()
        .extensions(listOf(TablesExtension.create(), StrikethroughExtension.create(), AutolinkExtension.create()))
        .includeSourceSpans(IncludeSourceSpans.BLOCKS)
        .build()

    /** [markdown] for the chat's renderer, with a [TaskItem] on every item that has a box. OpenUI in a fence is a code sample here. */
    fun parse(markdown: String): Node = read(markdown).first

    fun items(markdown: String): List<TaskItem> = read(markdown).second

    /** [markdown] with each box as [isOn] says. Boxes that already match, and all other text, stay as they were typed. */
    fun write(markdown: String, isOn: (TaskItem) -> Boolean): String {
        val result = StringBuilder(markdown)
        for (task in items(markdown).asReversed()) {
            val on = isOn(task)
            if (on == task.checked) continue
            val box = if (task.box.startsWith("[")) (if (on) "[x]" else "[ ]") else if (on) "☑" else "☐"
            result.replace(task.at, task.at + task.box.length, box)
        }
        return result.toString()
    }

    private fun read(markdown: String): Pair<Node, List<TaskItem>> {
        val page = parser.parse(markdown)
        val tasks = mutableListOf<TaskItem>()
        val headings = ArrayDeque<Pair<Int, String>>()
        val used = HashSet<Pair<String, String>>()

        fun task(row: ListItem) {
            val line = row.firstChild as? Paragraph ?: return
            val first = line.firstChild as? Text ?: return
            val typed = box.find(first.literal) ?: return
            val mark = typed.groupValues[1]
            // The box has to be typed as such: an escaped \[ ] is text.
            var at = line.sourceSpans.firstOrNull()?.inputIndex ?: return
            while (at < markdown.length && markdown[at].isWhitespace()) at++
            if (!markdown.startsWith(mark, at)) return
            first.literal = first.literal.removePrefix(typed.value)
            val label = text(line)
            if (label.isBlank()) {
                first.literal = typed.value + first.literal
                return
            }
            val group = (listOf(GROUP) + headings.map { it.second }).joinToString("/")
            val name = SavedCards.slug(label) ?: "item"
            val item = generateSequence(1) { it + 1 }.map { if (it == 1) name else "$name-$it" }.first { used.add(group to it) }
            val task = TaskItem(group, item, checked = mark != "[ ]" && !mark.startsWith("☐"), box = mark, at = at)
            row.prependChild(task)
            tasks += task
        }

        fun visit(node: Node) {
            when (node) {
                is Heading -> {
                    while (headings.isNotEmpty() && headings.last().first >= node.level) headings.removeLast()
                    SavedCards.slug(text(node))?.let { headings.addLast(node.level to it) }
                }
                is FencedCodeBlock -> if (OpenUiText.isOpenUiFence(node.info)) node.info = "text"
                is ListItem -> task(node)
            }
            var child = node.firstChild
            while (child != null) {
                visit(child)
                child = child.next
            }
        }
        visit(page)
        return page to tasks
    }

    private fun text(node: Node): String = buildString {
        var child = node.firstChild
        while (child != null) {
            when (child) {
                is Text -> append(child.literal)
                is Code -> append(child.literal)
                is SoftLineBreak, is HardLineBreak -> append(' ')
                else -> append(text(child))
            }
            child = child.next
        }
    }
}
