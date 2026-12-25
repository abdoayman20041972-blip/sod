package com.yugahashimoto.andcode.feature.room

/**
 * Deterministic mention routing, parsed by the app and never by a model.
 *
 * Syntax:
 * - `@slug` asks that member; control returns after its answer.
 * - `delegate @slug` / `سلّم لـ @slug` delegates: the member owns the task until
 *   it replies with `[FINAL]`.
 * - `@الكل` / `@all` asks every enabled member, read-only.
 * - Unknown slugs are reported, never guessed. Self-mentions are ignored and
 *   recorded by the engine.
 */
object MentionParser {
    const val ALL_SLUG_AR = "الكل"
    const val ALL_SLUG_EN = "all"
    const val FINAL_MARKER = "[FINAL]"

    // A mention slug: Arabic or Latin letters, digits, '-' and '_'. The '@' must
    // start a token (preceded by start/whitespace) so emails do not route.
    private val MENTION = Regex("""(?:^|\s)@([\p{L}\p{N}_-]+)""")

    private val DELEGATE_PREFIX =
        Regex("""(?i)(delegate|سلّم\s+لـ|سلم\s+لـ|سلّم\s+ل|سلم\s+ل)\s*$""")

    data class ParsedMention(
        val slug: String,
        val kind: HandoffKind,
        val isAll: Boolean,
    )

    data class ParseResult(
        val mentions: List<ParsedMention>,
        val unknownSlugs: List<String>,
    )

    fun parse(
        text: String,
        knownSlugs: Set<String>,
    ): ParseResult {
        // Phase 10: slugs are unique case-insensitively in a room (setup and
        // the engine both enforce it), so a mention typed in another case
        // still routes to that one member — resolved to the member's own
        // canonical slug, never to a different member of the same tool.
        val canonicalByLowercase = knownSlugs.associateBy { it.lowercase() }
        val mentions = mutableListOf<ParsedMention>()
        val unknown = mutableListOf<String>()
        for (match in MENTION.findAll(text)) {
            val typed = match.groupValues[1]
            val isAll = typed == ALL_SLUG_AR || typed.equals(ALL_SLUG_EN, ignoreCase = true)
            val slug = if (isAll) typed else canonicalByLowercase[typed.lowercase()]
            if (slug == null) {
                if (typed !in unknown) unknown += typed
                continue
            }
            val before = text.substring(0, match.range.first)
            val kind =
                if (DELEGATE_PREFIX.containsMatchIn(before)) HandoffKind.DELEGATE else HandoffKind.ASK
            val parsed = ParsedMention(slug = slug, kind = kind, isAll = isAll)
            if (parsed !in mentions) mentions += parsed
        }
        return ParseResult(mentions = mentions, unknownSlugs = unknown)
    }

    fun isFinalReply(text: String): Boolean = text.contains(FINAL_MARKER)

    /**
     * Phase 5f mention completion: the partial slug being typed at [cursor]
     * (the text after the last token-start '@' up to the cursor), or null when
     * the cursor is not inside a mention. An empty string means a bare '@'
     * was just typed. Emails never complete: the '@' must start a token.
     */
    fun completionQuery(
        text: String,
        cursor: Int,
    ): String? {
        val end = cursor.coerceIn(0, text.length)
        var start = end
        while (start > 0 && isSlugChar(text[start - 1])) start--
        if (start == 0 || text[start - 1] != '@') return null
        val at = start - 1
        if (at > 0 && !text[at - 1].isWhitespace()) return null
        return text.substring(start, end)
    }

    /**
     * Replaces the partial mention at [cursor] with `@slug ` and returns the
     * new text plus the cursor position after the inserted space. Returns the
     * input unchanged when the cursor is not inside a mention.
     */
    fun applyCompletion(
        text: String,
        cursor: Int,
        slug: String,
    ): Pair<String, Int> {
        val query = completionQuery(text, cursor) ?: return text to cursor
        val end = cursor.coerceIn(0, text.length)
        val at = end - query.length - 1
        val inserted = "@$slug "
        return text.substring(0, at) + inserted + text.substring(end) to at + inserted.length
    }

    private fun isSlugChar(char: Char): Boolean = char.isLetterOrDigit() || char == '_' || char == '-'
}
