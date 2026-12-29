package nl.bartvandermeeren.dudan.ui.chat

import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuComponent
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuData
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.voice.SpeechText

internal val LocalCite = compositionLocalOf<((DraftQuote) -> Unit)?> { null }

internal object CiteKey
internal object NewChatKey

// Android assigns action order from this list, including every installed PROCESS_TEXT handler.
// Move the original actions together so their callbacks, icons and other entries stay intact.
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

private class QuoteToolbar(private val platform: TextContextMenuProvider) : TextContextMenuProvider {
    override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
        platform.showTextContextMenu(object : TextContextMenuDataProvider by dataProvider {
            override fun data() = dataProvider.data().copyThenCite()
        })
    }
}

// Compose creates the platform provider inside SelectionContainer unless we supply one.
// Install that same native toolbar one level up so we can order the final menu on every refresh.
@Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER") // Foundation 1.10 exposes the local but keeps its Android factory internal.
@Composable
private fun QuoteToolbarHost(content: @Composable () -> Unit) {
    androidx.compose.foundation.text.contextmenu.internal.ProvidePlatformTextContextMenuToolbar(Modifier) {
        val platform = checkNotNull(LocalTextContextMenuToolbarProvider.current)
        val toolbar = remember(platform) { QuoteToolbar(platform) }
        CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides toolbar, content = content)
    }
}

// Compose owns the selection across rendered Markdown nodes. Reuse its Copy action to get
// exactly the visible characters, redirecting just that write to a message-local receiver.
internal class QuoteSelectionMenu {
    private var copy: TextContextMenuItem? = null
    private var receiver: ((String) -> Unit)? = null

    fun keep(component: TextContextMenuComponent): Boolean {
        if (component is TextContextMenuItem && component.key == TextContextMenuKeys.CopyKey) {
            copy = component
        }
        return true
    }

    fun cite(session: TextContextMenuSession, receive: (String) -> Unit) {
        val action = copy ?: return
        receiver = receive
        action.onClick(session)
    }

    fun takeReceiver(): ((String) -> Unit)? = receiver.also { receiver = null }
}

@Composable
internal fun QuoteSelection(messageId: String, text: String, markdown: Boolean = true, sourceRow: Boolean = true, content: @Composable () -> Unit) {
    val cite = LocalCite.current
    val actions = LocalMessageReplies.current.takeIf { sourceRow }
    val citeLabel = stringResource(if (actions == null) R.string.cite else R.string.message_reply_action)
    val newLabel = stringResource(R.string.new_chat)
    fun select(excerpt: String, newChat: Boolean) {
        val visible = if (markdown) SpeechText.fromMarkdown(text) else text
        if (actions == null) cite?.invoke(DraftQuote.from(messageId, excerpt, visible))
        else actions.select(excerpt, visible, newChat)
    }
    if (cite == null) {
        SelectionContainer(content = content)
        return
    }
    val system = LocalClipboard.current
    val menu = remember(messageId) { QuoteSelectionMenu() }
    val clipboard = remember(system, menu) {
        object : Clipboard by system {
            override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                val receive = menu.takeReceiver() ?: return system.setClipEntry(clipEntry)
                clipEntry?.clipData?.getItemAt(0)?.text?.toString()?.takeIf { it.isNotBlank() }?.let(receive)
            }
        }
    }
    CompositionLocalProvider(LocalClipboard provides clipboard) {
        QuoteToolbarHost {
            SelectionContainer(
                Modifier.filterTextContextMenuComponents(menu::keep).appendTextContextMenuComponents {
                    item(key = CiteKey, label = citeLabel) {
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
