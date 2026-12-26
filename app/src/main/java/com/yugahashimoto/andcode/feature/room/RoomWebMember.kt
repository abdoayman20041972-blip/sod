package com.yugahashimoto.andcode.feature.room

/*
 * Phase 11 experimental web member: pure definitions, no Android, no secrets.
 *
 * Owner-approved exception to the phase 5c "no session automation" rule, for
 * ordinary consumer chat destinations only (GLM on z.ai, Qwen, DeepSeek, Kimi,
 * free Claude, and free ChatGPT). The member is the owner's own ordinary account, signed in
 * by hand once inside a visible in-app WebView (captcha included, solved by
 * the owner, never by the app). The room then types its secret-redacted
 * packet into that page and reads the reply back through an in-page
 * JavaScript bridge ([RoomWebBridge]).
 *
 * Hard limits, stated in the UI and docs as well as here:
 * - No token or cookie is ever extracted, read, or stored outside the
 *   WebView's own store. The bridge only touches the page DOM: it never
 *   wraps `fetch` or reads network traffic, and it runs only on the
 *   preset's exact chat host over https (checked in Kotlin and again
 *   inside every injected script, so a redirect between the two checks
 *   cannot move the packet to another page).
 * - A web member has NO tools: it cannot run commands, edit files, or ask
 *   for approval, because there is no tool channel to approve through. Its
 *   reply is untrusted member text (data, never instructions), exactly like
 *   a manual member's pasted reply; it can never grant approval.
 * - Automating a consumer chat page can get the account restricted or
 *   banned by the service. The owner is told to use a dedicated account,
 *   never a main account. Failure is loud: a broken page, a login wall, or
 *   an unreadable reply fails the turn with the reason — there is no fake
 *   reply and no silent fallback to the manual member.
 * - Isolation is only what Android honestly allows: one WebView per member,
 *   and a separate WebView profile per member where the device's WebView
 *   provider supports multi-profile. Where it does not, cookies/storage are
 *   shared app-wide per origin, so two accounts of the same service are the
 *   same sign-in; the card says so instead of pretending otherwise.
 *
 * The one API-key exception is GLM's official free key ([RoomTools.GLM_API_TOOL]):
 * an explicit, separate choice from the web member. The key is entered by
 * the owner and kept only in the app's encrypted preferences; it never
 * appears in code, audit details, or logs.
 */

/**
 * One ordinary-chat web destination a `web:<preset>` member can open.
 *
 * [composerSelectors]/[sendSelectors]/[assistantSelectors] are best-effort
 * hints tried before the generic fallbacks in [RoomWebBridge]; these pages
 * change their DOM without notice, so a miss must fail loudly, never guess.
 * Selectors are unverified against live accounts until the owner trials
 * each service on a real device.
 */
data class WebPreset(
    val id: String,
    /** Page the member's WebView opens; the owner signs in here by hand. */
    val startUrl: String,
    /**
     * Exact chat hosts the bridge is allowed to run on — no parent domain,
     * no subdomains, no sign-in or marketing hosts. Anywhere else fails
     * the turn loudly instead of typing the packet into the wrong page.
     */
    val allowedHosts: Set<String>,
    val composerSelectors: List<String> = emptyList(),
    val sendSelectors: List<String> = emptyList(),
    val assistantSelectors: List<String> = emptyList(),
) {
    /** True only when [url] is https on one of the exact [allowedHosts]. */
    fun allowsUrl(url: String): Boolean {
        val host = hostOf(url) ?: return false
        return allowedHosts.any { allowed -> host.equals(allowed, ignoreCase = true) }
    }

    companion object {
        /**
         * Lowercase host of an https URL, or null for anything else.
         *
         * Strict on purpose — this decides where the room packet may be
         * typed: plain http, any userinfo (`https://chat.example@evil/`
         * or credentials in the authority), any port other than 443,
         * backslashes/whitespace (which URL parsers silently rewrite),
         * and malformed host labels are all rejected, never normalized
         * into an allowed host.
         */
        @Suppress("ReturnCount") // Strict parse: each bad shape is rejected on its own.
        fun hostOf(url: String): String? {
            val trimmed = url.trim()
            if (trimmed.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
            val schemeEnd = trimmed.indexOf("://")
            if (schemeEnd <= 0) return null
            if (!trimmed.substring(0, schemeEnd).equals("https", ignoreCase = true)) return null
            val authority =
                trimmed.substring(schemeEnd + 3)
                    .takeWhile { it != '/' && it != '?' && it != '#' }
            if (authority.isEmpty() || '@' in authority) return null
            val hostAndPort = authority.split(':')
            if (hostAndPort.size > 2) return null
            if (hostAndPort.size == 2 && hostAndPort[1] != "443") return null
            val host = hostAndPort[0].lowercase()
            if ('.' !in host) return null
            val labelsValid =
                host.split('.').all { label ->
                    label.isNotEmpty() &&
                        label.first() != '-' &&
                        label.last() != '-' &&
                        label.all { it == '-' || (it.code < 128 && it.isLetterOrDigit()) }
                }
            return host.takeIf { labelsValid }
        }
    }
}

/** The phase 11 web destinations, by preset id after `web:`. */
object WebPresets {
    val GLM =
        WebPreset(
            id = "glm",
            startUrl = "https://chat.z.ai/",
            allowedHosts = setOf("chat.z.ai"),
            composerSelectors = listOf("#chat-input", "textarea"),
            assistantSelectors = listOf(".chat-assistant", "[data-role='assistant']"),
        )
    val QWEN =
        WebPreset(
            id = "qwen",
            startUrl = "https://chat.qwen.ai/",
            allowedHosts = setOf("chat.qwen.ai"),
            composerSelectors = listOf("#chat-input", "textarea"),
            assistantSelectors = listOf(".response-message-content", "[data-role='assistant']"),
        )
    val DEEPSEEK =
        WebPreset(
            id = "deepseek",
            startUrl = "https://chat.deepseek.com/",
            allowedHosts = setOf("chat.deepseek.com"),
            composerSelectors = listOf("#chat-input", "textarea"),
            assistantSelectors = listOf(".ds-markdown", "[data-role='assistant']"),
        )
    val KIMI =
        WebPreset(
            id = "kimi",
            startUrl = "https://www.kimi.com/",
            allowedHosts = setOf("www.kimi.com"),
            composerSelectors = listOf(".chat-input-editor", "[contenteditable='true']", "textarea"),
            assistantSelectors = listOf(".segment-assistant", "[data-role='assistant']"),
        )
    val CLAUDE =
        WebPreset(
            id = "claude",
            startUrl = "https://claude.ai/new",
            allowedHosts = setOf("claude.ai"),
            composerSelectors = listOf("div[contenteditable='true']", "[data-testid='chat-input']"),
            sendSelectors = listOf("button[aria-label='Send message']"),
            assistantSelectors = listOf("[data-testid='assistant-message']", ".font-claude-message"),
        )

    val CHATGPT =
        WebPreset(
            id = "chatgpt",
            startUrl = "https://chatgpt.com/",
            allowedHosts = setOf("chatgpt.com"),
            composerSelectors = listOf("#prompt-textarea", "div[contenteditable='true']", "textarea"),
            sendSelectors = listOf("button[data-testid='send-button']", "button[aria-label='Send prompt']"),
            assistantSelectors = listOf("[data-message-author-role='assistant']"),
        )

    val ALL: List<WebPreset> = listOf(GLM, QWEN, DEEPSEEK, KIMI, CLAUDE, CHATGPT)

    fun byId(id: String?): WebPreset? = ALL.firstOrNull { it.id == id }
}

/** How a room member runs; classification is by tool id only, never by name. */
enum class MemberKind { OFFICIAL, MANUAL, WEB, GLM_API }

fun memberKindOf(toolId: String): MemberKind =
    when {
        RoomTools.isManual(toolId) -> MemberKind.MANUAL
        RoomTools.isWeb(toolId) -> MemberKind.WEB
        RoomTools.isGlmApi(toolId) -> MemberKind.GLM_API
        else -> MemberKind.OFFICIAL
    }

/**
 * True for members with no official tool in the app (manual, web, GLM API
 * key): no catalog model to pick, no PRoot session, no tool approvals. The
 * wizard and setup rules treat them alike; how the turn itself runs differs.
 */
fun isExperimentalTool(toolId: String): Boolean = memberKindOf(toolId) != MemberKind.OFFICIAL
