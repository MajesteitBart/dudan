package nl.bartvandermeeren.dudan.ui.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import nl.bartvandermeeren.dudan.data.AttachmentMarkdown
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.OutboundAttachment
import nl.bartvandermeeren.dudan.desktop.res.*
import nl.bartvandermeeren.dudan.ui.components.Markdown
import nl.bartvandermeeren.dudan.ui.components.Overlay
import nl.bartvandermeeren.dudan.ui.theme.Palette
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun MarkdownReader(api: HermesApi, file: OutboundAttachment, messageId: String, onClose: () -> Unit) {
    val cite = LocalCite.current
    val profile = LocalProfileDir.current
    Overlay(onDismiss = onClose) {
        // A draft may have keyboard focus behind this in-window overlay.
        val focus = LocalFocusManager.current
        LaunchedEffect(Unit) { focus.clearFocus() }
        var retry by remember { mutableIntStateOf(0) }
        Surface(
            modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
            shape = RoundedCornerShape(20.dp), color = Palette.Surface, contentColor = Palette.TextPrimary,
        ) {
            Column {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(file.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                        maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, stringResource(Res.string.action_close)) }
                }
                HorizontalDivider(color = Palette.Hairline)
                key(api, file, retry) {
                    var content by remember { mutableStateOf<AttachmentMarkdown?>(null) }
                    var problem by remember { mutableStateOf<StringResource?>(null) }
                    LaunchedEffect(Unit) {
                        try {
                            if (file.size <= AttachmentMarkdown.MAX_BYTES) {
                                content = withVerifiedFile(profile, api, file) { AttachmentMarkdown.read(it) }
                            }
                            if (content == null) problem = Res.string.attachment_unsupported
                            else if (content?.document?.firstChild == null) problem = Res.string.attachment_empty
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            problem = problemFor(e, Res.string.attachment_unavailable)
                        }
                    }
                    val page = content
                    val error = problem
                    when {
                        error != null -> Column(Modifier.padding(20.dp)) {
                            Text(stringResource(error))
                            if (error == Res.string.attachment_unavailable) {
                                TextButton(onClick = { retry++ }) { Text(stringResource(Res.string.action_retry)) }
                            }
                        }
                        page == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        else -> CompositionLocalProvider(LocalCite provides { selection ->
                            onClose()
                            cite?.invoke(selection.copy(fileName = file.name))
                        }) {
                            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
                                QuoteSelection(messageId, page.visible, markdown = false) { Markdown(page.document) }
                            }
                        }
                    }
                }
            }
        }
    }
}
