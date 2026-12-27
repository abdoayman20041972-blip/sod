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

/*
 * Two-phase web send, phase two: asynchronous confirmation from Kotlin.
 *
 * The send script clicks exactly once and reports what it saw in that
 * same synchronous tick, but chat pages render asynchronously — the
 * composer may clear, the user block may appear, and generation may
 * start only hundreds of milliseconds (or a full navigation) later.
 * Treating "no evidence in the click tick" as a failed send was both
 * fragile and dangerous: the message often HAD been sent, so a retry
 * would send it twice. Instead the click only dispatches; this tracker
 * then confirms the submission from repeated poll observations, under a
 * deadline, and never lets a reply be imported before confirmation.
 *
 * All turn state lives here in Kotlin, never on the page's `window`:
 * navigation to the new conversation (SPA route change or full reload)
 * destroys page state, which used to lose the assistant-block baseline
 * and fail the poll — or worse, slice a different conversation's blocks
 * by a stale count. The baseline counts, the pre-send URL, and this
 * turn's unique marker are held here and passed into each poll script.
 *
 * Every turn carries a unique marker, `[sod-turn:<uuid>]`, appended to
 * the end of the packet actually typed into the page. The marker is
 * therefore visible in the service conversation as the last line of our
 * user message — that visibility is the price of proof: matching on it
 * (instead of a static first-line snippet shared by every turn) is what
 * lets a later poll tell this turn's rendered message apart from an
 * earlier turn's identical opening, or from an older, longer
 * conversation the owner navigated to while waiting. The marker is
 * checked absent from the page before typing; if it is already there,
 * the send is refused outright rather than risking a false confirmation.
 *
 * Navigation invalidates the counts: a new conversation's block counts
 * say nothing about the old page. After the URL changes, the only proof
 * accepted is our own sent message newly rendered as a user block on
 * the new page (a marker match, which cannot pre-date this turn), and
 * the only reply candidate the poll script may offer is the assistant
 * block anchored after that user block. A bare URL change is not
 * evidence of sending, and neither is a cleared composer on its own —
 * the owner, or the page itself, can clear a composer without this
 * packet ever being submitted. An unverifiable new page fails loudly
 * after a grace period instead of importing whatever reply is there.
 */

/** One poll script run's raw DOM observation; the tracker decides. */
data class WebPollObservation(
    /** Current page URL; compared against the pre-send URL. */
    val href: String,
    /**
     * A composer exists and is empty. Kept in the observation for
     * diagnostics only: a cleared composer alone never confirms a send
     * (the owner or the page can clear it without submitting).
     */
    val composerCleared: Boolean,
    val userCount: Int,
    val assistantCount: Int,
    /**
     * User blocks on this page rendering this turn's unique marker.
     * The marker was verified absent before the send, so any match is
     * this turn's message; an older conversation the owner navigated
     * to reports zero here however many blocks it has.
     */
    val matchedCount: Int,
    /**
     * The candidate was anchored after a marker-matched user block, as
     * opposed to sliced beyond the assistant baseline. An anchored
     * candidate is only importable once the marker has matched;
     * otherwise it may be another conversation's reply.
     */
    val candidateAnchored: Boolean,
    /** A stop/generating control is visible. */
    val generating: Boolean,
    /**
     * Candidate reply text the poll script extracted: beyond the baseline
     * on the original page, or anchored after our user block after
     * navigation. Empty when there is no safe candidate.
     */
    val candidateText: String,
)

/** What one poll observation means for the turn. */
sealed interface WebTurnDecision {
    /** Keep polling; [partialText] may feed the stability tracker. */
    data class Pending(val partialText: String) : WebTurnDecision

    /** Confirmed send and a settled-looking candidate reply. */
    data class Reply(val text: String) : WebTurnDecision

    /** Loud failure; nothing is imported and nothing is re-sent. */
    data class Failed(val reason: String) : WebTurnDecision
}

/**
 * Pre-click baselines for one dispatched web turn, measured by the send
 * script in the click tick and held in Kotlin from then on.
 */
data class WebTurnBaseline(
    /** Assistant blocks on the page before the click. */
    val assistantBaseline: Int,
    /** User blocks on the page before the click. */
    val userBaseline: Int,
    /**
     * User blocks already rendering this turn's unique marker before
     * the click. Must be zero: the marker is generated per turn and the
     * send script refuses to type if it is already on the page, so a
     * non-zero count here means the page is not reporting this turn.
     */
    val matchedCountBefore: Int,
    /** Page URL before the click; any change means navigation. */
    val hrefBefore: String,
    /**
     * This turn's unique marker (`[sod-turn:<uuid>]`), appended to the
     * typed packet and visible as the last line of our user message in
     * the service conversation. Polls match on it to recognize our
     * rendered message — never on a static packet snippet.
     */
    val turnMarker: String,
)

/**
 * Confirmation state for one dispatched web turn. Pure Kotlin with an
 * explicit clock so the deadline and navigation rules are unit-testable
 * without a WebView or a JS engine.
 */
class WebTurnTracker(
    /** Member whose turn this is; trackers are keyed by member, never preset. */
    val memberId: String,
    /** Preset the member sent through; a poll for another preset is refused. */
    val presetId: String,
    /** Pre-click baselines and this turn's unique marker. */
    val baseline: WebTurnBaseline,
    dispatchedAtMillis: Long,
    /** Immediate same-tick evidence on the original page, if any. */
    initiallyConfirmed: Boolean,
    /** The URL had already changed in the click tick. */
    initiallyNavigated: Boolean,
) {
    val assistantBaseline: Int get() = baseline.assistantBaseline
    val userBaseline: Int get() = baseline.userBaseline
    val matchedCountBefore: Int get() = baseline.matchedCountBefore
    val hrefBefore: String get() = baseline.hrefBefore
    val turnMarker: String get() = baseline.turnMarker

    private val confirmDeadlineMillis = dispatchedAtMillis + CONFIRM_TIMEOUT_MILLIS
    private var navigationFirstSeenMillis: Long? =
        dispatchedAtMillis.takeIf { initiallyNavigated }

    /** True once page evidence proves the submission happened. */
    var confirmed: Boolean = initiallyConfirmed && !initiallyNavigated
        private set

    init {
        require(baseline.assistantBaseline >= 0 && baseline.userBaseline >= 0) {
            "web turn baselines must not be negative"
        }
        require(baseline.matchedCountBefore == 0) {
            "the unique turn marker was already present before sending; refusing to track this turn"
        }
        require(baseline.turnMarker.startsWith("[sod-turn:") && baseline.turnMarker.endsWith("]")) {
            "turn marker must be a [sod-turn:<id>] marker"
        }
    }

    /**
     * Feeds one poll observation. Confirmation evidence on the original
     * page: a new user/assistant block beyond the baselines, or
     * generation started (the send script refused to click while a
     * previous reply was generating, so generation now is new). A
     * cleared composer is deliberately NOT evidence on its own: the
     * owner or the page can clear it without this packet being
     * submitted, so it never confirms a turn by itself. After
     * navigation only a match on this turn's unique marker confirms —
     * counts and composer state on a different page prove nothing, and
     * an older, longer conversation the owner opened while waiting
     * reports a zero marker count however settled its reply looks.
     */
    @Suppress("ReturnCount", "CyclomaticComplexMethod") // Each state decides explicitly; no fallthrough import.
    fun observe(
        observation: WebPollObservation,
        nowMillis: Long,
    ): WebTurnDecision {
        val navigated = observation.href != hrefBefore
        if (navigated && navigationFirstSeenMillis == null) {
            navigationFirstSeenMillis = nowMillis
        }
        // The marker is unique to this turn and was verified absent
        // before the send, so a match is this turn's rendered message
        // wherever it appears — no count comparison is needed, and the
        // reset counts of a navigated-to conversation cannot veto it.
        val freshMatched = observation.matchedCount > matchedCountBefore
        if (!confirmed) {
            val pageEvidence =
                observation.userCount > userBaseline ||
                    observation.assistantCount > assistantBaseline ||
                    observation.generating
            val evidence = freshMatched || (!navigated && pageEvidence)
            if (evidence) {
                confirmed = true
            } else if (nowMillis > confirmDeadlineMillis) {
                return WebTurnDecision.Failed(
                    "sending was not confirmed by the page within " +
                        "${CONFIRM_TIMEOUT_MILLIS / 1000} seconds: no user message, " +
                        "reply, or generation appeared; check the page before " +
                        "retrying so the message is not sent twice",
                )
            } else {
                return WebTurnDecision.Pending("")
            }
        }
        if (navigated && !freshMatched) {
            // Confirmed on the old page, then the page moved (or it moved
            // before confirmation and our message has not rendered yet).
            // Give the new page a grace period to show our user block;
            // never fall back to slicing its blocks by the old baseline.
            val graceDeadline = (navigationFirstSeenMillis ?: nowMillis) + NAVIGATION_GRACE_MILLIS
            return if (nowMillis > graceDeadline) {
                WebTurnDecision.Failed(
                    "the page navigated after sending and the sent message could " +
                        "not be verified on the new page; refusing to import a reply",
                )
            } else {
                WebTurnDecision.Pending("")
            }
        }
        if (!navigated && !freshMatched && observation.assistantCount < assistantBaseline) {
            return WebTurnDecision.Failed(
                "the conversation changed since sending; " +
                    "refusing to import a reply from another conversation",
            )
        }
        // Defense in depth against a stale anchored candidate: even if a
        // script offered the assistant block after some other user block,
        // it is not this turn's reply until the unique marker matched.
        // A baseline-sliced candidate needs no anchor and is unaffected.
        val candidate =
            if (observation.candidateAnchored && !freshMatched) {
                ""
            } else {
                observation.candidateText.trim()
            }
        return if (observation.generating || candidate.isEmpty()) {
            WebTurnDecision.Pending(candidate)
        } else {
            WebTurnDecision.Reply(candidate)
        }
    }

    companion object {
        /** How long polls may take to prove the click actually submitted. */
        const val CONFIRM_TIMEOUT_MILLIS: Long = 60_000L

        /** How long a navigated page may take to render our user block. */
        const val NAVIGATION_GRACE_MILLIS: Long = 60_000L

        /**
         * The unique marker for one turn, appended to the end of the
         * packet actually typed into the page, so it is visible in the
         * service conversation as the last line of our user message.
         * [turnId] must be unique per turn (the bridge passes a fresh
         * UUID); polls match on the whole marker, never on packet text
         * that repeats across turns.
         */
        fun turnMarker(turnId: String): String = "[sod-turn:$turnId]"
    }
}
