package nl.bartvandermeeren.dudan.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import nl.bartvandermeeren.dudan.chat.PreparedImage
import nl.bartvandermeeren.dudan.chat.SkillTags
import nl.bartvandermeeren.dudan.data.SkillInfo
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.LocalReduceTransparency
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.skia.Image as SkiaImage

/**
 * Something waiting in the composer. A picture has [image] (and optional [preview]/[skiaImage]/[sourceFile]);
 * any other file has [sourceFile] and [file] and uploads immediately to the server.
 */
data class Attachment(
    val id: Long,
    val image: PreparedImage? = null,
    val preview: ImageBitmap? = null,
    val skiaImage: SkiaImage? = null,
    val sourceFile: File? = null,
    val file: PickedFile? = null,
)

/** Today and active chats use the full editor. Quick Ask keeps a compact input. */
@Composable
fun Composer(
    text: String,
    onTextChange: (String) -> Unit,
    placeholder: String,
    attachments: List<Attachment>,
    onRemoveAttachment: (Attachment) -> Unit,
    busy: Boolean,
    queueEnabled: Boolean = false,
    canSteer: Boolean = false,
    onAddClick: (() -> Unit)?,
    onSend: () -> Unit,
    onQueue: (() -> Unit)? = null,
    onStop: () -> Unit,
    compact: Boolean = false,
    onSelection: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
    containerColor: Color = Palette.Composer,
    containerWash: Color = Color.Transparent,
    solidColor: Color = Palette.Composer,
    focusRequester: FocusRequester? = null,
    modelPicker: (@Composable () -> Unit)? = null,
    quote: (@Composable () -> Unit)? = null,
    secrets: (@Composable () -> Unit)? = null,
    replay: (@Composable () -> Unit)? = null,
    freezingReplay: Boolean = false,
    onRetryAttachment: (Attachment) -> Unit = {},
    onPreview: ((Attachment) -> Unit)? = null,
    skills: List<SkillInfo> = emptyList(),
    iris: Boolean = false,
) {
    var field by remember { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
    val value = if (field.text == text) field else TextFieldValue(text, TextRange(text.length))
    SideEffect {
        if (field != value) field = value
    }
    val focus = focusRequester ?: remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    // Compose can collapse the field selection when focus moves to a toolbar button.
    var editingSelection by remember(text) { mutableStateOf(value.selection) }
    val selection = if (focused) value.selection else editingSelection
    var formatting by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf(false) }
    fun change(next: TextFieldValue) {
        field = next
        if (next.text != text) onTextChange(next.text)
    }
    fun applyFormat(action: DraftFormat) {
        change(value.copy(selection = selection).formatDraft(action))
        focus.requestFocus()
    }
    val query = remember(value.text, value.selection, skills, preview) {
        if (skills.isEmpty() || !value.selection.collapsed || preview) null else SkillTags.queryAt(value.text, value.selection.start)
    }
    val suggestions = remember(query, skills) { query?.let { SkillTags.suggest(it.text, skills) }.orEmpty() }
    val skillSlugs = remember(skills) { skills.mapTo(HashSet()) { SkillTags.slug(it.name) } }
    fun pickSkill(skill: SkillInfo) {
        val q = query ?: return
        val (completed, end) = SkillTags.complete(value.text, q, skill)
        change(TextFieldValue(completed, TextRange(end)))
        focus.requestFocus()
    }

    val hasContent = !freezingReplay && (text.isNotBlank() || attachments.isNotEmpty() || quote != null || replay != null)
    val accent = LocalAccent.current
    val focusColor = if (iris) Color(0xFFC6A9FF) else accent.soft
    val link = accent.soft
    val surface = if (LocalReduceTransparency.current) solidColor else containerColor.compositeOver(containerWash)
    SideEffect {
        if (focused) editingSelection = value.selection
        onSelection(focused && !preview && !value.selection.collapsed)
    }
    DisposableEffect(Unit) { onDispose { onSelection(false) } }
    var resumeEditing by remember { mutableStateOf(false) }
    LaunchedEffect(text.isEmpty()) {
        if (text.isEmpty()) {
            expanded = false
            preview = false
        }
    }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (secrets != null || quote != null || replay != null || attachments.isNotEmpty() || suggestions.isNotEmpty()) {
            Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (suggestions.isNotEmpty()) {
                    SkillSuggestions(suggestions, onPick = ::pickSkill)
                }
                secrets?.invoke()
                quote?.invoke()
                replay?.invoke()
                if (attachments.isNotEmpty()) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(horizontal = 4.dp),
                    ) {
                        items(attachments, key = { it.id }) { attachment ->
                            if (attachment.file != null) {
                                FileChip(
                                    attachment.file,
                                    onRemove = { onRemoveAttachment(attachment) },
                                    onRetry = { onRetryAttachment(attachment) },
                                    onPreview = onPreview?.takeIf { attachment.file.mime.startsWith("video/") }?.let { show -> { show(attachment) } },
                                )
                            } else {
                                AttachmentThumb(attachment, onRemove = { onRemoveAttachment(attachment) }, onPreview = onPreview)
                            }
                        }
                    }
                }
            }
        }
        val shape = RoundedCornerShape(if (compact) 22.dp else 20.dp)
        BoxWithConstraints(Modifier.fillMaxWidth().clip(shape).background(surface)
            .border(if (focused) 1.5.dp else 1.dp, if (focused) focusColor else Palette.Outline, shape)) {
            LaunchedEffect(preview) {
                if (!preview && resumeEditing) {
                    focus.requestFocus()
                    resumeEditing = false
                }
            }
            val limit = when {
                compact -> 152.dp
                expanded -> maxHeight * .56f
                else -> minOf(232.dp, maxHeight * .32f)
            }.coerceAtLeast(48.dp)
            val bounds = Modifier.fillMaxWidth().heightIn(min = if (expanded) limit else 0.dp, max = limit)
            val draft: @Composable () -> Unit = {
                if (preview) DraftPreview(text, bounds) else BasicTextField(
                    value = value,
                    onValueChange = ::change,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = Palette.TextPrimary, fontSize = 15.sp, lineHeight = 22.sp),
                    visualTransformation = remember(skillSlugs, link) { DraftHighlight(skillSlugs, link) },
                    cursorBrush = SolidColor(focusColor),
                    minLines = if (compact) 1 else 2,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    modifier = bounds.focusRequester(focus).onFocusChanged { focused = it.isFocused }
                        .semantics { contentDescription = placeholder }
                        .onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown || value.composition != null) return@onPreviewKeyEvent false
                            if (event.isCtrlPressed && !event.isAltPressed) {
                                when (event.key) {
                                    Key.B -> if (!value.selection.collapsed) applyFormat(DraftFormat.Bold) else return@onPreviewKeyEvent false
                                    Key.I -> applyFormat(DraftFormat.Italic)
                                    Key.V -> {
                                        if (event.isShiftPressed) return@onPreviewKeyEvent false
                                        val rich = clipboardMarkdown() ?: return@onPreviewKeyEvent false
                                        change(value.insertDraft(rich))
                                    }
                                    else -> return@onPreviewKeyEvent false
                                }
                                return@onPreviewKeyEvent true
                            }
                            if (event.key != Key.Enter && event.key != Key.NumPadEnter) return@onPreviewKeyEvent false
                            when {
                                event.isShiftPressed -> change(value.lineBreak())
                                suggestions.isNotEmpty() -> pickSkill(suggestions.first())
                                hasContent && (!busy || queueEnabled) -> onSend()
                            }
                            true
                        },
                    decorationBox = { inner ->
                        Box {
                            if (text.isEmpty()) Text(
                                placeholder,
                                style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 22.sp),
                                color = Palette.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            inner()
                        }
                    },
                )
            }
            val send: @Composable () -> Unit = {
                if (busy) PlainIconButton(
                    Icons.Rounded.Stop, stringResource(Res.string.action_stop), onStop, size = 38.dp, iconSize = 20.dp,
                )
                if (hasContent && (!busy || queueEnabled)) SendActionButton(
                    background = if (iris) focusColor else accent.fill,
                    tint = if (iris) Color(0xFF261240) else accent.onFill,
                    busy = busy || queueEnabled,
                    canSteer = busy && canSteer && onQueue != null,
                    onSend = onSend,
                    onQueue = onQueue ?: onSend,
                )
            }
            if (compact) {
                Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    modelPicker?.invoke()
                    Box(Modifier.weight(1f).padding(horizontal = 10.dp)) { draft() }
                    send()
                }
            } else {
                Column(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 7.dp, top = 13.dp)) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) { draft() }
                    if (formatting && !preview) FormatTools(::applyFormat)
                    Row(Modifier.fillMaxWidth().padding(top = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (onAddClick != null) PlainIconButton(
                            Icons.Rounded.Add, stringResource(Res.string.action_add), onAddClick, size = 36.dp, iconSize = 21.dp,
                        )
                        DraftControls(
                            formatting = formatting, expanded = expanded, preview = preview, hasText = text.isNotBlank(),
                            onFormat = { formatting = !formatting; field = value.copy(selection = selection); focus.requestFocus() },
                            onExpand = { expanded = !expanded; if (!preview) focus.requestFocus() },
                            onPreview = {
                                if (preview) {
                                    field = value.copy(selection = editingSelection)
                                    resumeEditing = true
                                }
                                preview = !preview
                            },
                        )
                        Spacer(Modifier.weight(1f))
                        send()
                    }
                }
            }
        }
    }
}

/** Skills matching the `$tag` being typed, above the message; the list scrolls once it holds more than a few. */
@Composable
private fun SkillSuggestions(skills: List<SkillInfo>, onPick: (SkillInfo) -> Unit) {
    val accent = LocalAccent.current
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 172.dp).pane(RoundedCornerShape(22.dp), Palette.ChromeSolid).padding(6.dp)) {
        items(skills, key = { it.name }) { skill ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .clickable { onPick(skill) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    "\$" + SkillTags.slug(skill.name),
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                    color = accent.soft,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                skill.description?.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/**
 * Standard round Send button. While a reply is running and steering is possible, clicking steers right away and
 * long-pressing, right-clicking, or pressing Shift+F10 opens a styled choice between steering now and queueing.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
@Composable
private fun SendActionButton(
    background: Color,
    tint: Color,
    busy: Boolean,
    canSteer: Boolean,
    onSend: () -> Unit,
    onQueue: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var menu by remember { mutableStateOf(false) }
    LaunchedEffect(canSteer) { if (!canSteer) menu = false }
    val description = stringResource(
        when {
            canSteer -> Res.string.chat_steer
            busy -> Res.string.action_queue_description
            else -> Res.string.action_send
        },
    )
    val choose = stringResource(Res.string.send_choose_mode)
    Box(modifier) {
        Box(
            Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(background)
                .semantics(mergeDescendants = true) { contentDescription = description }
                .then(
                    if (canSteer) {
                        Modifier
                            .onPreviewKeyEvent {
                                if (it.type == KeyEventType.KeyDown && it.key == Key.F10 && it.isShiftPressed) {
                                    menu = true
                                    true
                                } else false
                            }
                            .onPointerEvent(PointerEventType.Press) {
                                if (it.buttons.isSecondaryPressed) menu = true
                            }
                            .combinedClickable(
                                role = Role.Button,
                                onClick = onSend,
                                onLongClickLabel = choose,
                                onLongClick = { menu = true },
                            )
                    } else {
                        Modifier.clickable(role = Role.Button, onClick = onSend)
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.ArrowUpward, contentDescription = null, tint = tint, modifier = Modifier.size(19.dp))
        }
        if (canSteer) {
            GlassDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                SendModeMenuItem(
                    title = stringResource(Res.string.chat_steer),
                    detail = stringResource(Res.string.send_steer_detail),
                    selected = true,
                    onClick = {
                        menu = false
                        onSend()
                    },
                )
                SendModeMenuItem(
                    title = stringResource(Res.string.action_queue),
                    detail = stringResource(Res.string.send_queue_detail),
                    selected = false,
                    onClick = {
                        menu = false
                        onQueue()
                    },
                )
            }
        }
    }
}

@Composable
private fun SendModeMenuItem(title: String, detail: String, selected: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                    color = Palette.TextPrimary,
                    maxLines = 1,
                )
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        trailingIcon = if (selected) {
            { Icon(Icons.Rounded.Check, contentDescription = null, tint = LocalAccent.current.soft, modifier = Modifier.size(18.dp)) }
        } else null,
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        modifier = Modifier.widthIn(min = 236.dp, max = 280.dp),
    )
}

@Composable
fun ModelPickerButton(title: String, subtitle: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(start = 6.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            style = MaterialTheme.typography.labelLarge,
            color = Palette.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (subtitle.isNotEmpty()) {
            Text(" · $subtitle", style = MaterialTheme.typography.labelLarge, color = Palette.TextSecondary, maxLines = 1)
        }
        Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = null, tint = Palette.TextSecondary, modifier = Modifier.padding(start = 2.dp).size(18.dp))
    }
}

@Composable
fun CircleIconButton(
    icon: ImageVector,
    description: String,
    background: Color,
    onClick: () -> Unit,
    size: Dp = 40.dp,
    tint: Color = Color.White,
    modifier: Modifier = Modifier,
) = CircleIconButton(icon, description, SolidColor(background), onClick, size, tint, modifier)

@Composable
fun CircleIconButton(
    icon: ImageVector,
    description: String,
    background: Brush,
    onClick: () -> Unit,
    size: Dp = 40.dp,
    tint: Color = Color.White,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(background)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = description, tint = tint, modifier = Modifier.size(size * 0.5f))
    }
}

@Composable
fun PlainIconButton(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
    iconSize: Dp = 26.dp,
    tint: Color = Palette.Icon,
) {
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = description, tint = tint, modifier = Modifier.size(iconSize))
    }
}

@Composable
private fun AttachmentThumb(attachment: Attachment, onRemove: () -> Unit, onPreview: ((Attachment) -> Unit)?) {
    Box(Modifier.size(80.dp)) {
        val shape = RoundedCornerShape(16.dp)
        val label = stringResource(Res.string.media_view)
        val modifier = Modifier.fillMaxSize().pane(shape, Palette.Card)
            .then(if (onPreview == null) Modifier else Modifier.semantics { contentDescription = label }.clickable { onPreview(attachment) })
        when {
            attachment.preview != null -> Image(
                attachment.preview,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = modifier,
            )
            attachment.image != null -> {
                val image by rememberImageBitmap(attachment.image.dataUrl, maxDimension = 256)
                Box(modifier) {
                    image?.let { Image(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
                }
            }
        }
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .size(32.dp)
                .clip(CircleShape)
                .clickable(onClick = onRemove)
                .padding(5.dp)
                .pane(CircleShape, Palette.MenuSolid),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Close, contentDescription = stringResource(Res.string.action_remove), tint = Palette.Icon, modifier = Modifier.size(14.dp))
        }
    }
}
