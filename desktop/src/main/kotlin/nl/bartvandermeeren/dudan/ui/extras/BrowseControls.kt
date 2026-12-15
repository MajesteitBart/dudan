package nl.bartvandermeeren.dudan.ui.extras

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.components.glass
import nl.bartvandermeeren.dudan.ui.components.pane
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun BrowseSearch(
    query: String,
    hint: String,
    focusRequester: FocusRequester? = null,
    inset: Dp = 16.dp,
    submit: () -> Unit = {},
    change: (String) -> Unit,
) {
    val focus = LocalFocusManager.current
    BasicTextField(
        value = query,
        onValueChange = change,
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus(); submit() }),
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = Palette.TextPrimary),
        cursorBrush = SolidColor(LocalAccent.current.soft),
        modifier = Modifier.fillMaxWidth().padding(horizontal = inset, vertical = 4.dp)
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Enter) {
                    focus.clearFocus()
                    submit()
                    true
                } else false
            }
            .glass(CircleShape).heightIn(min = 50.dp)
            .semantics { if (query.isNotEmpty()) contentDescription = hint },
        decorationBox = { inner ->
            Row(Modifier.padding(start = 16.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Search, null, tint = Palette.TextSecondary, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f)) {
                    if (query.isEmpty()) Text(
                        hint,
                        color = Palette.TextSecondary,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    inner()
                }
                if (query.isNotEmpty()) PlainIconButton(
                    Icons.Rounded.Close,
                    stringResource(Res.string.browse_clear),
                    size = 44.dp,
                    onClick = { change("") },
                )
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BrowseFilters(labels: List<StringResource>, selected: Int, inset: Dp = 16.dp, change: (Int) -> Unit) {
    val focus = LocalFocusManager.current
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = inset, vertical = 4.dp).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        labels.forEachIndexed { index, label ->
            val active = selected == index
            val shape = if (active) Modifier.pane(CircleShape, LocalAccent.current.soft.copy(alpha = 0.14f)) else Modifier.clip(CircleShape)
            Box(
                shape.selectable(active, role = Role.Tab) { focus.clearFocus(); change(index) }
                    .heightIn(min = 44.dp).padding(horizontal = 11.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    stringResource(label),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (active) LocalAccent.current.soft else Palette.TextSecondary,
                )
            }
        }
    }
}

@Composable
internal fun BrowseFailure(message: StringResource = Res.string.browse_load_error, retry: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 6.dp)) {
        Text(stringResource(message), style = MaterialTheme.typography.bodyMedium, color = Palette.TextPrimary)
        TextButton(onClick = retry, modifier = Modifier.heightIn(min = 44.dp)) { Text(stringResource(Res.string.action_retry)) }
    }
}

@Composable
internal fun BrowsePager(index: Int, count: Int, pick: (Int) -> Unit) {
    if (count < 2 || index < 0) return
    val colors = IconButtonDefaults.iconButtonColors(
        contentColor = Palette.Icon,
        disabledContentColor = Palette.Icon.copy(alpha = 0.35f),
    )
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        IconButton(onClick = { pick(index - 1) }, enabled = index > 0, colors = colors) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, stringResource(Res.string.browse_previous))
        }
        Text(
            stringResource(Res.string.browse_position, index + 1, count),
            Modifier.padding(horizontal = 12.dp),
            color = Palette.TextSecondary,
            style = MaterialTheme.typography.labelLarge,
        )
        IconButton(onClick = { pick(index + 1) }, enabled = index < count - 1, colors = colors) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, stringResource(Res.string.browse_next))
        }
    }
}
