package nl.bartvandermeeren.dudan.ui.chat

import android.annotation.SuppressLint
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.io.ByteArrayInputStream
import kotlinx.coroutines.CancellationException
import nl.bartvandermeeren.dudan.R
import nl.bartvandermeeren.dudan.data.HermesApi
import nl.bartvandermeeren.dudan.data.OutboundAttachment
import nl.bartvandermeeren.dudan.data.StaticPage
import nl.bartvandermeeren.dudan.ui.components.PlainIconButton
import nl.bartvandermeeren.dudan.ui.theme.Palette

/** A page the agent returned, as it looks. It opens on a tap only, from the bytes that were checked. */
@Composable
internal fun PageReader(api: HermesApi, file: OutboundAttachment, onClose: () -> Unit) {
    val context = LocalContext.current
    var page by remember(file) { mutableStateOf<String?>(null) }
    var problem by remember(file) { mutableStateOf<Int?>(null) }
    LaunchedEffect(api, file) {
        try {
            page = withVerifiedFile(context, api, file) { StaticPage.of(it.readBytes()) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            problem = problemFor(e, R.string.attachment_unavailable)
        }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = Palette.Background, contentColor = Palette.TextPrimary) {
            Column(Modifier.systemBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(file.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                        Text(stringResource(R.string.page_still), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
                    }
                    PlainIconButton(Icons.Rounded.Close, stringResource(R.string.action_close), onClick = onClose, iconSize = 22.dp)
                }
                HorizontalDivider(color = Palette.Hairline)
                val html = page
                val error = problem
                when {
                    error != null -> Text(stringResource(error), Modifier.padding(20.dp))
                    html == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    else -> StaticPageView(html, Modifier.fillMaxSize())
                }
            }
        }
    }
}

/**
 * Draws untrusted HTML with everything that acts switched off. Scripts don't run, no request leaves the view
 * (not for pictures, frames, styles or a redirect), it can't read files or content, it keeps nothing, and a link
 * or form goes nowhere. The app gives it no bridge. Android draws it in its own sandboxed process.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun StaticPageView(html: String, modifier: Modifier) = AndroidView(
    factory = { context ->
        WebView(context).apply {
            settings.apply {
                javaScriptEnabled = false
                domStorageEnabled = false
                @Suppress("DEPRECATION")
                databaseEnabled = false
                allowFileAccess = false
                allowContentAccess = false
                blockNetworkLoads = true
                blockNetworkImage = true
                setGeolocationEnabled(false)
                mediaPlaybackRequiresUserGesture = true
                cacheMode = WebSettings.LOAD_NO_CACHE
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = true
                displayZoomControls = false
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    // The page itself comes from the memory of this app, as data. Whatever it asks for gets nothing.
                    if (request.isForMainFrame && request.url.scheme == "data") null
                    else WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
            }
            // Without a base address the page has no origin of its own, and relative links lead nowhere.
            loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
        }
    },
    onRelease = { it.destroy() },
    modifier = modifier,
)
