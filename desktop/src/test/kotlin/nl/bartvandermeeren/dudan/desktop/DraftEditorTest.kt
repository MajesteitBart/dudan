package nl.bartvandermeeren.dudan.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.util.Locale
import nl.bartvandermeeren.dudan.desktop.platform.HostOs
import nl.bartvandermeeren.dudan.ui.components.*
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class DraftEditorTest {
    @Test fun formattingPreservesTheSelectionAndSupportsRemovingMarks() {
        val value = TextFieldValue("a draft here", TextRange(7, 2))
        val bold = value.formatDraft(DraftFormat.Bold)
        assertEquals("a **draft** here", bold.text)
        assertEquals("draft", bold.text.substring(bold.selection.min, bold.selection.max))
        assertEquals(value.text, bold.formatDraft(DraftFormat.Bold).text)
        val lines = TextFieldValue("one\ntwo\nthree", TextRange(0, 8))
        val list = lines.formatDraft(DraftFormat.Bullet)
        assertEquals("- one\n- two\nthree", list.text)
        assertEquals(lines.text, list.formatDraft(DraftFormat.Bullet).text)
        val code = TextFieldValue("See   one\n  two here", TextRange(4, 15)).formatDraft(DraftFormat.Code)
        assertEquals("See \n```\n  one\n  two\n```\n here", code.text)
        val blank = TextFieldValue("").formatDraft(DraftFormat.Italic).insertDraft("word")
        assertEquals("_word_", blank.text)
        assertEquals("1. item\n2. ", TextFieldValue("1. item", TextRange(7)).lineBreak().text)
        assertEquals("", TextFieldValue("- ", TextRange(2)).lineBreak().text)
    }

    @Test fun styledMarkdownPreservesUnicodeAndCaretOffsets() {
        val draft = "# Intro\r\n\n**Hello 🌐** with _context_\n\n`**literal**`"
        val output = DraftHighlight(emptySet(), Color.Blue).filter(AnnotatedString(draft))
        assertEquals(draft, output.text.text)
        val bold = output.text.spanStyles.filter { it.item.fontWeight == FontWeight.Bold }
        assertTrue(bold.any { draft.substring(it.start, it.end) == "**Hello 🌐**" })
        assertFalse(bold.any { it.end > draft.indexOf("literal") })
        for (i in 0..draft.length) assertEquals(i, output.offsetMapping.originalToTransformed(i))
    }

    @Test fun pasteUsesOnlySelectedRichContentAndFallsBackIfIncomplete() {
        assertEquals("**One** and _two_", pastedMarkdown(
            "before<!--StartFragment--><p><strong>One</strong> and <em>two</em></p><!--EndFragment-->after", "One and two",
        ))
        assertEquals("[site](https://example.org)", pastedMarkdown("<a href='https://example.org'>site</a>", "site"))
        assertNull(pastedMarkdown("<b>part</b>", "part and something else"))
        assertNull(pastedMarkdown("<p>plain</p>", "plain"))
        assertEquals("**Note:** keep this", pastedMarkdown("<p><strong>Note: </strong>keep this</p>", "Note: keep this"))
        assertNull(pastedMarkdown("<b style='font-weight:normal'><p>One</p><p>Two</p></b>", "One\nTwo"))
        assertEquals("One _two_ three", pastedMarkdown("One<em> two </em>three", "One two three"))
    }

    @Test fun theCommandKeyFormatsAndPastesHtmlOnEachSystem() {
        // Never the system's own clipboard, so what arrives came through the prompt bar.
        val html = mapOf(DataFlavor.selectionHtmlFlavor to "<p><strong>One</strong> and <em>two</em></p>", DataFlavor.stringFlavor to "One and two")
        val clipboard = Clipboard("test").apply {
            setContents(object : Transferable {
                override fun getTransferDataFlavors() = html.keys.toTypedArray()
                override fun isDataFlavorSupported(flavor: DataFlavor) = flavor in html
                override fun getTransferData(flavor: DataFlavor) = html.getValue(flavor)
            }, null)
        }
        assertEquals("**One** and _two_", clipboardMarkdown { clipboard })
        for ((os, command, other) in listOf(
            Triple(HostOs.Windows, Key.CtrlLeft, Key.MetaLeft),
            Triple(HostOs.MacOS, Key.MetaLeft, Key.CtrlLeft),
        )) runDesktopComposeUiTest(width = 480, height = 300) {
            var draft by mutableStateOf("One two")
            setContent {
                DudanTheme {
                    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.Bottom) {
                        Composer(
                            text = draft, onTextChange = { draft = it }, placeholder = "Draft",
                            attachments = emptyList(), onRemoveAttachment = {},
                            busy = false, onAddClick = {}, onSend = {}, onStop = {},
                            os = os, clipboard = { clipboard },
                        )
                    }
                }
            }
            fun press(modifier: Key, key: Key) = composer().performKeyInput { withKeyDown(modifier) { pressKey(key) } }
            composer().performClick()
            composer().performTextInputSelection(TextRange(0, 3))
            press(command, Key.B)
            assertEquals("$os", "**One** two", draft)
            press(command, Key.B)
            press(command, Key.I)
            assertEquals("$os", "_One_ two", draft)
            press(command, Key.I)
            press(other, Key.I)
            assertEquals("$os", "One two", draft)
            composer().performTextInputSelection(TextRange(3, 7))
            press(command, Key.V)
            assertEquals("$os", "One**One** and _two_", draft)
        }
    }

    @Test fun longFormattedFollowUpCanBePreviewedEditedAndQueuedOnce() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            runDesktopComposeUiTest(width = 480, height = 530) {
                var draft by mutableStateOf("")
                val sent = mutableListOf<String>()
                setContent {
                    DudanTheme {
                        Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.Bottom) {
                            Composer(
                                text = draft, onTextChange = { draft = it }, placeholder = "Draft",
                                attachments = emptyList(), onRemoveAttachment = {},
                                busy = true, queueEnabled = true, onAddClick = {},
                                onSend = { sent.add(draft); draft = "" }, onStop = {},
                            )
                        }
                    }
                }
                composer().performTextInput("Agenda")
                composer().performTextInputSelection(TextRange(0, 6))
                assertEquals(TextRange(0, 6), composer().fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.TextSelectionRange])
                onNodeWithContentDescription("Formatting").performClick()
                assertEquals(TextRange(0, 6), composer().fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.TextSelectionRange])
                onNodeWithContentDescription("Bold").performClick()
                assertEquals("**Agenda**", draft)
                composer().performTextInputSelection(TextRange(draft.length))
                composer().performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.Enter) } }
                assertEquals("**Agenda**\n", draft)
                val lines = (1..80).joinToString("\n") { "- Item $it" }
                composer().performTextInput(lines)
                val expected = "**Agenda**\n$lines"
                assertEquals(expected, draft)
                onNodeWithContentDescription("Expand editor").performClick()
                composer().assertHeightIsAtLeast(230.dp)
                shot("draft-expanded")
                val preview = onNodeWithContentDescription("Preview message")
                val button = preview.fetchSemanticsNode().boundsInRoot.center
                preview.performClick()
                onNodeWithText("Agenda").assertIsDisplayed()
                shot("draft-preview")
                val edit = onNodeWithContentDescription("Edit message")
                assertTrue(edit.fetchSemanticsNode().boundsInRoot.contains(button))
                edit.performClick()
                assertEquals(expected, draft)
                composer().assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                assertEquals(listOf(expected), sent)
                assertEquals("", draft)
            }
        } finally { Locale.setDefault(original) }
    }
}
