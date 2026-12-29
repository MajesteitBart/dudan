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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalUriHandler
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import kotlinx.coroutines.launch
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.components.LinkTarget
import nl.bartvandermeeren.dudan.ui.components.LocalLinkTarget
import nl.bartvandermeeren.dudan.ui.components.ThreadLinks
import nl.bartvandermeeren.dudan.ui.openui.externalUri
import nl.bartvandermeeren.dudan.voice.SpeechText
import org.jetbrains.compose.resources.stringResource

internal val LocalCite = compositionLocalOf<((DraftQuote) -> Unit)?> { null }

internal object CiteKey
internal object NewChatKey

/** Keep Copy and Cite side by side at the top of the right-click selection menu. */
internal fun TextContextMenuData.copyThenCite(): TextContextMenuData {
    val copy = components.firstOrNull { it.key == TextContextMenuKeys.CopyKey } ?: return this
    val cite = components.firstOrNull { it.key === CiteKey } ?: return this
    return TextContextMenuData(buildList {
        add(copy)
        add(cite)
        val newChat = components.firstOrNull { it.key === NewChatKey }
        if (newChat != null) add(newChat)
        components.filterTo(this) { it !== copy && it !== cite && it !== newChat }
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
internal fun QuoteSelection(messageId: String, text: String, markdown: Boolean = true, sourceRow: Boolean = true, content: @Composable () -> Unit) {
    val cite = LocalCite.current
    val actions = LocalMessageReplies.current.takeIf { sourceRow }
    val citeLabel = stringResource(if (actions == null) Res.string.cite else Res.string.message_reply_action)
    val newLabel = stringResource(Res.string.new_chat)
    fun select(excerpt: String, newChat: Boolean) {
        val visible = if (markdown) SpeechText.fromMarkdown(text) else text
        if (actions == null) cite?.invoke(DraftQuote.from(messageId, excerpt, visible))
        else actions.select(excerpt, visible, newChat)
    }
    val target = remember(messageId) { LinkTarget() }
    val handler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val openLabel = stringResource(Res.string.desktop_open_link)
    val addressLabel = stringResource(Res.string.desktop_copy_link)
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
    val linkItems = remember(target, handler, system, openLabel, addressLabel) {
        {
            buildList {
                target.url?.let { url ->
                    if (ThreadLinks.target(url) != null || externalUri(url) != null) {
                        add(ContextMenuItem(openLabel) { handler.openUri(url) })
                    }
                    add(ContextMenuItem(addressLabel) {
                        scope.launch {
                            try {
                                system.setClipEntry(ClipEntry(StringSelection(url)))
                            } catch (_: IllegalStateException) {
                                // Another Windows app may have the clipboard open.
                            }
                        }
                    })
                }
            }
        }
    }
    // Supports both legacy LocalTextContextMenu (Compose Desktop default) and Compose 1.10 dropdown provider.
    val legacyMenu = remember(messageId, text, markdown, cite, citeLabel, actions, newLabel, copyLabel, selectAllLabel, linkItems) {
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
                            val selected = textManager.selectedText.text
                            if (target.url == null || selected.isNotEmpty()) textManager.copy?.let { copy ->
                                add(ContextMenuItem(copyLabel, copy))
                            }
                            if (cite != null && selected.isNotBlank()) {
                                add(ContextMenuItem(citeLabel) { select(selected, false) })
                                if (actions != null) add(ContextMenuItem(newLabel) { select(selected, true) })
                            } else if (actions != null && target.url == null && selected.isEmpty()) {
                                add(ContextMenuItem(citeLabel) { actions.whole(false) })
                                add(ContextMenuItem(newLabel) { actions.whole(true) })
                            }
                            addAll(linkItems())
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
        LocalLinkTarget provides target,
        LocalClipboard provides clipboard,
        LocalTextContextMenu provides legacyMenu,
    ) {
        QuoteDropdownHost {
            SelectionContainer(
                // Clear first, then let the text under this press supply the destination before the menu opens.
                Modifier.onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) {
                    if (it.buttons.isSecondaryPressed) target.url = null
                }.filterTextContextMenuComponents(menu::keep).appendTextContextMenuComponents {
                    linkItems().forEach { action ->
                        item(key = action.label, label = action.label) {
                            close()
                            action.onClick()
                        }
                    }
                    if (cite != null) item(key = CiteKey, label = citeLabel) {
                        menu.cite(this) { select(it, false) }
                    }
                    if (actions != null) item(key = NewChatKey, label = newLabel) {
                        menu.cite(this) { select(it, true) }
                    }
                },
                content = content,
            )
        }
    }
}
