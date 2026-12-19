package nl.bartvandermeeren.dudan.ui.components

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import nl.bartvandermeeren.dudan.ui.openui.openExternalUrl
import androidx.compose.ui.text.withLink

// Links are references within the current connection. Never put the server, title or credentials on the clipboard.
internal object ThreadLinks {
    private const val PREFIX = "dudan://threads/"
    private const val ID = "[a-zA-Z0-9_-]{1,256}"
    private val id = Regex(ID)
    private val inline = Regex("""(?<![\w:/=])$PREFIX($ID)(?=$|\s|[)\]}>"'»”’]|[.,;:!?]+(?=$|\s|[)\]}>"'»”’]))""")

    fun url(session: String): String? = if (id.matches(session)) PREFIX + session else null
    fun target(url: String): String? = url.removePrefix(PREFIX).takeIf { url.startsWith(PREFIX) && id.matches(it) }
    fun matches(text: String) = inline.findAll(text)
}

internal fun chatLinks(follow: (String) -> Unit, onFailure: () -> Unit) = object : UriHandler {
    override fun openUri(uri: String) {
        val target = ThreadLinks.target(uri)
        if (target != null) follow(target) else if (!openExternalUrl(uri)) onFailure()
    }
}

internal val LocalThreadTitles = compositionLocalOf<Map<String, String>> { emptyMap() }

internal fun threadText(text: String, link: Color, titles: Map<String, String>): AnnotatedString = buildAnnotatedString {
    var start = 0
    for (match in ThreadLinks.matches(text)) {
        append(text.substring(start, match.range.first))
        val style = TextLinkStyles(SpanStyle(color = link, textDecoration = TextDecoration.Underline))
        withLink(LinkAnnotation.Url(match.value, style)) {
            append(titles[match.groupValues[1]]?.takeIf { it.isNotBlank() } ?: match.value)
        }
        start = match.range.last + 1
    }
    append(text.substring(start))
}
