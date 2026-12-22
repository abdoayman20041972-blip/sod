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
        val mentions = mutableListOf<ParsedMention>()
        val unknown = mutableListOf<String>()
        for (match in MENTION.findAll(text)) {
            val slug = match.groupValues[1]
            val isAll = slug == ALL_SLUG_AR || slug.equals(ALL_SLUG_EN, ignoreCase = true)
            if (!isAll && slug !in knownSlugs) {
                if (slug !in unknown) unknown += slug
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
}
