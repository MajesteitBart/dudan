package nl.bartvandermeeren.dudan.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.inputText
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.data.ChatSecret
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.components.pane
import nl.bartvandermeeren.dudan.ui.theme.LocalAccent
import nl.bartvandermeeren.dudan.ui.theme.Palette

@Composable
internal fun SecretChips(names: List<String>, onRemove: (String) -> Unit) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(names, key = { it }) { name ->
            Row(
                Modifier.pane(RoundedCornerShape(24.dp), Palette.Card, Palette.Hairline).padding(start = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.Lock, null, tint = LocalAccent.current.soft, modifier = Modifier.size(17.dp))
                Text(name, Modifier.widthIn(max = 164.dp), style = MaterialTheme.typography.labelLarge,
                    color = Palette.TextPrimary, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                PlainIconButton(Icons.Rounded.Close, stringResource(R.string.secret_remove, name), { onRemove(name) }, iconSize = 17.dp)
            }
        }
    }
}

@Composable
internal fun SecretDialog(draft: SecretDraft?, onDismiss: () -> Unit, onAttach: (ChatSecret) -> Unit) {
    // Construct directly. rememberTextFieldState saves text across process recreation.
    val value = remember { TextFieldState() }
    DisposableEffect(value) { onDispose { value.edit { replace(0, length, "") } } }
    var name by remember { mutableStateOf("") }
    var rejected by remember { mutableStateOf(false) }
    var rejectedName by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val transform = remember {
        InputTransformation {
            rejected = false
            if (originalText.isEmpty()) {
                SecretDraft.pastedName(asCharSequence().toString(), name)?.let { label ->
                    if (draft?.containsValue(label) != true) {
                        name = label
                        rejectedName = false
                        replace(0, label.length + 1, "")
                    }
                }
            }
            if (length > 4096 || asCharSequence().any { it == '\r' || it == '\n' || it == '\u0000' }) {
                revertAllChanges()
                rejected = true
            }
        }
    }
    val valid = ChatSecret.validValue(value.text.toString())
    val problem = when {
        rejected || (value.text.isNotEmpty() && !valid) -> R.string.secret_value_error
        rejectedName || (name.isNotEmpty() && !ChatSecret.validName(name)) -> R.string.secret_name_error
        name in draft?.names.orEmpty() -> R.string.secret_duplicate
        valid && (name.contains(value.text) || draft?.names.orEmpty().any { it.contains(value.text) }) -> R.string.secret_public_error
        else -> null
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        containerColor = Palette.SheetSolid,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Outlined.Lock, null, tint = LocalAccent.current.soft)
                Text(stringResource(R.string.secret_add), color = Palette.TextPrimary)
            }
        },
        text = {
            val valueLabel = stringResource(R.string.secret_value)
            LaunchedEffect(focus) { focus.requestFocus() }
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.secret_detail), color = Palette.TextSecondary)
                Text(valueLabel, style = MaterialTheme.typography.labelLarge, color = Palette.TextPrimary)
                BasicSecureTextField(
                    state = value,
                    textObfuscationMode = TextObfuscationMode.Hidden,
                    inputTransformation = transform,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Next,
                    ),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = Palette.TextPrimary),
                    cursorBrush = SolidColor(LocalAccent.current.soft),
                    modifier = Modifier.fillMaxWidth().testTag("secret-value").focusRequester(focus)
                        .onFocusChanged { focused = it.isFocused }
                        .semantics {
                            contentDescription = valueLabel
                            // Compose otherwise also publishes the underlying text as InputText.
                            val mask = AnnotatedString("\u2022".repeat(value.text.length))
                            inputText = mask
                            editableText = mask
                        }
                        .pane(RoundedCornerShape(12.dp), Palette.Card, if (focused) LocalAccent.current.soft else Palette.TextSecondary)
                        .padding(16.dp),
                )
                Text(stringResource(R.string.secret_paste), color = Palette.TextSecondary, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = name,
                    onValueChange = { next ->
                        rejectedName = next.length > 48 || next.any { it !in 'A'..'Z' && it !in '0'..'9' && it != '_' } ||
                            draft?.containsValue(next) == true || (valid && next.contains(value.text))
                        if (!rejectedName) name = next
                    },
                    label = { Text(stringResource(R.string.secret_name)) },
                    placeholder = { Text("API_TOKEN") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().testTag("secret-name"),
                )
                if (problem != null) Text(stringResource(problem), color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            Button(
                enabled = valid && name.isNotEmpty() && problem == null,
                onClick = { onAttach(ChatSecret(name, value.text.toString())) },
            ) { Text(stringResource(R.string.secret_attach)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
