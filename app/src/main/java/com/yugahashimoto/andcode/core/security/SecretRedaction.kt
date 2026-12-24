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
 *
 * Phase 6 widens the net and the boundaries it guards: a literal known-secret layer (values the
 * app already holds, passed in for the check only and never stored or logged here), more provider
 * shapes, credential headers and CLI flags, quoted/multi-word assignments, connection strings for
 * any scheme, webhook URLs, seed phrases, URL fragments, and a conservative high-entropy pass.
 * Every crossing uses it: room packets/replies/manual clipboard/audit export, session handoff
 * between agents, notifications, diagnostics/crash export, agent-invoked clipboard/share, and
 * dynamic log lines via [logMessage].
 *
 * Explicit limit, stated in the UI as well: this is defense in depth, not a wall. A secret that
 * is split, re-encoded, photographed, or paraphrased can still pass; an agent that can read a
 * credential from disk can leak it in a shape no pattern sees. What this stops is the accidental
 * plain-text leak, and it makes a deliberate one visible in the audit trail.
 */
object SecretRedaction {
    /** The shape a scrubbed secret matched; safe to log, show, and audit. */
    enum class SecretKind {
        KNOWN_SECRET,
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
        PROVIDER_TOKEN,
        CREDENTIAL_ASSIGNMENT,
        PROSE_CREDENTIAL,
        URL_CREDENTIAL,
        URL_QUERY,
        HIGH_ENTROPY,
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
                    "-----BEGIN [A-Z ]*PRIVATE KEY(?: BLOCK)?-----[\\s\\S]*?" +
                        "(?:-----END [A-Z ]*PRIVATE KEY(?: BLOCK)?-----|\\z)",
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
            // Credential headers other than Authorization/Cookie: x-api-key and friends carry
            // the secret as the whole header value.
            Pattern(
                SecretKind.AUTHORIZATION,
                Regex(
                    "(?i)\\b(?:x-api-key|api-key|x-auth-token|x-access-token|private-token|" +
                        "proxy-authorization)\\s*[:=]\\s*(?!<redacted>)[^\\s,;}]+",
                ),
                "authorization=<redacted>",
            ),
            // Strongly-shaped provider tokens (phase 6): the prefix is the tell, the body is
            // long and opaque. Curated to prefixes that do not occur in ordinary identifiers.
            Pattern(
                SecretKind.PROVIDER_TOKEN,
                Regex(
                    "\\b(?:hf_[A-Za-z0-9]{20,}|gsk_[A-Za-z0-9]{20,}|xai-[A-Za-z0-9_-]{20,}|" +
                        "pplx-[A-Za-z0-9]{20,}|r8_[A-Za-z0-9]{20,}|npm_[A-Za-z0-9]{20,}|" +
                        "pypi-[A-Za-z0-9_-]{20,}|dop_v1_[a-f0-9]{32,}|sbp_[a-f0-9]{20,}|" +
                        "lin_api_[A-Za-z0-9]{20,}|ntn_[A-Za-z0-9]{20,}|" +
                        "shpat_[a-fA-F0-9]{20,}|shppa_[a-fA-F0-9]{20,}|" +
                        "sq0atp-[A-Za-z0-9_-]{20,}|dp\\.(?:pt|st|sa)\\.[A-Za-z0-9_-]{20,}|" +
                        "hvs\\.[A-Za-z0-9_-]{20,}|AGE-SECRET-KEY-1[A-Z0-9]{20,}|" +
                        "secret_[A-Za-z0-9]{30,})\\b",
                ),
                "<redacted>",
            ),
            // Stripe-style keys and webhook signing secrets.
            Pattern(
                SecretKind.PROVIDER_TOKEN,
                Regex("\\b(?:(?:sk|rk)_(?:live|test)_[A-Za-z0-9]{16,}|whsec_[A-Za-z0-9]{16,})\\b"),
                "<redacted>",
            ),
            // SendGrid keys: SG.<id>.<secret>.
            Pattern(
                SecretKind.PROVIDER_TOKEN,
                Regex("\\bSG\\.[A-Za-z0-9_-]{16,}\\.[A-Za-z0-9_-]{16,}\\b"),
                "<redacted>",
            ),
            // Webhook URLs carry the credential in the path, where the query rule cannot see it.
            Pattern(
                SecretKind.PROVIDER_TOKEN,
                Regex("https://discord(?:app)?\\.com/api/webhooks/\\d+/[A-Za-z0-9_-]+"),
                "https://discord.com/api/webhooks/<redacted>",
            ),
            Pattern(
                SecretKind.PROVIDER_TOKEN,
                Regex("https://hooks\\.slack\\.com/services/[A-Za-z0-9/]+"),
                "https://hooks.slack.com/services/<redacted>",
            ),
            // CLI flags: `--api-key value` / `--token=value`. The separator requirement keeps
            // `--token-count` and `--passwordless` readable.
            Pattern(
                SecretKind.CREDENTIAL_ASSIGNMENT,
                Regex(
                    "(?i)--(?:api[-_]?key|access[-_]?token|auth[-_]?token|client[-_]?secret|" +
                        "token|password|passwd|secret)(?:=|\\s+)(?!<redacted>)[^\\s,;}]+",
                ),
                "<redacted>",
            ),
            // Seed / recovery phrases: a labelled run of 12+ lowercase words. Unlabelled word
            // lists are ordinary prose and are left alone.
            Pattern(
                SecretKind.PROSE_CREDENTIAL,
                Regex(
                    "(?i)\\b(seed phrase|mnemonic(?: phrase)?|recovery phrase)" +
                        "\\s*(?:is|:|=)\\s*(?:[a-z]{3,}\\s+){11}[a-z]{3,}",
                ),
                "$1=<redacted>",
            ),
            // Quoted credential assignments, whole quoted value including spaces
            // (`password="two words"`, JSON `"private_key": "-----BEGIN...\\n..."`, and the
            // backslash-escaped JSON that shows up inside log lines).
            Pattern(
                SecretKind.CREDENTIAL_ASSIGNMENT,
                Regex(
                    "(?i)[A-Za-z0-9_-]*(?:api[_-]?key|access[_-]?token|refresh[_-]?token|" +
                        "auth[_-]?token|client[_-]?secret|private[_-]?key(?:[_-]?id)?|" +
                        "account[_-]?key|shared[_-]?access[_-]?signature|connection[_-]?string|" +
                        "database[_-]?url|secret|token|password|passwd|pwd|otp)" +
                        "[\\\\\"']?\\s*[:=]\\s*(?:\\\\?\"[^\"\\r\\n]+\\\\?\"|'[^'\\r\\n]+')",
                ),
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
                        "client[_-]?secret|private[_-]?key(?:[_-]?id)?|account[_-]?key|" +
                        "shared[_-]?access[_-]?signature|connection[_-]?string|database[_-]?url|" +
                        "secret|token|password|passwd|pwd|otp)" +
                        "[\"']?\\s*[:=]\\s*[\"']?(?!<redacted>)[^\\s,;}\"']+",
                ),
                "<redacted>",
            ),
            // Prose credentials, English: "the password is hunter2", "my api key: abc...".
            // A separator (is/:/=/spaced hyphen) is required; a bare hyphen would eat
            // identifiers like `--token-count`. and common non-secret continuations are
            // excluded, so "the token is expired" stays readable.
            Pattern(
                SecretKind.PROSE_CREDENTIAL,
                Regex(
                    "(?i)\\b(password|passwd|passphrase|api[ _-]?key|access token|auth token|" +
                        "secret key|private key|verification code|one[- ]time code|otp|token|secret)" +
                        "(\\s+(?:for|of)\\s+\\S+)?\\s*(?:is|:|=|—|\\s-\\s)\\s*[\"']?" +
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
                        "\\s*(?:هي|هو|:|=|—|\\s-\\s)\\s*[\"']?" +
                        "(?!(?:<redacted>|منتهي|منتهية|غير|خاطئ|خاطئة|مفقود|مطلوب|فارغ)\\b)" +
                        "[^\\s,;}\"\'،]{4,}",
                ),
                "$1=<redacted>",
            ),
            // URL userinfo (`https://user:pass@host/...`, and equally
            // `postgres://user:pass@host/db`, `redis://:pass@host`, `amqp://...`) has to be
            // stripped before the query rule, which otherwise leaves the credentials sitting
            // in front of the host. Any scheme: connection strings are credentials too.
            Pattern(
                SecretKind.URL_CREDENTIAL,
                Regex("([a-z][a-z0-9+.-]*://)[^/@\\s:]*:[^/@\\s]+@"),
                "$1<redacted>@",
            ),
            // Any http(s) URL with a query string, even one not routed through redactUrlQuery()
            // explicitly - the query is where an OAuth code/state/token parameter would live.
            Pattern(
                SecretKind.URL_QUERY,
                Regex("(https?://[^\\s?#]+)\\?(?!<redacted>(?:\\s|\\z))[^\\s]*"),
                "$1?<redacted>",
            ),
            // OAuth implicit-flow fragments (`https://app/callback#access_token=...`): a fragment
            // carrying `key=value` pairs is scrubbed; a plain `#section` anchor stays readable.
            Pattern(
                SecretKind.URL_QUERY,
                Regex("(https?://[^\\s#]+)#(?=[^\\s]*=)[^\\s]*"),
                "$1#<redacted>",
            ),
        )

    /**
     * Replaces anything that looks like a credential with a fixed placeholder and reports
     * how many of each kind were replaced. Best-effort: see the class doc comment above.
     */
    fun redactWithReport(
        text: String,
        knownSecrets: Collection<String> = emptyList(),
    ): RedactionReport {
        var current = text
        val counts = mutableMapOf<SecretKind, Int>()
        // Layer 1 (phase 6): literal values the app already holds. Strongest layer - it does
        // not guess at shapes. Values are used for the check only: never stored, never logged,
        // and only the count/kind leaves this function. Short values are skipped so a PIN or a
        // common word cannot nuke ordinary text. The percent-encoded form is scrubbed too,
        // since a known secret most often leaks inside a URL.
        val literals =
            knownSecrets
                .filter { it.length >= MIN_KNOWN_SECRET_CHARS }
                .flatMap { secret ->
                    listOf(
                        secret,
                        percentEncoded(secret, uppercaseHex = true),
                        percentEncoded(secret, uppercaseHex = false),
                    )
                }
                .distinct()
                .sortedByDescending { it.length }
        for (literal in literals) {
            val occurrences = current.split(literal).size - 1
            if (occurrences > 0) {
                counts[SecretKind.KNOWN_SECRET] =
                    (counts[SecretKind.KNOWN_SECRET] ?: 0) + occurrences
                current = current.replace(literal, "<redacted>")
            }
        }
        for (pattern in PATTERNS) {
            val matches = pattern.regex.findAll(current).count()
            if (matches > 0) {
                counts[pattern.kind] = (counts[pattern.kind] ?: 0) + matches
                current = pattern.regex.replace(current, pattern.replacement)
            }
        }
        val entropy = redactHighEntropy(current)
        if (entropy.second > 0) {
            counts[SecretKind.HIGH_ENTROPY] = entropy.second
            current = entropy.first
        }
        return RedactionReport(current, counts)
    }

    private const val MIN_KNOWN_SECRET_CHARS = 8

    private fun percentEncoded(
        value: String,
        uppercaseHex: Boolean,
    ): String =
        buildString {
            for (byte in value.toByteArray(Charsets.UTF_8)) {
                val unsigned = byte.toInt() and 0xFF
                val char = unsigned.toChar()
                if (unsigned < 128 && (char.isLetterOrDigit() || char in "-._~")) {
                    append(char)
                } else {
                    val hex = "%02x".format(unsigned)
                    append('%').append(if (uppercaseHex) hex.uppercase() else hex)
                }
            }
        }

    // Conservative high-entropy pass (phase 6): a single opaque token of 48+ chars mixing
    // lower, upper, and digits with real entropy. Pure hex (git SHAs, digests), UUIDs (shorter,
    // and hyphen-split), long camelCase identifiers (no digit), and repeated patterns survive.
    private val HIGH_ENTROPY_CANDIDATE =
        Regex("(?<![A-Za-z0-9+/=_-])[A-Za-z0-9+/=_-]{48,}(?![A-Za-z0-9+/=_-])")

    private fun redactHighEntropy(text: String): Pair<String, Int> {
        var count = 0
        val scrubbed =
            HIGH_ENTROPY_CANDIDATE.replace(text) { match ->
                val token = match.value
                if (isHighEntropy(token)) {
                    count++
                    "<redacted>"
                } else {
                    token
                }
            }
        return scrubbed to count
    }

    private fun isHighEntropy(token: String): Boolean {
        val shaped =
            !token.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } &&
                token.any { it.isLowerCase() } &&
                token.any { it.isUpperCase() } &&
                token.any { it.isDigit() }
        val frequencies = token.groupingBy { it }.eachCount()
        val entropy =
            frequencies.values.sumOf { occurrences ->
                val probability = occurrences.toDouble() / token.length
                -probability * (kotlin.math.ln(probability) / kotlin.math.ln(2.0))
            }
        return shaped && frequencies.size >= 20 && entropy >= 4.0
    }

    /**
     * One bounded, secret-redacted log line (phase 6). Dynamic text and throwables must go
     * through here instead of `Log.w(tag, message, error)`: Android prints a throwable's message
     * verbatim, and provider/CLI errors routinely echo the credential that caused them. Only the
     * error class and its redacted message survive - no stack frames, no raw text.
     */
    fun logMessage(
        message: String,
        error: Throwable? = null,
    ): String {
        val base = redact(message)
        val withError =
            if (error == null) {
                base
            } else {
                val detail = error.message?.let(::redact)?.takeIf(String::isNotBlank)
                if (detail == null) {
                    "$base [${error.javaClass.simpleName}]"
                } else {
                    "$base [${error.javaClass.simpleName}: $detail]"
                }
            }
        return withError.take(MAX_LOG_CHARS)
    }

    private const val MAX_LOG_CHARS = 1_000

    /**
     * Replaces anything that looks like a credential with a fixed placeholder. Best-effort: see the
     * class doc comment above.
     */
    fun redact(
        text: String,
        knownSecrets: Collection<String> = emptyList(),
    ): String = redactWithReport(text, knownSecrets).text

    /** True when [text] contains anything [redactWithReport] would scrub. */
    fun hasSecret(text: String): Boolean = redactWithReport(text).hasSecrets

    /**
     * Drops everything after `?` or `#`, which is where an OAuth `code`, `state`, or `token` query
     * parameter would live, keeping only the scheme, host, and path for diagnostics.
     */
    fun redactUrlQuery(url: String): String = url.substringBefore('?').substringBefore('#')
}
