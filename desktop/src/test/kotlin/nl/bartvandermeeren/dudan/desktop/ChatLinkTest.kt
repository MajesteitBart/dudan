package nl.bartvandermeeren.dudan.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.util.Locale
import nl.bartvandermeeren.dudan.ui.chat.LocalCite
import nl.bartvandermeeren.dudan.ui.chat.QuoteSelection
import nl.bartvandermeeren.dudan.ui.components.Markdown
import nl.bartvandermeeren.dudan.ui.openui.externalUri
import nl.bartvandermeeren.dudan.ui.theme.DudanTheme
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class ChatLinkTest {
    private val note = "obsidian://open?vault=Example%20Vault&file=Meetings%2F2026%2F2026-12%2F2026-12-18%2009.00%20-%20Demo%2FMeeting"

    @Test
    fun onlyVaultRelativeNoteOpensPassThrough() {
        for (url in listOf(note, "obsidian://open?file=Demo.md&vault=Notes", "https://example.org/a%20b?q=x&v=y")) {
            assertEquals(url, externalUri(url)?.toString())
        }
        for (url in listOf(
            "file:///C:/test", "javascript:alert(1)", "dudan://threads/test",
            "obsidian://new?vault=A&file=B", "obsidian://advanced-uri?vault=A&commandid=x",
            "obsidian://user@open?vault=A&file=B", "obsidian://open/path?vault=A&file=B",
            "obsidian://open?path=C%3A%5Ctest", "$note&command=x", "$note&file=X", "$note#fragment",
            "obsidian://open?vault=A&file=", "obsidian://open?vault=A&file=%2Ftmp",
            "obsidian://open?vault=A&file=..%2FB", "obsidian://open?vault=A&file=%252e%252e%252fB",
            "obsidian://open?vault=A&file=demo.exe", "obsidian://open?vault=A&file=C%3A%5CB", "$note%00", "$note%26command=x", "$note%",
        )) assertNull(url, externalUri(url))
    }

    @Test
    fun clickAndMenuUseTheDestinationUnderThePointer() = runDesktopComposeUiTest {
        val locale = Locale.getDefault()
        val opened = mutableListOf<String>()
        var cited = ""
        val handler = object : UriHandler {
            override fun openUri(uri: String) { opened.add(uri) }
        }
        val clipboard = java.awt.datatransfer.Clipboard("chat-link-test")
        val markdown = "[Open a note]($note) and [the website](https://example.org)\n\n[Blocked](obsidian://new?file=x)\n\nPlain text"
        try {
            Locale.setDefault(Locale.US)
            setContent {
                val local = object : Clipboard by LocalClipboard.current {
                    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                        clipboard.setContents(clipEntry!!.nativeClipEntry as Transferable, null)
                    }
                }
                CompositionLocalProvider(
                    LocalClipboard provides local,
                    LocalUriHandler provides handler,
                    LocalCite provides { cited = it.excerpt },
                ) {
                    DudanTheme { QuoteSelection("reply", markdown) { Markdown(markdown) } }
                }
            }
            val line = onNodeWithText("Open a note and the website")
            line.performMouseInput { click(Offset(10f, centerY)) }
            assertEquals(listOf(note), opened)
            line.performMouseInput { rightClick(Offset(10f, centerY)) }
            onNodeWithText("Copy link address").performMouseInput { click() }
            waitForIdle()
            assertEquals(note, clipboard.getData(DataFlavor.stringFlavor))
            line.performMouseInput { rightClick(Offset(width - 2f, centerY)) }
            onNodeWithText("Open link").performMouseInput { click() }
            assertEquals(listOf(note, "https://example.org"), opened)
            onNodeWithText("Blocked").performMouseInput { rightClick() }
            onNodeWithText("Open link").assertDoesNotExist()
            onNodeWithText("Copy link address").performMouseInput { click() }
            onNodeWithText("Plain text").performMouseInput {
                click(center) // Return focus to the message after the popup.
                advanceEventTime(600)
                moveTo(Offset(1f, centerY))
                press()
                moveTo(Offset(width - 1f, centerY), delayMillis = 200)
                release()
            }
            onNodeWithText("Plain text").performMouseInput {
                rightClick(center)
            }
            onNodeWithText("Copy link address").assertDoesNotExist()
            onNodeWithText("Copy").assertExists()
            onNodeWithText("Cite").performMouseInput { click() }
            assertEquals("Plain text", cited)
            assertEquals(2, opened.size)
        } finally {
            Locale.setDefault(locale)
        }
    }
}
