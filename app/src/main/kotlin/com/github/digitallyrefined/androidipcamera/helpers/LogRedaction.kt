package com.github.digitallyrefined.androidipcamera.helpers

/**
 * Removes secrets from app log lines before they are kept in memory or saved. It is pattern
 * based, so it errs on the side of removing too much: a lost detail in a diagnostic line is
 * cheap, a leaked password is not.
 *
 * The input is at most [AppLogStore.MAX_REDACTION_INPUT_CHARS] characters and no pattern has an
 * alternation inside a repeated group, so nothing backtracks catastrophically. The URL and key=value
 * rules start at a fixed marker rather than at every word start, so even a hostile line is scanned
 * in milliseconds on the thread that logs it.
 */
internal object LogRedaction {
    /** Order matters: whole-line rules first, so a later rule never sees half of a header value. */
    private val REDACTION_RULES: List<Pair<Regex, String>> = listOf(
        // TLS keys and certificates; a block cut off before its END line is removed to the end.
        Regex("""-----BEGIN [A-Z0-9 ]+-----.*?(?:-----END [A-Z0-9 ]+-----|$)""") to "[PEM block removed]",
        // Authorization header values, to the end of the line, also as a quoted JSON key.
        Regex("""(?i)\b((?:proxy-)?authorization["']?\s*[:=]\s*)\S.*""") to "\$1***",
        // Digest parameter lists: username, nonce, response and cnonce.
        Regex("""(?i)\bdigest\s+\w+\s*=.*""") to "Digest ***",
        // Inline Basic and Bearer credentials, in any case and of any length: a short or lowercase
        // token is still a credential. Prose such as "basic mode" loses its next word, which is fine.
        Regex("""(?i)\b(Basic|Bearer)\s+[A-Za-z0-9+/=._~-]+""") to "\$1 ***",
        // URL user info. Greedy to the last @ before the host, so a password containing @ is
        // removed whole. The two URL rules start at "://" rather than at the scheme: the scheme
        // stays untouched either way, and scanning a scheme from every word start made a long
        // "a.a.a..." line quadratic.
        Regex("""://[^\s/?#]*@""") to "://***@",
        // Every URL query string: NVRs put tokens in them.
        Regex("""(://[^\s?#]*)\?[^\s#]*""") to "\$1?***",
        // key=value and "key":"value" pairs whose key names a secret, e.g. ftp_password=... The match
        // starts at the secret word, not at the start of the key: a `\b[\w.-]*` lead-in would only be
        // put back unchanged, and it made a 4,000-character line such as "a.a.a..." take half a
        // second to scan. A quoted value runs past escaped quotes, and one with no closing quote is
        // hidden to the end of the line. The quoted forms repeat a group only once per escape, with
        // possessive quantifiers, so they never backtrack.
        Regex(
            """(?i)((?:password|passwd|passphrase|pass|pwd|secret|token|api[_-]?key|access[_-]?key|private[_-]?key|""" +
                """session[_-]?id|signature|credentials?)["']?\s*[=:]\s*)""" +
                """("[^"\\]*+(?:\\.[^"\\]*+)*+"?|'[^'\\]*+(?:\\.[^'\\]*+)*+'?|[^\s&,;]+)"""
        ) to "\$1***",
    )

    /** [text] with credentials, tokens, URL user info and queries, and PEM blocks replaced by placeholders. */
    fun redactedText(text: String): String {
        var result = text
        for ((pattern, replacement) in REDACTION_RULES) result = pattern.replace(result, replacement)
        return result
    }
}
