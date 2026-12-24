package com.yugahashimoto.andcode.core.security

/**
 * Scrubs common credential/token shapes out of free-form text before it reaches a log line, crash
 * report, room transcript, context packet, or any other place that can outlive the process -
 * error messages surfaced by a provider or CLI can otherwise echo back the secret that caused
 * them, and a room member can print a credential that must never cross to another member.
 *
 * This is a best-effort, pattern-based scrub, not a guarantee that every possible credential shape
 * is caught: an unlabeled key, or a provider key format not covered by [PATTERNS], can still slip
 * through. Prefer not to put a provider's raw error text into a message that reaches a log or crash
 * report in the first place; treat this as defense in depth, not the only safeguard. See
 * `PRIVACY.md` for how this limitation is disclosed to users.
 *
 * Phase 5f: [redactWithReport] also reports how many secrets of which kinds were scrubbed, so the
 * room can warn before sending and audit the redaction (count and kinds only - never the secret,
 * never the surrounding text).
 */
object SecretRedaction {
    /** The shape a scrubbed secret matched; safe to log, show, and audit. */
    enum class SecretKind {
        PRIVATE_KEY,
        JWT,
        BEARER,
        AUTHORIZATION,
        COOKIE,
        API_KEY,
        GITHUB_TOKEN,
        GITLAB_TOKEN,
        GOOGLE_API_KEY,
        GOOGLE_OAUTH_TOKEN,
        SLACK_TOKEN,
        AWS_ACCESS_KEY,
        TELEGRAM_BOT_TOKEN,
        CREDENTIAL_ASSIGNMENT,
        PROSE_CREDENTIAL,
        URL_CREDENTIAL,
        URL_QUERY,
    }

    /** Result of [redactWithReport]: the scrubbed text plus counts per [SecretKind]. */
    data class RedactionReport(
        val text: String,
        val countsByKind: Map<SecretKind, Int>,
    ) {
        val totalCount: Int get() = countsByKind.values.sum()

        val hasSecrets: Boolean get() = totalCount > 0

        /** Stable, secret-free summary such as `API_KEY×2,JWT×1`; empty when nothing matched. */
        fun kindsSummary(): String =
            countsByKind.entries
                .sortedBy { it.key.name }
                .joinToString(",") { (kind, count) -> "${kind.name}×$count" }
    }

    private data class Pattern(
        val kind: SecretKind,
        val regex: Regex,
        val replacement: String,
    )

    // Order matters: whole-block and strongly-shaped secrets first, then labelled
    // assignments, then prose, then URLs. Every replacement is idempotent - running
    // the scrub over its own output matches nothing, so counts never double-report.
    private val PATTERNS =
        listOf(
            // PEM private-key blocks, whole block including the base64 body. A block
            // truncated before its END line is scrubbed to the end of the text: what
            // follows a dangling BEGIN is key material until proven otherwise.
            Pattern(
                SecretKind.PRIVATE_KEY,
                Regex(
                    "-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?" +
                        "(?:-----END [A-Z ]*PRIVATE KEY-----|\\z)",
                ),
                "<redacted private key>",
            ),
            // JSON Web Tokens: header.payload.signature, header base64url for {"alg":...}.
            Pattern(
                SecretKind.JWT,
                Regex("\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\b"),
                "<redacted>",
            ),
            Pattern(
                SecretKind.BEARER,
                Regex("(?i)bearer\\s+(?!<redacted>)[A-Za-z0-9._~+/-]{8,}=*"),
                "Bearer <redacted>",
            ),
            // Matches the scheme *and* the credential after it, so `Authorization: Basic <base64>`
            // cannot leave the Base64 blob behind after only the scheme word is consumed.
            Pattern(
                SecretKind.AUTHORIZATION,
                Regex("(?i)\\bauthorization\\s*[:=]\\s*(?!<redacted>)[^\\s,;}]+(?:\\s+[^\\s,;}]+)?"),
                "authorization=<redacted>",
            ),
            // The whole Cookie line, not just the first pair: `a=1; session=...` would otherwise
            // keep the session cookie in the clear.
            Pattern(
                SecretKind.COOKIE,
                Regex("(?i)\\bcookie\\s*[:=]\\s*(?!<redacted>(?:\\s|\\z))[^\\r\\n]*"),
                "cookie=<redacted>",
            ),
            Pattern(SecretKind.API_KEY, Regex("sk-ant-[A-Za-z0-9_-]{10,}"), "sk-ant-<redacted>"),
            // Covers plain OpenAI-style keys (sk-<random>) as well as the newer, hyphenated
            // sk-proj-/sk-svcacct-/sk-admin- project-scoped key formats, which a body limited to
            // [A-Za-z0-9] would otherwise leave almost entirely unredacted.
            Pattern(SecretKind.API_KEY, Regex("sk-[A-Za-z0-9_-]{10,}"), "sk-<redacted>"),
            Pattern(SecretKind.GITHUB_TOKEN, Regex("gh[pousr]_[A-Za-z0-9]{20,}"), "gh_<redacted>"),
            // Fine-grained GitHub personal access tokens use a different prefix and may contain
            // underscores in the body, so the classic gh[pousr]_ pattern above cannot catch them.
            Pattern(
                SecretKind.GITHUB_TOKEN,
                Regex("github_pat_[A-Za-z0-9_]{20,}"),
                "github_pat_<redacted>",
            ),
            Pattern(SecretKind.GITLAB_TOKEN, Regex("glpat-[A-Za-z0-9_-]{20,}"), "glpat-<redacted>"),
            // Google API keys (AIza...) and OAuth access tokens (ya29....).
            Pattern(SecretKind.GOOGLE_API_KEY, Regex("AIza[0-9A-Za-z_-]{30,}"), "AIza<redacted>"),
            Pattern(
                SecretKind.GOOGLE_OAUTH_TOKEN,
                Regex("ya29\\.[0-9A-Za-z_-]{10,}"),
                "ya29.<redacted>",
            ),
            // Slack bot/user/app tokens.
            Pattern(
                SecretKind.SLACK_TOKEN,
                Regex("xox[baprs]-[0-9A-Za-z-]{10,}"),
                "xox-<redacted>",
            ),
            Pattern(SecretKind.SLACK_TOKEN, Regex("xapp-[0-9A-Za-z-]{10,}"), "xapp-<redacted>"),
            // AWS access key ids (long-term AKIA, temporary ASIA).
            Pattern(SecretKind.AWS_ACCESS_KEY, Regex("\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b"), "<redacted>"),
            // Telegram bot tokens: <bot id>:<35-char secret>.
            Pattern(
                SecretKind.TELEGRAM_BOT_TOKEN,
                Regex("\\b\\d{8,10}:[A-Za-z0-9_-]{30,}\\b"),
                "<redacted>",
            ),
            // Any `key=value` / `"key": "value"` shape whose key names a credential. The key prefix
            // allows `_`/`-` so env-style names (`ANTHROPIC_API_KEY`, `refresh_token`) match despite
            // the `\b` boundary an underscore would otherwise break, and the optional quotes cover
            // quoted JSON keys (`{"api_key":"..."}`) that the old unquoted patterns missed.
            Pattern(
                SecretKind.CREDENTIAL_ASSIGNMENT,
                Regex(
                    "(?i)[A-Za-z0-9_-]*(?:api[_-]?key|access[_-]?token|refresh[_-]?token|auth[_-]?token|" +
                        "client[_-]?secret|private[_-]?key|secret|token|password|passwd|pwd|otp)" +
                        "[\"']?\\s*[:=]\\s*[\"']?(?!<redacted>)[^\\s,;}\"']+",
                ),
                "<redacted>",
            ),
            // Prose credentials, English: "the password is hunter2", "my api key: abc...".
            // A separator (is/:/=) is required and common non-secret continuations are
            // excluded, so "the token is expired" stays readable.
            Pattern(
                SecretKind.PROSE_CREDENTIAL,
                Regex(
                    "(?i)\\b(password|passwd|passphrase|api[ _-]?key|access token|auth token|" +
                        "secret key|private key|verification code|one[- ]time code|otp|token|secret)" +
                        "(\\s+(?:for|of)\\s+\\S+)?\\s*(?:is|:|=|—|-)\\s*[\"']?" +
                        "(?!(?:<redacted>|expired|invalid|missing|required|wrong|incorrect|empty|" +
                        "not|the|a|an|none|null|unknown|revoked|changed|reset)\\b)" +
                        "[^\\s,;}\"']{4,}",
                ),
                "$1=<redacted>",
            ),
            // Prose credentials, Arabic: «كلمة السر هي ...», «التوكن: ...», «رمز التحقق هو ...».
            Pattern(
                SecretKind.PROSE_CREDENTIAL,
                Regex(
                    "(كلمة\\s+السر|كلمة\\s+المرور|الباسورد|رمز\\s+التحقق|كود\\s+التحقق|" +
                        "التوكن|المفتاح\\s+السري|السر)" +
                        "\\s*(?:هي|هو|:|=|—|-)\\s*[\"']?" +
                        "(?!(?:<redacted>|منتهي|منتهية|غير|خاطئ|خاطئة|مفقود|مطلوب|فارغ)\\b)" +
                        "[^\\s,;}\"\'،]{4,}",
                ),
                "$1=<redacted>",
            ),
            // URL userinfo (`https://user:pass@host/...`) has to be stripped before the query rule,
            // which otherwise leaves the credentials sitting in front of the host.
            Pattern(
                SecretKind.URL_CREDENTIAL,
                Regex("(https?://)[^/@\\s:]+:[^/@\\s]+@"),
                "$1<redacted>@",
            ),
            // Any http(s) URL with a query string, even one not routed through redactUrlQuery()
            // explicitly - the query is where an OAuth code/state/token parameter would live.
            Pattern(
                SecretKind.URL_QUERY,
                Regex("(https?://[^\\s?#]+)\\?(?!<redacted>(?:\\s|\\z))[^\\s]*"),
                "$1?<redacted>",
            ),
        )

    /**
     * Replaces anything that looks like a credential with a fixed placeholder and reports
     * how many of each kind were replaced. Best-effort: see the class doc comment above.
     */
    fun redactWithReport(text: String): RedactionReport {
        var current = text
        val counts = mutableMapOf<SecretKind, Int>()
        for (pattern in PATTERNS) {
            val matches = pattern.regex.findAll(current).count()
            if (matches > 0) {
                counts[pattern.kind] = (counts[pattern.kind] ?: 0) + matches
                current = pattern.regex.replace(current, pattern.replacement)
            }
        }
        return RedactionReport(current, counts)
    }

    /**
     * Replaces anything that looks like a credential with a fixed placeholder. Best-effort: see the
     * class doc comment above.
     */
    fun redact(text: String): String = redactWithReport(text).text

    /** True when [text] contains anything [redactWithReport] would scrub. */
    fun hasSecret(text: String): Boolean = redactWithReport(text).hasSecrets

    /**
     * Drops everything after `?` or `#`, which is where an OAuth `code`, `state`, or `token` query
     * parameter would live, keeping only the scheme, host, and path for diagnostics.
     */
    fun redactUrlQuery(url: String): String = url.substringBefore('?').substringBefore('#')
}
