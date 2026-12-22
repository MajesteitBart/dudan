package nl.bartvandermeeren.dudan.ui.components

import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import javax.swing.text.MutableAttributeSet
import javax.swing.text.html.HTML
import javax.swing.text.html.HTMLEditorKit
import javax.swing.text.html.parser.ParserDelegator
import nl.bartvandermeeren.dudan.desktop.DesktopFiles

/** Use the selection, never the surrounding page. Leave non-HTML pastes to the text field. */
internal fun clipboardMarkdown(from: () -> Clipboard = DesktopFiles.systemClipboard): String? = runCatching {
    val clipboard = from()
    val html = listOf(DataFlavor.selectionHtmlFlavor, DataFlavor.fragmentHtmlFlavor)
        .firstOrNull(clipboard::isDataFlavorAvailable) ?: return null
    val source = clipboard.getData(html) as? String ?: return null
    val plain = clipboard.getData(DataFlavor.stringFlavor) as? String ?: return null
    pastedMarkdown(source, plain)
}.getOrNull()

private val whitespace = Regex("""[\s\u00a0]+""")

/** If HTML parsing lost content (tables, unusual editors), keep the system's plain text. */
internal fun pastedMarkdown(html: String, plain: String): String? {
    val selected = html.substringAfter("<!--StartFragment-->").substringBefore("<!--EndFragment-->")
    val result = StringBuilder()
    val visible = StringBuilder()
    val endMarkers = mutableListOf<Pair<Int, String>>()
    var body = false
    var rich = false
    var pre = false
    fun newline() {
        if (result.isNotEmpty() && result.last() != '\n') result.append('\n')
    }
    ParserDelegator().parse(selected.reader(), object : HTMLEditorKit.ParserCallback() {
        override fun handleStartTag(tag: HTML.Tag, attributes: MutableAttributeSet, pos: Int) {
            if (tag == HTML.Tag.BODY) body = true
            if (!body) return
            val href = attributes.getAttribute(HTML.Attribute.HREF)?.toString()
            if (tag.isBlock || tag == HTML.Tag.LI) newline()
            val mark = when (tag) {
                HTML.Tag.B, HTML.Tag.STRONG -> "**"
                HTML.Tag.EM, HTML.Tag.I -> "_"
                HTML.Tag.STRIKE, HTML.Tag.S -> "~~"
                HTML.Tag.CODE -> if (pre) "" else "`"
                HTML.Tag.PRE -> { pre = true; "```\n" }
                HTML.Tag.A -> if (href.isNullOrBlank()) "" else "["
                HTML.Tag.LI -> "- "
                HTML.Tag.BLOCKQUOTE -> "> "
                HTML.Tag.H1, HTML.Tag.H2, HTML.Tag.H3 -> "## "
                else -> ""
            }
            if (mark.isNotEmpty() && (tag.isBlock || tag == HTML.Tag.LI || mark == "[")) rich = true
            result.append(mark)
            endMarkers.add(result.length to when {
                mark == "[" -> "]($href)"
                tag == HTML.Tag.PRE -> "\n```"
                tag.isBlock || tag == HTML.Tag.LI -> ""
                else -> mark
            })
        }

        override fun handleEndTag(tag: HTML.Tag, pos: Int) {
            if (!body) return
            if (tag == HTML.Tag.PRE) pre = false
            if (endMarkers.isNotEmpty()) {
                val (start, end) = endMarkers.removeAt(endMarkers.lastIndex)
                if (end.isEmpty() || tag == HTML.Tag.A || tag == HTML.Tag.PRE) {
                    result.append(end)
                } else {
                    // Inline emphasis must touch its text. Ignore empty marks and wrappers
                    // around entire paragraphs, such as the outer <b> in Google Docs.
                    val raw = result.substring(start)
                    val inner = raw.trim()
                    result.setLength(start - end.length)
                    if (inner.isEmpty() || '\n' in raw) {
                        result.append(raw)
                    } else {
                        rich = true
                        val left = raw.indexOf(inner)
                        result.append(raw, 0, left).append(end).append(inner).append(end)
                            .append(raw, left + inner.length, raw.length)
                    }
                }
            }
            if (tag.isBlock || tag == HTML.Tag.LI) newline()
            if (tag == HTML.Tag.BODY) body = false
        }

        override fun handleSimpleTag(tag: HTML.Tag, attrs: MutableAttributeSet, pos: Int) {
            if (body && tag == HTML.Tag.BR) result.append('\n')
        }

        override fun handleText(data: CharArray, pos: Int) {
            if (!body) return
            visible.append(data)
            result.append(data)
        }
    }, true)
    if (!rich || visible.isBlank() || visible.replace(whitespace, "") != plain.replace(whitespace, "")) return null
    return result.toString().trimEnd('\n')
}
