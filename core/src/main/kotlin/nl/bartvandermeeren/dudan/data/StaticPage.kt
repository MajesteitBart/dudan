package nl.bartvandermeeren.dudan.data

/** Untrusted HTML made ready to be looked at: a policy in front of it that allows its own styles and embedded pictures and nothing else. */
object StaticPage {
    const val MAX_BYTES = 4L * 1024 * 1024
    private const val POLICY = "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'; img-src data:; font-src data:; " +
        "form-action 'none'; frame-src 'none'; base-uri 'none'\">"
    private val doctype = Regex("^\\s*(?:<!--.*?-->\\s*)*<!doctype[^>]*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    /** The first policy counts and later ones can only add to it, so it goes before anything the page says itself. */
    fun of(bytes: ByteArray): String {
        val html = bytes.decodeToString()
        val start = doctype.find(html)?.range?.last?.plus(1) ?: 0
        return html.substring(0, start) + POLICY + html.substring(start)
    }
}
