package nl.bartvandermeeren.dudan.ui.openui

import java.awt.Desktop
import java.net.URI
import java.net.URLDecoder

internal fun externalUri(url: String): URI? {
    val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
    return when (uri.scheme?.lowercase()) {
        "http", "https", "mailto", "tel", "geo", "sms" -> uri
        "obsidian" -> uri.takeIf { it.isNoteLink() }
        else -> null
    }
}

// Only open a named note within a vault. Never forward commands, absolute paths or extra options.
private fun URI.isNoteLink(): Boolean {
    if (rawAuthority != "open" || rawPath != "" || rawFragment != null) return false
    val fields = rawQuery?.split('&') ?: return false
    if (fields.size != 2) return false
    val values = fields.associate {
        it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', ""), Charsets.UTF_8)
    }
    val vault = values["vault"] ?: return false
    val file = values["file"] ?: return false
    fun safeSegment(part: String) = part.isNotBlank() && part.trim() !in setOf(".", "..") &&
        part.none { it.isISOControl() || it in """\/:*?"<>|&%""" || it == '\uFFFD' }
    val name = file.substringAfterLast('/')
    if ('.' in name && !name.endsWith(".md", ignoreCase = true)) return false
    return safeSegment(vault) && file.split('/').all(::safeSegment)
}

fun openExternalUrl(url: String): Boolean {
    val uri = externalUri(url) ?: return false
    return runCatching {
        val desktop = Desktop.getDesktop()
        if (uri.scheme.equals("mailto", ignoreCase = true)) desktop.mail(uri) else desktop.browse(uri)
    }.isSuccess
}
