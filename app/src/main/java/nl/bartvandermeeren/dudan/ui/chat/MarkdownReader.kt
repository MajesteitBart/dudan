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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.data.AttachmentMarkdown
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.OutboundAttachment
import nl.bartvandermeeren.dudan.ui.components.Markdown
import nl.bartvandermeeren.dudan.ui.theme.Palette

@Composable
internal fun MarkdownReader(api: HermesApi, file: OutboundAttachment, messageId: String, onClose: () -> Unit) {
    val cite = LocalCite.current
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val context = LocalContext.current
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
                    IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, stringResource(R.string.action_close)) }
                }
                HorizontalDivider(color = Palette.Hairline)
                key(api, file, retry) {
                    var content by remember { mutableStateOf<AttachmentMarkdown?>(null) }
                    var problem by remember { mutableStateOf<Int?>(null) }
                    LaunchedEffect(Unit) {
                        try {
                            if (file.size <= AttachmentMarkdown.MAX_BYTES) {
                                content = withVerifiedFile(context, api, file) { AttachmentMarkdown.read(it) }
                            }
                            if (content == null) problem = R.string.attachment_unsupported
                            else if (content?.document?.firstChild == null) problem = R.string.attachment_empty
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            problem = problemFor(e, R.string.attachment_unavailable)
                        }
                    }
                    val page = content
                    val error = problem
                    when {
                        error != null -> Column(Modifier.padding(20.dp)) {
                            Text(stringResource(error))
                            if (error == R.string.attachment_unavailable) {
                                TextButton(onClick = { retry++ }) { Text(stringResource(R.string.action_retry)) }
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
