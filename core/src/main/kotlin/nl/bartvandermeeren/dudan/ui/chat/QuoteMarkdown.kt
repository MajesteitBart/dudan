package nl.bartvandermeeren.dudan.ui.chat

import org.commonmark.ext.gfm.tables.TableBody
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableHead
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.node.Block
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak

/** Flatten a freshly parsed quote into one text layout so ellipsis applies to the whole preview.
 * Reuse the chat renderer's inline styles without creating interactive code blocks or forms. */
fun quoteInlines(document: Node): Paragraph {
    val result = Paragraph()
    fun append(node: Node) {
        when (node) {
            is Heading -> result.appendChild(StrongEmphasis().apply {
                while (node.firstChild != null) appendChild(node.firstChild)
            })
            is FencedCodeBlock -> result.appendChild(Code(node.literal.trimEnd('\n')))
            is IndentedCodeBlock -> result.appendChild(Code(node.literal.trimEnd('\n')))
            is HtmlBlock -> result.appendChild(Text(node.literal.trimEnd()))
            is ThematicBreak -> result.appendChild(Text("───"))
            is Block, is TableRow, is TableCell, is TableHead, is TableBody -> {
                var number = (node as? OrderedList)?.markerStartNumber ?: 1
                var child = node.firstChild
                while (child != null) {
                    val next = child.next
                    if (child is ListItem) result.appendChild(Text(if (node is BulletList) "• " else "${number++}. "))
                    append(child)
                    if (next != null) when (child) {
                        is TableCell -> result.appendChild(Text("  ·  "))
                        is Block, is TableRow, is TableHead -> result.appendChild(HardLineBreak())
                    }
                    child = next
                }
            }
            else -> result.appendChild(node)
        }
    }
    append(document)
    return result
}

/** Older Cite messages stored the quote and reply in one string. Only split Dudan's labelled form. */
data class LegacyCitation(val excerpt: String, val reply: String) {
    companion object {
        fun parse(text: String): LegacyCitation? {
            if (!text.startsWith("> ")) return null
            val split = text.indexOf("\n\n")
            if (split < 0) return null
            val lines = text.substring(0, split).lines()
            if (lines.any { !it.startsWith("> ") }) return null
            val rest = text.substring(split + 2)
            val reply = when {
                rest.startsWith("Reply: ") -> rest.removePrefix("Reply: ")
                rest.startsWith("Antwoord: ") -> rest.removePrefix("Antwoord: ")
                rest.startsWith("Comment: ") || rest.startsWith("Opmerking: ") -> rest
                else -> return null
            }
            val excerpt = lines.joinToString("\n") { it.drop(2) }
            if (excerpt.isBlank() || reply.isBlank()) return null
            return LegacyCitation(excerpt, reply)
        }
    }
}
