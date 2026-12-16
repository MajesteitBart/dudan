package nl.bartvandermeeren.dudan.data

import java.io.File
import nl.bartvandermeeren.dudan.openui.OpenUiText
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.node.Node
import org.commonmark.node.Text
import org.commonmark.parser.Parser
import org.commonmark.renderer.text.TextContentRenderer

/** An inert document for the chat renderer. Parse once on the verified-file worker thread. */
class AttachmentMarkdown private constructor(val document: Node, val visible: String) {
    companion object {
        const val MAX_BYTES = 128L * 1024
        private val parser = Parser.builder()
            .extensions(listOf(TablesExtension.create(), StrikethroughExtension.create()))
            .build()

        fun read(verified: File): AttachmentMarkdown? {
            if (verified.length() > MAX_BYTES) return null
            val text = try {
                verified.readBytes().decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
            } catch (_: java.nio.charset.CharacterCodingException) {
                return null
            }
            if ('\u0000' in text || text.lineSequence().any { it.length > 8192 || it.count { c -> c == '|' } > 64 } ||
                text.lineSequence().count() > 2000) return null
            val document = parser.parse(text)
            // Bound recursive layout and eager composition, including table cells.
            var remaining = 4000
            fun prepare(parent: Node, depth: Int): Boolean {
                if (depth > 16) return false
                var child = parent.firstChild
                while (child != null) {
                    val node = child
                    child = node.next
                    if (--remaining < 0 || !prepare(node, depth + 1)) return false
                    when (node) {
                        // HtmlInline renders literally, so even bare dudan:// references stay inert.
                        is Text -> {
                            node.insertBefore(HtmlInline().apply { literal = node.literal })
                            node.unlink()
                        }
                        is Link, is Image -> {
                            while (node.firstChild != null) node.insertBefore(node.firstChild)
                            node.unlink()
                        }
                        is FencedCodeBlock -> if (OpenUiText.isOpenUiFence(node.info)) node.info = "text"
                    }
                }
                return true
            }
            if (!prepare(document, 0)) return null
            return AttachmentMarkdown(document, TextContentRenderer.builder().build().render(document))
        }
    }
}
