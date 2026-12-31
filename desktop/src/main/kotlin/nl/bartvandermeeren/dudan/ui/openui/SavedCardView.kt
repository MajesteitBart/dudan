package nl.bartvandermeeren.dudan.ui.openui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloseFullscreen
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.openui.Board
import nl.bartvandermeeren.dudan.openui.CardChoices
import nl.bartvandermeeren.dudan.openui.CardKind
import nl.bartvandermeeren.dudan.openui.OpenUiEvaluator
import nl.bartvandermeeren.dudan.openui.OpenUiParser
import nl.bartvandermeeren.dudan.openui.OpenUiText
import nl.bartvandermeeren.dudan.openui.SavedCard
import nl.bartvandermeeren.dudan.openui.SavedCards
import nl.bartvandermeeren.dudan.openui.UiNode
import nl.bartvandermeeren.dudan.openui.unbind
import nl.bartvandermeeren.dudan.ui.DocumentPanes
import nl.bartvandermeeren.dudan.ui.LocalPaneWidth
import nl.bartvandermeeren.dudan.ui.PaneState
import nl.bartvandermeeren.dudan.ui.chat.LocalCite
import nl.bartvandermeeren.dudan.ui.chat.LocalMessageReplies
import nl.bartvandermeeren.dudan.ui.chat.QuoteSelection
import nl.bartvandermeeren.dudan.ui.components.GlassDropdownMenu
import nl.bartvandermeeren.dudan.ui.components.LocalWindowChrome
import nl.bartvandermeeren.dudan.ui.components.Markdown
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.components.copyToClipboard
import nl.bartvandermeeren.dudan.ui.components.pane
import nl.bartvandermeeren.dudan.ui.components.windowDragRegion
import nl.bartvandermeeren.dudan.ui.keepPlace
import nl.bartvandermeeren.dudan.ui.paneColumn
import nl.bartvandermeeren.dudan.ui.paneText
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import nl.bartvandermeeren.dudan.ui.windowControlsPadding
import org.jetbrains.compose.resources.stringResource

/** What saved cards and documents ask of the chat they are in. */
internal class SavedCardsHost(
    val cards: Map<String, SavedCard>,
    /** Keeps the picks in one group of a card on this device. It never sends a message. */
    val save: (cardId: String, group: String, picks: Map<String, Boolean>) -> Unit,
    /** Opens a document, or goes to where a card stands in the chat. */
    val show: (SavedCard) -> Unit,
    /** The document that is open now. */
    val open: String? = null,
    /** Keeps what the user wrote or noted. Without it, as in the assistant's panel, documents are only for reading. */
    val change: ((cardId: String, (SavedCard) -> CardChoices?) -> Boolean)? = null,
    /** Takes a passage to the chat's message box. It never sends. */
    val ask: ((SavedCard, String) -> Unit)? = null,
    val chat: String = "",
    /** What is being written, by chat and document. */
    val drafts: MutableMap<String, DocumentDraft> = HashMap(),
)

internal val LocalSavedCards = compositionLocalOf<SavedCardsHost?> { null }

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
    val kind = SavedCards.kindOf(n)
    val card = SavedCards.idOf(n)?.let { host?.cards?.get(it) }?.takeIf { it.kind == kind }
    when {
        host == null || scope == null || message == null || card == null ->
            when (kind) {
                CardKind.Document -> PlainDocument(n, modifier)
                CardKind.Design -> BoardPicture(remember(n) { Board.of(n) }, modifier.fillMaxWidth().height(220.dp).clip(RoundedCornerShape(18.dp)).background(Palette.Code))
                else -> CardView(n, modifier, topLevel = true)
            }
        !card.isOrigin(message, scope.source, scope.streaming) ->
            if (scope.streaming) Skeleton(modifier) else UpdateNote(card, card.includes(scope.source), modifier) { host.show(card) }
        card.opens -> DocumentTile(card, card.id == host.open, modifier) { host.show(card) }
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

/** A document's text and components, in the order the agent wrote them. Only the text can be selected, or written in with a [draft]. */
@Composable
private fun DocumentBody(n: UiNode, modifier: Modifier, draft: DocumentDraft? = null) {
    val content = SavedCards.body(n, LocalOpenUiScope.current?.card?.edit)
    val streaming = LocalStreaming.current
    val parts = (content as? List<*> ?: listOf(content)).map(::unbind)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        parts.forEachIndexed { i, part ->
            when {
                part is String && draft != null && i in draft.parts -> RichFields(draft, i, stringResource(Res.string.openui_document))
                !drawable(part, streaming) -> Unit
                part is String -> QuoteSelection("", part) { Markdown(remember(part) { SavedCards.document(part) }) }
                else -> Render(part)
            }
        }
        if (draft != null && parts.size in draft.parts) RichFields(draft, parts.size, stringResource(Res.string.openui_document))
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
private fun DocumentTile(card: SavedCard, open: Boolean, modifier: Modifier, onOpen: () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    val accent = LocalAccent.current
    Row(
        modifier
            .widthIn(max = 420.dp)
            .fillMaxWidth()
            .clip(shape)
            .pane(shape, if (open) Palette.Card else Palette.Surface, outline = if (open) accent.soft else Palette.Hairline)
            .semantics { selected = open }
            .clickable(role = Role.Button, onClick = onOpen)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(accent.soft.copy(alpha = .16f)), contentAlignment = Alignment.Center) {
            Icon(card.kind.icon, contentDescription = null, tint = accent.soft, modifier = Modifier.size(24.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(card.title, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = Palette.TextPrimary,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(stringResource(card.kind.label), style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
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

internal val CardKind.icon get() = when (this) {
    CardKind.Card -> Icons.Outlined.Checklist
    CardKind.Document -> Icons.Outlined.Description
    CardKind.Design -> Icons.Outlined.Dashboard
}

internal val CardKind.label get() = when (this) {
    CardKind.Card -> Res.string.library_list
    CardKind.Document -> Res.string.openui_document
    CardKind.Design -> Res.string.library_design
}

/**
 * A document, design or card with room to work in: beside the chat, over it, or in the library. Everything in it
 * works as in a card in the chat, and an update from the agent changes it where the reader is. [formReply] is the
 * message after the document came in, which shows a form in it as sent. [onFull] gives it the whole window, or its
 * neighbor its place back. [leading] stands before the title and [onChat] goes to the chat it is from.
 */
@Composable
fun DocumentPane(
    card: SavedCard, onClose: (() -> Unit)?, modifier: Modifier = Modifier, formReply: String? = null,
    full: Boolean = false, onFull: (() -> Unit)? = null, leading: (@Composable () -> Unit)? = null, onChat: (() -> Unit)? = null,
) = key(card.id) {
    val host = LocalOpenUiHost.current
    val cards = LocalSavedCards.current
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
    val change = cards?.change
    val place = cards?.chat + "/" + card.id
    val draft = cards?.drafts?.get(place)
    fun store(next: (SavedCard) -> CardChoices): Boolean {
        if (change?.invoke(card.id, next) == true) return true
        host?.onNotSaved?.invoke()
        return false
    }
    fun keep(writing: DocumentDraft? = draft): Boolean {
        if (writing == null || writing.version == writing.saved) return true
        if (cards?.drafts?.get(place) !== writing) return false
        val version = writing.version
        if (!store { it.edited(writing.texts(), System.currentTimeMillis(), writing.source) }) return false
        writing.saved = version
        return true
    }
    fun choose(next: (SavedCard) -> CardChoices) {
        // A version choice must put aside even the keystrokes still waiting for autosave.
        if (keep() && store(next)) cards?.drafts?.remove(place)
    }
    if (draft != null) {
        val current by rememberUpdatedState<(DocumentDraft) -> Unit> { keep(it) }
        LaunchedEffect(draft, draft.version) {
            delay(400)
            current(draft)
        }
        DisposableEffect(draft) { onDispose { current(draft) } }
        // The agent's new version is the text to go on in: it knew everything written here. What it can't have
        // known is still unsaved, or already holds that version back.
        LaunchedEffect(card.source) { if (draft.version == draft.saved && draft.source != card.source) cards.drafts[place] = DocumentDraft(card) }
    }
    val ask: ((String) -> Unit)? = cards?.ask?.let { ask -> { text -> draft?.let(::keep); ask(card, text) } }
    Column(
        modifier
            .onKeyEvent { event -> (event.key == Key.Escape && event.type == KeyEventType.KeyDown && onClose != null).also { if (it) if (full) onFull?.invoke() else onClose?.invoke() } }
            .focusRequester(focus)
            .focusable(),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp).windowControlsPadding().padding(start = if (leading == null) 20.dp else 4.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            leading?.invoke()
            Text(card.title, Modifier.weight(1f).windowDragRegion().semantics { heading() }, style = MaterialTheme.typography.titleMedium,
                color = Palette.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (card.isDocument && change != null) PlainIconButton(
                if (draft != null) Icons.Outlined.Check else Icons.Outlined.Edit,
                stringResource(if (draft != null) Res.string.editor_done else Res.string.editor_edit),
                onClick = {
                    if (draft == null) cards.drafts[place] = DocumentDraft(card)
                    else if (keep()) cards.drafts.remove(place)
                }, iconSize = 20.dp, tint = if (draft != null) LocalAccent.current.soft else Palette.Icon,
            )
            PlainIconButton(
                if (copied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                stringResource(if (copied) Res.string.openui_document_copied else Res.string.openui_document_copy),
                onClick = { copyToClipboard(card.copyText()); copied = true }, iconSize = 20.dp,
            )
            if (onChat != null || (change != null && (card.edit != null || card.choices.mine != null))) Box {
                var menu by remember { mutableStateOf(false) }
                PlainIconButton(Icons.Rounded.MoreVert, stringResource(Res.string.action_more), onClick = { menu = true }, iconSize = 22.dp)
                GlassDropdownMenu(menu, { menu = false }) {
                    if (onChat != null) DropdownMenuItem(text = { Text(stringResource(Res.string.library_open)) }, onClick = { menu = false; onChat() })
                    if (change != null && card.edit != null) DropdownMenuItem(
                        text = { Text(stringResource(Res.string.editor_original)) }, onClick = { menu = false; choose { it.original() } })
                    if (change != null && card.edit == null && card.choices.mine != null) DropdownMenuItem(
                        text = { Text(stringResource(Res.string.editor_restore)) }, onClick = { menu = false; choose { it.restore() } })
                }
            }
            if (onFull != null) PlainIconButton(
                if (full) Icons.Rounded.CloseFullscreen else Icons.Rounded.OpenInFull,
                stringResource(if (full) Res.string.openui_document_beside else Res.string.openui_document_full), onClick = onFull, iconSize = 20.dp,
            )
            if (onClose != null) PlainIconButton(Icons.Rounded.Close, stringResource(Res.string.openui_document_close), onClick = onClose, iconSize = 22.dp)
        }
        HorizontalDivider(color = Palette.Hairline)
        if (card.newer && change != null) Column(Modifier.fillMaxWidth().background(LocalAccent.current.soft.copy(alpha = .12f)).padding(start = 20.dp, end = 12.dp, top = 10.dp)) {
            Text(stringResource(Res.string.editor_newer), style = MaterialTheme.typography.bodyMedium, color = Palette.TextPrimary)
            Row {
                TextButton(onClick = { if (keep()) store { it.keepMine() } }) { Text(stringResource(Res.string.editor_keep)) }
                TextButton(onClick = { choose { it.takeNewer() } }) { Text(stringResource(Res.string.editor_take)) }
            }
        }
        if (card.kind == CardKind.Design) {
            val board = remember(card.source) { SavedCards.board(card) }
            if (board != null) BoardView(card, board, Modifier.weight(1f).fillMaxWidth(),
                onNotes = change?.let { keep -> { notes -> keep(card.id) { it.choices.copy(notes = notes) } } }, onAsk = ask)
            return@Column
        }
        val scroll = rememberScrollState()
        Column(
            Modifier.weight(1f).fillMaxWidth().keepPlace(scroll).verticalScroll(scroll)
                .paneColumn(DocumentColumnWidth).paneText(DocumentColumnWidth).padding(horizontal = 20.dp, vertical = 16.dp),
        ) {
            val block = OpenUiScope(OpenUiParser.parse(""), emptyMap(), state, inputs, LocalStreaming.current, host) {
                host?.onBusy?.invoke()
            }
            CompositionLocalProvider(
                LocalFormReply provides formReply, LocalMessageReplies provides null,
                LocalCite provides ask?.let { quote -> { quote(it.excerpt) } },
            ) {
                SavedContent(card, cards, block) {
                    if (card.isDocument) DocumentBody(it, Modifier.fillMaxWidth(), draft) else CardView(it, Modifier.fillMaxWidth(), topLevel = true)
                }
            }
        }
        if (draft != null) Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            FormatBar(draft, onAsk = ask)
            val hint = if (draft.version == draft.saved) Res.string.editor_hint else Res.string.editor_unsaved
            Text(stringResource(hint), Modifier.padding(top = 4.dp), style = MaterialTheme.typography.labelSmall, color = Palette.TextSecondary, textAlign = TextAlign.Center)
        }
    }
}

/** What a card looks like, small and still, for the library. */
@Composable
internal fun CardPicture(card: SavedCard, modifier: Modifier) {
    if (card.kind == CardKind.Design) {
        val board = remember(card.source) { SavedCards.board(card) }
        if (board != null) BoardPicture(board, modifier)
        return
    }
    Box(modifier.clipToBounds().clearAndSetSemantics {}) {
        Box(Modifier.layout { measurable, constraints ->
            val content = measurable.measure(Constraints(maxWidth = (constraints.maxWidth / PICTURE).toInt()))
            layout(constraints.maxWidth, constraints.maxHeight) {
                content.placeWithLayer(0, 0) {
                    scaleX = PICTURE
                    scaleY = PICTURE
                    transformOrigin = TransformOrigin(0f, 0f)
                }
            }
        }) {
            if (card.isDocument) {
                // The start is all that fits.
                val start = remember(card) { card.texts().values.joinToString("\n\n").take(900) }
                Markdown(remember(start) { SavedCards.document(start) }, Modifier.fillMaxWidth().padding(24.dp))
            } else {
                val block = OpenUiScope(OpenUiParser.parse(""), emptyMap(), remember { mutableStateMapOf() }, remember { mutableStateMapOf() }, false, null) {}
                SavedContent(card, null, block) { CardView(it, Modifier.fillMaxWidth().padding(16.dp), topLevel = true) }
            }
        }
        // It is a picture: nothing in it takes a tap.
        Box(Modifier.matchParentSize().pointerInput(Unit) { })
    }
}

private const val PICTURE = .5f

/**
 * The chat, with [document] beside it when there is room for both and over it when there isn't. Both
 * keep their place and what is typed in them when the other comes, goes or changes width.
 */
@Composable
internal fun DocumentLayout(
    panes: PaneState, document: SavedCard?, wide: Boolean, chatId: String, formReply: String?, onClose: () -> Unit, chat: @Composable (Modifier) -> Unit,
) {
    val pages = rememberSaveableStateHolder()
    val inSight by remember(panes) { derivedStateOf { panes.document.at > 0f } }
    // A closed document slides out of sight before it goes.
    val last = remember(chatId) { arrayOfNulls<Pair<SavedCard, String?>>(1) }
    if (document != null) last[0] = document to formReply else if (!inSight) last[0] = null
    val shown = last[0]
    // Covered by the document, the chat is out of reach for a screen reader as well.
    val covered = document != null && (!wide || panes.full)
    DocumentPanes(panes, beside = wide, open = document != null, onClose = onClose, document = shown?.let { (card, reply) ->
        {
            CompositionLocalProvider(LocalPaneWidth provides panes.documentWidth) {
                Box(if (document == null) Modifier.fillMaxSize().clearAndSetSemantics {} else Modifier.fillMaxSize()) {
                    pages.SaveableStateProvider("$chatId/${card.id}") {
                        DocumentPane(
                            card, onClose,
                            Modifier.fillMaxSize().background(Palette.Background).pointerInput(Unit) { detectTapGestures {} },
                            reply, panes.full, if (wide) ({ panes.full = !panes.full }) else null,
                        )
                    }
                    if (document == null) Box(Modifier.matchParentSize().pointerInput(Unit) {
                        awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() } }
                    })
                }
            }
        }
    }) {
        CompositionLocalProvider(LocalPaneWidth provides panes.chatWidth) {
            // Under the document, the chat's title is no place to drag the window by.
            val chrome = LocalWindowChrome.current
            CompositionLocalProvider(LocalWindowChrome provides if (covered) chrome.copy(active = false) else chrome) {
                chat(if (covered) Modifier.clearAndSetSemantics {} else Modifier)
            }
        }
    }
}

/** A document's text with its margins. In a wider pane it stays in the middle. */
private val DocumentColumnWidth = 760.dp
