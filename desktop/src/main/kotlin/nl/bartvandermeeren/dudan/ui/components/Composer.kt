package nl.bartvandermeeren.dudan.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.MicNone
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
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
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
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

/** One expanding pill composer shared by Today, active chats, and Quick Ask. */
@Composable
fun Composer(
    text: String,
    onTextChange: (String) -> Unit,
    placeholder: String,
    attachments: List<Attachment>,
    onRemoveAttachment: (Attachment) -> Unit,
    listening: Boolean,
    voiceLevel: Float,
    voiceText: String = "",
    busy: Boolean,
    queueEnabled: Boolean = false,
    onAddClick: (() -> Unit)?,
    onMicClick: (() -> Unit)?,
    onStopListening: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onLiveClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    containerColor: Color = Palette.Composer,
    containerWash: Color = Color.Transparent,
    solidColor: Color = Palette.Composer,
    focusRequester: FocusRequester? = null,
    modelPicker: (@Composable () -> Unit)? = null,
    quote: (@Composable () -> Unit)? = null,
    onRetryAttachment: (Attachment) -> Unit = {},
    onPreview: ((Attachment) -> Unit)? = null,
    skills: List<SkillInfo> = emptyList(),
    iris: Boolean = false,
) {
    var cursor by remember { mutableStateOf(text.length) }
    var field by remember { mutableStateOf(TextFieldValue(text, TextRange(cursor.coerceIn(0, text.length)))) }
    val value = if (field.text == text) field else TextFieldValue(text, TextRange(text.length))
    SideEffect {
        if (field != value) field = value
        cursor = value.selection.end
    }
    val query = remember(value.text, value.selection, skills) {
        if (skills.isEmpty() || !value.selection.collapsed) null else SkillTags.queryAt(value.text, value.selection.start)
    }
    val suggestions = remember(query, skills) { query?.let { SkillTags.suggest(it.text, skills) }.orEmpty() }
    val skillSlugs = remember(skills) { skills.mapTo(HashSet()) { SkillTags.slug(it.name) } }
    fun pickSkill(skill: SkillInfo) {
        val q = query ?: return
        val (completed, end) = SkillTags.complete(value.text, q, skill)
        field = TextFieldValue(completed, TextRange(end))
        onTextChange(completed)
    }

    val hasContent = text.isNotBlank() || attachments.isNotEmpty() || quote != null
    val queue = queueEnabled && (busy || hasContent) && !listening
    val accent = LocalAccent.current
    val focusColor = if (iris) Color(0xFFC6A9FF) else accent.soft
    val link = accent.soft
    val surface = if (LocalReduceTransparency.current) solidColor else containerColor.compositeOver(containerWash)
    var focused by remember { mutableStateOf(false) }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (quote != null || attachments.isNotEmpty() || (suggestions.isNotEmpty() && !listening)) {
            Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (suggestions.isNotEmpty() && !listening) {
                    SkillSuggestions(suggestions, onPick = ::pickSkill)
                }
                quote?.invoke()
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
        val compactQueue = LocalDensity.current.fontScale > 1.3f
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val shape = RoundedCornerShape(22.dp)
            Row(
                Modifier.weight(1f)
                    .clip(shape).background(surface)
                    .then(if (focused && !listening) Modifier.border(1.5.dp, focusColor, shape) else Modifier),
                verticalAlignment = Alignment.Bottom,
            ) {
                if (onAddClick != null) {
                    PlainIconButton(
                        Icons.Rounded.Add,
                        stringResource(Res.string.action_add),
                        onClick = onAddClick,
                        modifier = Modifier.padding(start = 2.dp, bottom = 2.dp),
                        size = 40.dp,
                        iconSize = 20.dp,
                    )
                }
                if (modelPicker != null) {
                    Box(Modifier.padding(bottom = 4.dp, start = if (onAddClick == null) 8.dp else 0.dp)) {
                        modelPicker()
                    }
                }
                Box(
                    Modifier
                        .weight(1f)
                        .heightIn(min = 44.dp)
                        .padding(start = if (onAddClick == null && modelPicker == null) 16.dp else 6.dp, end = 8.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (listening && voiceText.isNotBlank()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                voiceText,
                                style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
                                color = Palette.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.StartEllipsis,
                                modifier = Modifier.weight(1f).padding(vertical = 10.dp),
                            )
                            VoiceWaveform(voiceLevel, Modifier.padding(start = 4.dp).width(34.dp), bars = 12)
                        }
                    } else if (listening) {
                        VoiceWaveform(voiceLevel, Modifier.padding(horizontal = 4.dp))
                    } else {
                        BasicTextField(
                            value = value,
                            onValueChange = {
                                field = it
                                if (it.text != text) onTextChange(it.text)
                            },
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = Palette.TextPrimary, fontSize = 15.sp),
                            visualTransformation = remember(skillSlugs, link) { SkillTagHighlight(skillSlugs, link) },
                            cursorBrush = SolidColor(focusColor),
                            maxLines = if (queueEnabled) 3 else 6,
                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                            modifier = Modifier
                                .fillMaxWidth()
                                .onFocusChanged { focused = it.isFocused }
                                .semantics { contentDescription = placeholder }
                                // Enter picks the first suggested skill, or sends/queues; Shift+Enter inserts newline.
                                .onPreviewKeyEvent { event ->
                                    if (event.key != Key.Enter && event.key != Key.NumPadEnter) return@onPreviewKeyEvent false
                                    if (event.isShiftPressed) return@onPreviewKeyEvent false
                                    if (event.type == KeyEventType.KeyDown) {
                                        when {
                                            suggestions.isNotEmpty() -> pickSkill(suggestions.first())
                                            hasContent && (!busy || queueEnabled) -> onSend()
                                        }
                                    }
                                    true
                                }
                                .padding(vertical = 10.dp)
                                .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier),
                            decorationBox = { inner ->
                                Box {
                                    if (text.isEmpty()) {
                                        Text(
                                            placeholder,
                                            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
                                            color = Palette.TextSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    inner()
                                }
                            },
                        )
                    }
                }
                when {
                    listening -> PlainIconButton(
                        Icons.Rounded.Stop,
                        stringResource(Res.string.action_stop_listening),
                        onStopListening,
                        modifier = Modifier.padding(end = 2.dp, bottom = 2.dp),
                        size = 40.dp,
                        iconSize = 20.dp,
                    )
                    busy && queue -> PlainIconButton(
                        Icons.Rounded.Stop,
                        stringResource(Res.string.action_stop),
                        onStop,
                        modifier = Modifier.padding(end = 2.dp, bottom = 2.dp),
                        size = 40.dp,
                        iconSize = 20.dp,
                    )
                    !busy && onMicClick != null -> PlainIconButton(
                        Icons.Rounded.MicNone,
                        stringResource(Res.string.action_voice),
                        onMicClick,
                        modifier = Modifier.padding(end = 2.dp, bottom = 2.dp),
                        size = 40.dp,
                        iconSize = 20.dp,
                    )
                }
            }
            when {
                queue -> QueueButton(accent.fill, accent.onFill, hasContent, compactQueue, onSend, Modifier.padding(bottom = 3.dp))
                busy -> CircleIconButton(
                    Icons.Rounded.Stop,
                    stringResource(Res.string.action_stop),
                    accent.fill,
                    onStop,
                    size = 38.dp,
                    tint = accent.onFill,
                    modifier = Modifier.padding(bottom = 3.dp),
                )
                listening || hasContent -> CircleIconButton(
                    Icons.Rounded.ArrowUpward,
                    stringResource(Res.string.action_send),
                    if (iris) focusColor else accent.fill,
                    onSend,
                    size = 38.dp,
                    tint = if (iris) Color(0xFF261240) else accent.onFill,
                    modifier = Modifier.padding(bottom = 3.dp),
                )
                onLiveClick != null -> CircleIconButton(
                    DudanIcons.Live,
                    stringResource(Res.string.action_live),
                    accent.fill,
                    onLiveClick,
                    size = 38.dp,
                    tint = accent.onFill,
                    modifier = Modifier.padding(bottom = 3.dp),
                )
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

/** The busy composer's primary action: it puts the draft in line behind the running turn and says so. */
@Composable
private fun QueueButton(
    background: Color,
    tint: Color,
    enabled: Boolean,
    compact: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val description = stringResource(Res.string.action_queue_description)
    Row(
        modifier
            .heightIn(min = 38.dp)
            .clip(CircleShape)
            .background(if (enabled) background else Palette.Disabled)
            .clickable(enabled = enabled, onClick = onClick)
            .clearAndSetSemantics { contentDescription = description }
            .padding(horizontal = if (compact) 12.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val ink = if (enabled) tint else Palette.TextSecondary
        if (compact) Icon(Icons.AutoMirrored.Rounded.PlaylistAdd, contentDescription = null, tint = ink, modifier = Modifier.size(18.dp))
        if (!compact) Text(
            stringResource(Res.string.action_queue),
            color = ink,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
            fontWeight = FontWeight.SemiBold,
        )
    }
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
