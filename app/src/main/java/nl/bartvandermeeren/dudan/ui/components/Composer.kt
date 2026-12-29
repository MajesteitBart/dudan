package nl.bartvandermeeren.dudan.ui.components

import nl.bartvandermeeren.dudan.data.TODAY_TAG
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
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
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.MicNone
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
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
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.chat.SkillTags
import nl.bartvandermeeren.dudan.data.SkillInfo
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.LocalReduceTransparency
import nl.bartvandermeeren.dudan.ui.theme.Palette

/**
 * Something waiting in the composer. A photo has [uri] or [bitmap] and goes to the model as a
 * picture; any other file has [uri] and [file] and is uploaded to the Hermes host as soon as it's picked.
 */
data class Attachment(val id: Long, val uri: Uri? = null, val bitmap: Bitmap? = null, val file: PickedFile? = null)

/** One expanding text field shared by regular chats and the on-screen assistant. */
@Composable
fun Composer(
    text: String,
    onTextChange: (String) -> Unit,
    placeholder: String,
    attachments: List<Attachment>,
    onRemoveAttachment: (Attachment) -> Unit,
    listening: Boolean,
    voiceLevel: Float,
    /** What the recognizer heard so far, shown instead of the text field while listening. */
    voiceText: String = "",
    busy: Boolean,
    queueEnabled: Boolean = false,
    canSteer: Boolean = false,
    onAddClick: () -> Unit,
    onMicClick: (() -> Unit)?,
    onStopListening: () -> Unit,
    onSend: () -> Unit,
    onQueue: (() -> Unit)? = null,
    onStop: () -> Unit,
    onLiveClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    containerColor: Color = Palette.Composer,
    containerWash: Color = Color.Transparent,
    solidColor: Color = Palette.Composer,
    focusRequester: FocusRequester? = null,
    onRetryAttachment: (Attachment) -> Unit = {},
    onPreview: ((Attachment) -> Unit)? = null,
    /** Hermes' skills: typing `$` lists them, and picking one writes its tag. */
    skills: List<SkillInfo> = emptyList(),
    iris: Boolean = false,
    quote: (@Composable () -> Unit)? = null,
    secrets: (@Composable () -> Unit)? = null,
) {
    // Save only the caret. The view model owns the draft and keeps it scoped to its session.
    // Review starts at the requested operation, even when a long quoted title follows.
    val initialCursor = if (text.startsWith("$TODAY_TAG ")) 0 else text.length
    var cursor by rememberSaveable { mutableStateOf(initialCursor) }
    var field by remember { mutableStateOf(TextFieldValue(text, TextRange(cursor.coerceIn(0, text.length)))) }
    val value = if (field.text == text) field else TextFieldValue(text, TextRange(initialCursor))
    androidx.compose.runtime.SideEffect {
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
    val canSendNow = listening || (hasContent && (!busy || queueEnabled))
    val accent = LocalAccent.current
    val focusColor = if (iris) Color(0xFFC6A9FF) else accent.soft
    val link = accent.soft
    val surface = if (LocalReduceTransparency.current) solidColor else containerColor.compositeOver(containerWash)
    var focused by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        secrets?.invoke()
        quote?.invoke()
        // A short landscape window or a tall keyboard must still leave the input and Send reachable.
        if (attachments.isNotEmpty() || (suggestions.isNotEmpty() && !listening)) {
            Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (suggestions.isNotEmpty() && !listening) {
                    SkillSuggestions(suggestions, onPick = ::pickSkill)
                }
                if (attachments.isNotEmpty()) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(horizontal = 4.dp),
                    ) {
                        items(attachments, key = { it.id }) { attachment ->
                            if (attachment.file != null) {
                                FileChip(attachment.file, onRemove = { onRemoveAttachment(attachment) }, onRetry = { onRetryAttachment(attachment) },
                                    onPreview = onPreview?.takeIf { attachment.file.mime.startsWith("video/") }?.let { show -> { show(attachment) } })
                            } else {
                                AttachmentThumb(attachment, onRemove = { onRemoveAttachment(attachment) }, onPreview = onPreview)
                            }
                        }
                    }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val shape = RoundedCornerShape(26.dp)
            Row(
                Modifier.weight(1f)
                    .clip(shape).background(surface)
                    .then(if (focused && !listening) Modifier.border(1.5.dp, focusColor, shape) else Modifier)
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                PlainIconButton(Icons.Rounded.Add, stringResource(R.string.action_add), onClick = onAddClick, iconSize = 23.dp)
                Box(
                    Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (listening && voiceText.isNotBlank()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                voiceText,
                                style = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp),
                                color = Palette.TextPrimary,
                                maxLines = 1,
                                // The newest words matter; let the start of a long sentence scroll away.
                                overflow = TextOverflow.StartEllipsis,
                                modifier = Modifier.weight(1f).padding(vertical = 12.dp),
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
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = Palette.TextPrimary, fontSize = 16.sp),
                            visualTransformation = remember(skillSlugs, link) { SkillTagHighlight(skillSlugs, link) },
                            cursorBrush = SolidColor(focusColor),
                            maxLines = if (queueEnabled) 3 else 5,
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.Sentences,
                                // Gboard can split a tag like $github-pr-workflow when the caret moves.
                                autoCorrectEnabled = if (query != null || SkillTags.ranges(text, skillSlugs).isNotEmpty()) false else null,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .onFocusChanged { focused = it.isFocused }
                                .padding(vertical = 10.dp)
                                .semantics { contentDescription = placeholder }
                                .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier),
                            decorationBox = { inner ->
                                Box {
                                    if (text.isEmpty()) {
                                        Text(
                                            placeholder,
                                            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp),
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
                    listening -> PlainIconButton(Icons.Rounded.Stop, stringResource(R.string.action_stop_listening), onStopListening)
                    busy && queueEnabled && hasContent -> PlainIconButton(Icons.Rounded.Stop, stringResource(R.string.action_stop), onStop, iconSize = 23.dp)
                    !busy && onMicClick != null -> PlainIconButton(Icons.Rounded.MicNone, stringResource(R.string.action_voice), onMicClick, iconSize = 23.dp)
                }
            }
            // While a reply runs and the draft has content, keep Stop inside the field and use the standard Send button outside.
            when {
                canSendNow -> SendActionButton(
                    background = if (iris) focusColor else accent.color,
                    tint = if (iris) Color(0xFF261240) else accent.on,
                    busy = !listening && (busy || queueEnabled),
                    canSteer = !listening && busy && canSteer && onQueue != null,
                    onSend = onSend,
                    onQueue = onQueue ?: onSend,
                )
                busy -> CircleIconButton(Icons.Rounded.Stop, stringResource(R.string.action_stop), accent.color, onStop, size = 52.dp, tint = accent.on)
                onLiveClick != null -> LiveCallButton(onLiveClick)
            }
        }
    }
}

/** Keep the same call affordance on the assistant overlay, which has no toolbar. */
@Composable
internal fun LiveCallButton(onClick: () -> Unit) {
    val ink = LocalAccent.current.soft
    IconButton(onClick = onClick, modifier = Modifier.size(48.dp)) {
        Box(Modifier.size(38.dp).clip(CircleShape)
            .background(Brush.linearGradient(listOf(ink.copy(alpha = .24f), ink.copy(alpha = .08f))))
            .border(1.dp, ink.copy(alpha = .18f), CircleShape), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.Call, stringResource(R.string.chat_voice), tint = ink, modifier = Modifier.size(21.dp))
        }
    }
}

/** Skills matching the `$tag` being typed, above the message; the list scrolls once it holds more than a few. */
@Composable
private fun SkillSuggestions(skills: List<SkillInfo>, onPick: (SkillInfo) -> Unit) {
    val accent = LocalAccent.current
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 158.dp).pane(RoundedCornerShape(22.dp), Palette.ChromeSolid).padding(6.dp)) {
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
 * Standard round Send button. While a reply is running and steering is possible, tapping steers right away and
 * long-pressing opens a styled choice between steering now and queueing after the reply.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SendActionButton(
    background: Color,
    tint: Color,
    busy: Boolean,
    canSteer: Boolean,
    onSend: () -> Unit,
    onQueue: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    LaunchedEffect(canSteer) { if (!canSteer) menu = false }
    val haptics = LocalHapticFeedback.current
    val description = stringResource(
        when {
            canSteer -> R.string.chat_steer
            busy -> R.string.action_queue_description
            else -> R.string.action_send
        },
    )
    val choose = stringResource(R.string.send_choose_mode)
    Box {
        Box(
            Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(background)
                .semantics(mergeDescendants = true) { contentDescription = description }
                .then(
                    if (canSteer) {
                        Modifier.combinedClickable(
                            role = Role.Button,
                            onClick = onSend,
                            onLongClickLabel = choose,
                            onLongClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                menu = true
                            },
                        )
                    } else {
                        Modifier.clickable(role = Role.Button, onClick = onSend)
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.ArrowUpward, contentDescription = null, tint = tint, modifier = Modifier.size(26.dp))
        }
        if (canSteer) {
            GlassDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                SendModeMenuItem(
                    title = stringResource(R.string.chat_steer),
                    detail = stringResource(R.string.send_steer_detail),
                    selected = true,
                    onClick = {
                        menu = false
                        onSend()
                    },
                )
                SendModeMenuItem(
                    title = stringResource(R.string.action_queue),
                    detail = stringResource(R.string.send_queue_detail),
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
fun CircleIconButton(
    icon: ImageVector,
    description: String,
    background: Color,
    onClick: () -> Unit,
    size: Dp = 48.dp,
    tint: Color = Color.White,
) = CircleIconButton(icon, description, SolidColor(background), onClick, size, tint)

/** A round button with a [background] tint or gradient. */
@Composable
fun CircleIconButton(
    icon: ImageVector,
    description: String,
    background: Brush,
    onClick: () -> Unit,
    size: Dp = 48.dp,
    tint: Color = Color.White,
) {
    Box(
        Modifier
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
        val label = stringResource(R.string.media_view)
        val modifier = Modifier.fillMaxSize().pane(shape, Palette.Card)
            .then(if (onPreview == null) Modifier else Modifier.semantics { contentDescription = label }.clickable { onPreview(attachment) })
        when {
            attachment.bitmap != null -> Image(
                attachment.bitmap.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = modifier,
            )
            attachment.uri != null -> {
                val image by rememberImageBitmap(attachment.uri.toString(), maxDimension = 256)
                Box(modifier) {
                    image?.let { Image(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
                }
            }
        }
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .size(40.dp)
                .clip(CircleShape)
                .clickable(onClick = onRemove)
                .padding(6.dp)
                .pane(CircleShape, Palette.MenuSolid),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_remove), tint = Palette.Icon, modifier = Modifier.size(16.dp))
        }
    }
}
