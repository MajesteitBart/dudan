package nl.bartvandermeeren.dudan.ui.openui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.openui.OpenUiEvaluator
import nl.bartvandermeeren.dudan.openui.OpenUiParser
import nl.bartvandermeeren.dudan.openui.OpenUiText
import nl.bartvandermeeren.dudan.openui.SavedCard
import nl.bartvandermeeren.dudan.openui.SavedCards
import nl.bartvandermeeren.dudan.openui.UiNode
import nl.bartvandermeeren.dudan.openui.unbind
import nl.bartvandermeeren.dudan.ui.components.Markdown
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.components.copyToClipboard
import nl.bartvandermeeren.dudan.ui.components.pane
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource

/** What saved cards and documents ask of the chat they are in. */
class SavedCardsHost(
    val cards: Map<String, SavedCard>,
    /** Keeps the picks in one group of a card on this device. It never sends a message. */
    val save: (cardId: String, group: String, picks: Map<String, Boolean>) -> Unit,
    /** Opens a document, or goes to where a card stands in the chat. */
    val show: (SavedCard) -> Unit,
)

val LocalSavedCards = compositionLocalOf<SavedCardsHost?> { null }

/** The answer a block belongs to. A card stays in the first answer that had it. */
internal val LocalCardMessage = compositionLocalOf<String?> { null }

/**
 * A SavedCard or Document. The answer it first came in shows its latest version; a later answer that
 * updates it only says so. Outside a chat it is an ordinary card, or the document's text.
 */
@Composable
internal fun SavedNodeView(n: UiNode, modifier: Modifier) {
    val host = LocalSavedCards.current
    val scope = LocalOpenUiScope.current
    val message = LocalCardMessage.current
    val document = n.type == SavedCards.DOCUMENT
    val card = SavedCards.idOf(n)?.let { host?.cards?.get(it) }?.takeIf { it.isDocument == document }
    when {
        host == null || scope == null || message == null || card == null ->
            if (document) PlainDocument(n, modifier) else CardView(n, modifier, topLevel = true)
        !card.isOrigin(message, scope.source, scope.streaming) ->
            if (scope.streaming) Skeleton(modifier) else UpdateNote(card, card.includes(scope.source), modifier) { host.show(card) }
        document -> DocumentTile(card, modifier) { host.show(card) }
        else -> SavedContent(card, host, scope) { CardView(it, modifier, topLevel = true) }
    }
}

/**
 * The latest version of [card] with the user's choices, for the card in the chat and the open document
 * alike. [block] holds what is typed but not kept, and the chat that buttons and forms send to.
 */
@Composable
private fun SavedContent(card: SavedCard, host: SavedCardsHost?, block: OpenUiScope, content: @Composable (UiNode) -> Unit) {
    val program = remember(card.source) { OpenUiParser.parse(card.source) }
    val defaults = remember(program) { runCatching { OpenUiEvaluator.stateDefaults(program) }.getOrDefault(emptyMap()) }
    val scope = OpenUiScope(
        program, defaults, block.state, block.inputs, block.streaming, block.host, card.source, card,
        save = { group, picks -> host?.save?.invoke(card.id, group, picks) }, busyNotice = block.busyNotice,
    )
    fun node(values: Map<String, Any?>) = runCatching { SavedCards.find(OpenUiEvaluator(program, values).root(), card.id) }.getOrNull()
    val first = node(scope.values()) ?: return
    // A choice written as a $variable also drives the parts of the card that read it.
    val bound = SavedCards.bound(first, card)
    val node = if (bound.isEmpty()) first else node(scope.values() + bound) ?: first
    CompositionLocalProvider(LocalOpenUiScope provides scope) { content(node) }
}

/** Markdown between components. In a saved card or document its task lists can be ticked. */
@Composable
internal fun CardText(text: String, modifier: Modifier = Modifier, style: TextStyle = MaterialTheme.typography.bodyLarge) {
    if (LocalOpenUiScope.current?.card == null) Markdown(text, modifier, style)
    else Markdown(remember(text) { SavedCards.document(text) }, modifier, style)
}

/** A document's text and components, in the order the agent wrote them. Only the text can be selected. */
@Composable
private fun DocumentBody(n: UiNode, modifier: Modifier) {
    val content = SavedCards.body(n)
    val streaming = LocalStreaming.current
    Column(modifier, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        (content as? List<*> ?: listOf(content)).map(::unbind).filter { drawable(it, streaming) }.forEach { part ->
            if (part is String) SelectionContainer { Markdown(remember(part) { SavedCards.document(part) }) } else Render(part)
        }
        Sources(OpenUiText.cardSources(n))
    }
}

@Composable
private fun PlainDocument(n: UiNode, modifier: Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        n.string("title")?.let { Text(it, style = MaterialTheme.typography.titleLarge, color = Palette.TextPrimary) }
        DocumentBody(n, Modifier.fillMaxWidth())
    }
}

@Composable
private fun DocumentTile(card: SavedCard, modifier: Modifier, onOpen: () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    val accent = LocalAccent.current
    Row(
        modifier
            .widthIn(max = 420.dp)
            .fillMaxWidth()
            .clip(shape)
            .pane(shape, Palette.Surface, outline = Palette.Hairline)
            .clickable(role = Role.Button, onClick = onOpen)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(accent.soft.copy(alpha = .16f)), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Description, contentDescription = null, tint = accent.soft, modifier = Modifier.size(24.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(card.title, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = Palette.TextPrimary,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(stringResource(Res.string.openui_document), style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
        }
    }
}

@Composable
private fun UpdateNote(card: SavedCard, complete: Boolean, modifier: Modifier, onShow: () -> Unit) {
    Row(
        modifier.clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = onShow).heightIn(min = 48.dp).padding(end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(if (complete) Icons.Outlined.Check else Icons.Outlined.Info, contentDescription = null,
            tint = if (complete) LocalAccent.current.soft else Palette.TextSecondary, modifier = Modifier.size(20.dp))
        Text(
            stringResource(if (complete) Res.string.openui_card_updated else Res.string.openui_card_unfinished, card.title),
            style = MaterialTheme.typography.bodyMedium, color = if (complete) LocalAccent.current.soft else Palette.TextSecondary,
        )
    }
}

/**
 * A document beside the chat or over it. Everything in it works as in a card in the chat, and an update
 * from the agent changes it where the reader is. [formReply] is the message after the document came in,
 * which shows a form in it as sent.
 */
@Composable
fun DocumentPane(card: SavedCard, onClose: () -> Unit, modifier: Modifier = Modifier, formReply: String? = null) = key(card.id) {
    val host = LocalOpenUiHost.current
    val state = rememberSaveable(saver = ValuesSaver) { mutableStateMapOf<String, Any?>() }
    val inputs = rememberSaveable(saver = ValuesSaver) { mutableStateMapOf<String, Any?>() }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }
    Column(
        modifier
            .onKeyEvent { event -> (event.key == Key.Escape && event.type == KeyEventType.KeyDown).also { if (it) onClose() } }
            .focusRequester(focus)
            .focusable(),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(card.title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium,
                color = Palette.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            PlainIconButton(
                if (copied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                stringResource(if (copied) Res.string.openui_document_copied else Res.string.openui_document_copy),
                onClick = { copyToClipboard(card.copyText()); copied = true }, iconSize = 20.dp,
            )
            PlainIconButton(Icons.Rounded.Close, stringResource(Res.string.openui_document_close), onClick = onClose, iconSize = 22.dp)
        }
        HorizontalDivider(color = Palette.Hairline)
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val block = OpenUiScope(OpenUiParser.parse(""), emptyMap(), state, inputs, LocalStreaming.current, host) {
                host?.onBusy?.invoke()
            }
            CompositionLocalProvider(LocalFormReply provides formReply) {
                SavedContent(card, LocalSavedCards.current, block) { DocumentBody(it, Modifier.widthIn(max = 720.dp).fillMaxWidth()) }
            }
        }
    }
}

/**
 * The chat, with [document] beside it when there is room for both and over it when there isn't. Both
 * keep their place and what is typed in them when the other comes, goes or changes width.
 */
@Composable
fun DocumentLayout(document: SavedCard?, wide: Boolean, chatId: String, formReply: String?, onClose: () -> Unit, chat: @Composable (Modifier) -> Unit) {
    val pages = rememberSaveableStateHolder()
    val beside = document != null && wide
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(if (beside) CHAT_SHARE else 1f)) {
            // Covered by the document, the chat is out of reach for a screen reader as well.
            chat(if (document != null && !wide) Modifier.clearAndSetSemantics {} else Modifier)
        }
        if (document != null) Row(Modifier.align(Alignment.TopEnd).fillMaxHeight().fillMaxWidth(if (beside) 1f - CHAT_SHARE else 1f)) {
            if (beside) VerticalDivider(color = Palette.Hairline)
            pages.SaveableStateProvider("$chatId/${document.id}") {
                DocumentPane(
                    document, onClose,
                    Modifier.weight(1f).fillMaxHeight().background(Palette.Background).pointerInput(Unit) { detectTapGestures {} },
                    formReply,
                )
            }
        }
    }
}

/** The chat's part of the width beside a document. */
private const val CHAT_SHARE = .476f
