package nl.bartvandermeeren.dudan.ui.chat

import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.ContextMenuState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.text.LocalTextContextMenu
import androidx.compose.foundation.text.TextContextMenu
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuComponent
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuData
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuDropdownProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import java.awt.datatransfer.DataFlavor
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.voice.SpeechText
import org.jetbrains.compose.resources.stringResource

internal val LocalCite = compositionLocalOf<((DraftQuote) -> Unit)?> { null }

internal object CiteKey

/** Keep Copy and Cite side by side at the top of the right-click selection menu. */
internal fun TextContextMenuData.copyThenCite(): TextContextMenuData {
    val copy = components.firstOrNull { it.key == TextContextMenuKeys.CopyKey } ?: return this
    val cite = components.firstOrNull { it.key === CiteKey } ?: return this
    return TextContextMenuData(buildList {
        add(copy)
        add(cite)
        components.filterTo(this) { it !== copy && it !== cite }
    })
}

private class QuoteDropdownProvider(private val platform: TextContextMenuProvider) : TextContextMenuProvider {
    override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
        platform.showTextContextMenu(object : TextContextMenuDataProvider by dataProvider {
            override fun data() = dataProvider.data().copyThenCite()
        })
    }
}

@Composable
private fun QuoteDropdownHost(content: @Composable () -> Unit) {
    val existing = LocalTextContextMenuDropdownProvider.current
    if (existing != null) {
        val wrapped = remember(existing) { QuoteDropdownProvider(existing) }
        CompositionLocalProvider(LocalTextContextMenuDropdownProvider provides wrapped, content = content)
    } else {
        content()
    }
}

internal class QuoteSelectionMenu {
    private var copy: TextContextMenuComponent? = null
    private var receiver: ((String) -> Unit)? = null

    fun keep(component: TextContextMenuComponent): Boolean {
        if (component.key == TextContextMenuKeys.CopyKey) {
            copy = component
        }
        return true
    }

    @Suppress("UNCHECKED_CAST")
    fun cite(session: TextContextMenuSession, receive: (String) -> Unit) {
        val action = copy ?: return
        receiver = receive
        try {
            val onClick = action.javaClass.getMethod("getOnClick").invoke(action) as? (TextContextMenuSession) -> Unit
            if (onClick == null) receiver = null else onClick.invoke(session)
        } catch (_: Exception) {
            receiver = null
        }
    }

    fun takeReceiver(): ((String) -> Unit)? = receiver.also { receiver = null }
}

@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun QuoteSelection(messageId: String, text: String, markdown: Boolean = true, content: @Composable () -> Unit) {
    val cite = LocalCite.current
    if (cite == null) {
        SelectionContainer(content = content)
        return
    }
    val citeLabel = stringResource(Res.string.cite)
    val copyLabel = stringResource(Res.string.action_copy)
    val selectAllLabel = stringResource(Res.string.desktop_select_all)
    val system = LocalClipboard.current
    val menu = remember(messageId) { QuoteSelectionMenu() }
    val clipboard = remember(system, menu) {
        object : Clipboard by system {
            override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                val receive = menu.takeReceiver() ?: return system.setClipEntry(clipEntry)
                val transferable = clipEntry?.nativeClipEntry as? java.awt.datatransfer.Transferable
                val copied = runCatching {
                    transferable?.takeIf { it.isDataFlavorSupported(DataFlavor.stringFlavor) }
                        ?.getTransferData(DataFlavor.stringFlavor) as? String
                }.getOrNull()
                copied?.takeIf { it.isNotBlank() }?.let(receive)
            }
        }
    }
    // Supports both legacy LocalTextContextMenu (Compose Desktop default) and Compose 1.10 dropdown provider.
    val legacyMenu = remember(messageId, text, markdown, cite, citeLabel, copyLabel) {
        object : TextContextMenu {
            @Composable
            override fun Area(
                textManager: TextContextMenu.TextManager,
                state: ContextMenuState,
                content: @Composable () -> Unit,
            ) {
                ContextMenuArea(
                    items = {
                        buildList {
                            textManager.copy?.let { copy ->
                                add(ContextMenuItem(copyLabel, copy))
                            }
                            val selected = textManager.selectedText.text
                            if (selected.isNotBlank()) {
                                add(ContextMenuItem(citeLabel) {
                                    val visible = if (markdown) SpeechText.fromMarkdown(text) else text
                                    cite(DraftQuote.from(messageId, selected, visible))
                                })
                            }
                            textManager.selectAll?.let { selectAll ->
                                add(ContextMenuItem(selectAllLabel, selectAll))
                            }
                        }
                    },
                    state = state,
                    content = content,
                )
            }
        }
    }

    CompositionLocalProvider(
        LocalClipboard provides clipboard,
        LocalTextContextMenu provides legacyMenu,
    ) {
        QuoteDropdownHost {
            SelectionContainer(
                Modifier.filterTextContextMenuComponents(menu::keep).appendTextContextMenuComponents {
                    item(key = CiteKey, label = citeLabel) {
                        menu.cite(this) { excerpt ->
                            val visible = if (markdown) SpeechText.fromMarkdown(text) else text
                            cite(DraftQuote.from(messageId, excerpt, visible))
                        }
                    }
                },
                content = content,
            )
        }
    }
}
