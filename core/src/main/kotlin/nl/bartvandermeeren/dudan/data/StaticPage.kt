package nl.bartvandermeeren.dudan.data

/** Untrusted HTML made ready to be looked at: a policy in front of it that allows its own styles and embedded pictures and nothing else. */
object StaticPage {
    const val MAX_BYTES = 4L * 1024 * 1024
    private const val POLICY = "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'; img-src data:; font-src data:; " +
        "form-action 'none'; frame-src 'none'; base-uri 'none'\">"

    // Set standards mode and the policy before any untrusted markup. HTML ignores later doctypes.
    fun of(bytes: ByteArray): String = "<!doctype html>" + POLICY + bytes.decodeToString().removePrefix("\uFEFF")
}
