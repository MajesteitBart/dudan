package nl.bartvandermeeren.dudan

import nl.bartvandermeeren.dudan.openui.LineKind
import nl.bartvandermeeren.dudan.openui.Mark
import nl.bartvandermeeren.dudan.openui.MarkSpan
import nl.bartvandermeeren.dudan.openui.RichDocument
import nl.bartvandermeeren.dudan.openui.RichLine
import nl.bartvandermeeren.dudan.openui.RichText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RichTextTest {
    private fun rich(markdown: String) = RichDocument.read(markdown).single().rich!!

    private fun type(from: RichText, at: Int, added: String, typing: Set<Mark>? = null) =
        from.edit(from.text.substring(0, at) + added + from.text.substring(at), at, typing).first

    @Test fun pastingWindowsAndMacLineBreaksKeepsTheCaretBeforeTheSuffix() {
        val (pasted, caret) = rich("ab").edit("a1\r\n2\r3b", 1)
        assertEquals("a1\n2\n3b", pasted.text)
        assertEquals(6, caret)
        assertEquals("a12\n\n3b", pasted.edit("a12\n3b", 2).first.toMarkdown())
    }

    @Test fun formattedTextReadsBackAsItWasWritten() {
        for (markdown in listOf(
            "# Plan\n\nFirst **bold and *both* here**, then `code_x` and ~~gone~~.",
            "- one\n- two\n  - deeper\n  - more\n- three",
            "3. three\n4. four\n   - under four",
            "- [ ] Dog food\n- [x] Eggs, *free range*",
            "> Quoted.\n>\n> Twice.",
            "A [link](https://example.com/a_b) and https://example.com alone.",
            "Line one  \nline two",
            "Costs 5 * 3 = 15 and snake_case stays.",
        )) assertEquals(markdown, rich(markdown).toMarkdown())
    }

    @Test fun wordsThatLookLikeMarkdownStayWords() {
        for (line in listOf("# not a heading", "- not an item", "1. not a number", "> not a quote", "a *b* c", "__init__", "[x](y)", "`tick", "a\\b", "<b>bold</b>",
            "[ ] no box", "---", "***", "&amp; and AT&T", "~~no~~", "===", "+ plus", "![alt](img)")) {
            val text = RichText(line, listOf(RichLine()))
            assertEquals(line, text, rich(text.toMarkdown()))
            val item = RichText(line, listOf(RichLine(LineKind.Bullet)))
            assertEquals(line, item, rich(item.toMarkdown()))
        }
    }

    @Test fun anyMixOfMarksComesBack() {
        val text = "one two three four"
        val ends = listOf(0, 3, 4, 7, 8, 13, 18)
        for (a in ends) for (b in ends) for (c in ends) for (d in ends) if (a < b && c < d) {
            val both = RichText(text, listOf(RichLine())).toggle(Mark.Bold, a, b).toggle(Mark.Italic, c, d)
            val back = rich(both.toMarkdown())
            assertEquals(text, back.text)
            for (mark in listOf(Mark.Bold, Mark.Italic)) for (i in text.indices) if (text[i] != ' ') {
                fun RichText.has() = marks.any { it.mark == mark && i >= it.start && i < it.end }
                assertEquals("$mark at $i in ${both.toMarkdown()}", both.has(), back.has())
            }
        }
    }

    @Test fun typingKeepsFormattingWhereItBelongs() {
        val bold = rich("Buy **milk** today")
        assertEquals("Buy **milks** today", type(bold, 8, "s").toMarkdown())
        assertEquals("Buy two **milk** today", type(bold, 4, "two ").toMarkdown())
        assertEquals("Buy **milk**, today", type(bold, 8, ",", typing = emptySet()).toMarkdown())
        assertEquals("Buy **milk** *now* today", type(bold, 9, "now ", typing = setOf(Mark.Italic)).toMarkdown())
        assertEquals("Buy today", bold.edit("Buy today", 9).first.toMarkdown())
    }

    @Test fun returnAndBackspaceWorkAsInAnyEditor() {
        var list = rich("- [x] Eggs")
        list = type(list, 4, "\n")
        assertEquals(RichLine(LineKind.Task), list.lines[1])
        list = type(list, 5, "Milk")
        assertEquals("- [x] Eggs\n- [ ] Milk", list.toMarkdown())
        // With more text below it, the new item is still under the one the cursor was in.
        val above = rich("1. Museum\n2. Train\n\n## Bring")
        assertEquals("1. Museum\n2. Train\n3. Ice\n\n## Bring", type(type(above, 12, "\n"), 13, "Ice").toMarkdown())
        assertEquals("1. Museum\n2. Bus\n3. Train\n\n## Bring", type(type(above, 6, "\n"), 7, "Bus").toMarkdown())
        assertEquals("aab", RichText("ab", listOf(RichLine())).edit("aab", 0).first.text)
        // Return on an empty item ends the list, with nothing added.
        val open = type(list, 9, "\n")
        val (ended, caret) = open.edit(open.text + "\n", 10)
        assertEquals(LineKind.Text, ended.lines[2].kind)
        assertEquals(10, caret)
        // Backspace at the start of an item takes the bullet first, and joins the lines after that.
        val (plain, at) = list.edit("EggsMilk", 5)
        assertEquals("Eggs\nMilk", plain.text)
        assertEquals(LineKind.Text, plain.lines[1].kind)
        assertEquals(5, at)
        assertEquals("- [x] EggsMilk", plain.edit("EggsMilk", 5).first.toMarkdown())
        assertEquals("# Title\n\nText", type(type(rich("# Title"), 5, "\n"), 6, "Text").toMarkdown())
        val (bullet, start) = RichText("-", listOf(RichLine())).edit("- ", 1)
        assertEquals("" to LineKind.Bullet, bullet.text to bullet.lines[0].kind)
        assertEquals(0, start)
    }

    @Test fun buttonsSwitchLinesAndMarks() {
        val text = rich("One\n\nTwo\n\nThree")
        val numbers = text.setLines(RichLine(LineKind.Number), 0, 5)
        assertEquals("1. One\n2. Two\n\nThree", numbers.toMarkdown())
        assertEquals(text, numbers.setLines(RichLine(LineKind.Number), 0, 5))
        assertEquals("- One\n- Two\n\nThree", numbers.setLines(RichLine(LineKind.Bullet), 0, 5).toMarkdown())
        assertEquals(setOf(Mark.Bold), text.toggle(Mark.Bold, 0, 7).marksIn(0, 3))
        assertEquals(text, text.toggle(Mark.Bold, 0, 7).toggle(Mark.Bold, 0, 7))
        assertEquals(listOf(MarkSpan(0, 3, Mark.Bold)), text.toggle(Mark.Bold, 0, 3).marks)
    }

    @Test fun whatCannotBeEditedStaysCharacterForCharacter() {
        val markdown = "# Trip\n\nBring   this:\n\n| Item | Who |\n|:--|--:|\n| Tent | Alex |\n\n```sh\n# run\n```\n\n* star list\n* two\n\n![map](https://x.y/z.png)\n\nBye.\n"
        val parts = RichDocument.read(markdown)
        assertEquals(markdown, parts.joinToString("") { it.markdown })
        assertEquals(listOf(true, false, false, true, false, true), parts.map { it.rich != null })
        assertEquals(markdown, RichDocument.write(parts, parts.map { it.rich }))
        val changed = parts.map { it.rich }.toMutableList()
        changed[3] = changed[3]!!.let { type(it, it.text.length, "\nthree") }
        val out = RichDocument.write(parts, changed)
        assertEquals(markdown.replace("* star list\n* two", "- star list\n- two\n- three"), out)
        assertNull(RichDocument.read("<div>raw</div>").single().rich)
        assertTrue(RichDocument.read("").single().rich!!.text.isEmpty())
    }
}
