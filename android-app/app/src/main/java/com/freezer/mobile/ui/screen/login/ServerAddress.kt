package com.freezer.mobile.ui.screen.login

/**
 * Splits a stored server address into the scheme plus the "host:port" the user edits.
 *
 * WHY THIS EXISTS: typing `http://` on a phone means hitting the symbol page for `:`, `/`, `/`
 * - three characters that are painful with gloves on, and a single wrong one produces an
 * address the app cannot parse. The scheme is therefore a CHOICE (see [ServerScheme]), and the
 * text field only ever holds `192.168.1.50:8362`, which is all digits, dots and one colon on the
 * number row.
 *
 * Anything that is not a scheme prefix is kept verbatim in the host part, so a paste of a full
 * URL still works: the scheme is lifted off and the rest preserved.
 */
object ServerAddress {

    /** Schemes offered in the picker. Plain http first: the lab server has no TLS. */
    val schemes: List<String> = listOf("http://", "https://")

    /** `"https://a.example:8443/"` -> `("https://", "a.example:8443")`. */
    fun split(raw: String): Pair<String, String> {
        val text = raw.trim()
        if (text.isEmpty()) return defaults().first to ""
        val scheme = schemes.firstOrNull { text.startsWith(it, ignoreCase = true) }
            ?: return defaults().first to stripTrailingSlashes(text)
        val host = text.substring(scheme.length)
        return scheme.lowercase() to stripTrailingSlashes(host)
    }

    /**
     * Joins the picker's scheme to the typed host.
     *
     * Tolerates a partial scheme in the host (someone pastes `http://x` with the picker already
     * on `http://`), and tolerates stray slashes, because those are what a paste produces.
     *
     * The scheme is stripped BEFORE the extra characters are cleaned. Doing it the other way
     * round - sanitize first - turns a pasted `http://10.0.0.7:9000` into `http:10.0.0.7:9000`,
     * which no longer matches any scheme prefix and survives as a broken host.
     */
    fun join(scheme: String, host: String): String {
        var rest = host.trim()
        schemes.forEach { candidate ->
            if (rest.startsWith(candidate, ignoreCase = true)) {
                rest = rest.substring(candidate.length)
            }
        }
        rest = sanitizeHost(rest).trimStart('/').trimEnd('/')
        if (rest.isEmpty()) return ""
        return scheme + rest
    }

    /**
     * Cleans a host the user is TYPING.
     *
     * Only whitespace is removed here. A slash is left in place on purpose: deleting it
     * keystroke-by-keystroke destroys a pasted `http://host` before [join] gets the chance to
     * recognise the scheme, and the leftover `http:host` is worse than what the user pasted.
     * [join] removes the slashes once the scheme has been identified.
     */
    fun sanitizeHost(input: String): String = input.replace(" ", "")

    private fun stripTrailingSlashes(text: String): String = text.trimEnd('/')

    private fun defaults(): Pair<String, String> = schemes.first() to ""
}
