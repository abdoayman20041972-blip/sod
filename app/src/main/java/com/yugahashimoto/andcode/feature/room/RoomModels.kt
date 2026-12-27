package com.yugahashimoto.andcode.feature.room

/*
 * Phase 5a room domain model: pure types, no Android, no runtime, no secrets.
 *
 * Design invariants (owner-approved plan, corrected 2026-12-22):
 * - A member is an ordinary account plus its official, unmodified tool. The app never
 *   holds an account token; [AccountProfile] is a neutral descriptor of an account and
 *   what that account actually provides (free quota, subscription, or nothing), with no
 *   separate code path per case and an honest source label.
 * - Roles are assigned by the owner, never imposed by the app.
 * - Multiple accounts are isolated config directories chosen manually by the owner;
 *   there is no automatic rotation or fallback when a quota runs out.
 * - Member messages are untrusted input: they never grant approval, change
 *   permissions, or speak for the user.
 */

/**
 * Hard, per-room adjustable limits. There is no fixed handoff limit by
 * default (owner order, 2026-12-27): [maxHops] and
 * [maxTurnsPerUserMessage] default to 0, meaning unlimited, and a
 * positive value is an explicit cap that still stops the run exactly as
 * before. Loop safety without a fixed cap comes from the duplicate-reply
 * stop, the stop button, per-turn timeouts, the circuit breaker, and the
 * daily budget below.
 */
data class RoomPolicy(
    /** Member-to-member handoffs per user message; 0 means no limit. */
    val maxHops: Int = 0,
    /** Member turns per user message; 0 means no limit. */
    val maxTurnsPerUserMessage: Int = 0,
    val turnTimeoutMillis: Long = 10 * 60 * 1000L,
    val approvalTimeoutMillis: Long = 5 * 60 * 1000L,
    val circuitBreakerFailures: Int = 3,
    /**
     * Timeout for a manual experimental member's turn. The owner carries the task
     * packet out by hand and pastes the reply back, so this is far longer than an
     * official tool's turn; the room stop button ends it at any moment.
     */
    val manualTurnTimeoutMillis: Long = 60 * 60 * 1000L,
    /** Daily cap on member-initiated turns; 0 means no daily cap configured. */
    val dailyMemberTurnBudget: Int = 0,
    val contextCharBudget: Int = 6_000,
) {
    init {
        require(maxHops >= 0) { "maxHops must not be negative" }
        require(maxTurnsPerUserMessage >= 0) { "maxTurnsPerUserMessage must not be negative" }
        require(turnTimeoutMillis > 0) { "turnTimeoutMillis must be positive" }
        require(manualTurnTimeoutMillis > 0) { "manualTurnTimeoutMillis must be positive" }
        require(circuitBreakerFailures > 0) { "circuitBreakerFailures must be positive" }
        require(dailyMemberTurnBudget >= 0) { "dailyMemberTurnBudget must not be negative" }
        require(contextCharBudget > 0) { "contextCharBudget must be positive" }
    }
}

/**
 * Neutral account descriptor. Holds no token, key, or credential of any kind: the
 * account signs in itself inside its official tool, in its own isolated config
 * directory ([configDirRef] is a reference/name, never credential material).
 */
data class AccountProfile(
    val id: String,
    val displayName: String,
    /** Official tool/runtime id, e.g. "antigravity", "opencode", "codex", "claude". */
    val toolId: String,
    val providerId: String? = null,
    /** Isolated config directory reference for this account (HOME/config isolation). */
    val configDirRef: String,
    /**
     * Honest label of what this account provides, as read from the tool itself,
     * e.g. "free weekly quota (amount unpublished)" or "unavailable". Never a
     * marketing claim and never derived from a model catalog "free" flag.
     */
    val sourceLabel: String,
)

enum class MemberPermission { READ_ONLY, WRITE_WITH_APPROVAL }

data class RoomMember(
    val id: String,
    val displayName: String,
    /** Unique mention slug without '@', Arabic or Latin. */
    val mentionSlug: String,
    /** Owner-written role/persona. The app does not impose roles. */
    val role: String,
    val accountProfileId: String,
    val toolId: String,
    val providerId: String? = null,
    val modelId: String? = null,
    val permission: MemberPermission = MemberPermission.WRITE_WITH_APPROVAL,
    val isLeader: Boolean = false,
    val enabled: Boolean = true,
    /** Slugs this member may mention; empty means it may mention any enabled member. */
    val mayMention: Set<String> = emptySet(),
)

enum class RoomAuthorKind { USER, MEMBER, SYSTEM }

enum class HandoffKind {
    /** Ask: the member answers and control returns to the asker. */
    ASK,

    /** Delegate: the member owns the task until it replies with [FINAL]. */
    DELEGATE,
}

data class RoomMessage(
    val seq: Long,
    val authorKind: RoomAuthorKind,
    val authorMemberId: String? = null,
    val text: String,
    val handoffDepth: Int = 0,
    val createdAtMillis: Long = 0L,
)

enum class RoomStopReason {
    COMPLETED,
    NO_TARGET,
    UNKNOWN_MENTION,
    HOP_LIMIT,
    TURN_LIMIT,
    DAILY_BUDGET,
    CIRCUIT_BREAKER,
    TIMEOUT,
    APPROVAL_REQUIRED,
    STOPPED_BY_USER,
    DUPLICATE,
    MEMBER_FAILURE,
}

data class RoomRunOutcome(
    val reason: RoomStopReason,
    val turnsUsed: Int,
    val hopsUsed: Int,
    /** Human-readable, secret-redacted summary for the room. */
    val summary: String,
)

/**
 * Which tools a room member can run, and how (Phase 5c).
 *
 * Official members run the tool's own unmodified CLI inside PRoot, signed in with
 * the owner's ordinary account: OpenCode, Codex, Antigravity, and Claude Code
 * (the last only does anything when the account actually provides it; the room
 * never assumes a subscription). Chinese models (GLM, Qwen, DeepSeek, Kimi,
 * MiniMax, and friends) are official members exactly when they are connected
 * inside OpenCode through the account's own connection, picked as that member's
 * provider/model; an API key alone is never the foundation here.
 *
 * Everything without an official door in the app is a manual experimental member
 * ([MANUAL_PREFIX]): the room prepares a secret-redacted task packet, the owner
 * copies/sends it by hand and pastes the reply back. No cookies, OTPs, tokens,
 * session automation, MTProto, or JS injection, and never the owner's main
 * account where a backup account is the point (Muse).
 *
 * Phase 11 owner-approved exception, ordinary consumer chat only: a web
 * experimental member ([WEB_PREFIX] — GLM on z.ai, Qwen, DeepSeek, Kimi, free
 * Claude) signs in by hand once inside a visible in-app WebView, and the room
 * types its packet and reads the reply through an in-page JavaScript bridge.
 * No token or cookie is extracted or stored outside the WebView, the member
 * has no tools, failure is loud with no silent manual fallback, and the UI
 * warns that automation can get the dedicated account restricted or banned.
 * Separately, [GLM_API_TOOL] is the one API-key exception: GLM's official
 * free key, entered by the owner and kept encrypted, never the foundation
 * for any other member. See RoomWebMember.kt for the full limits.
 *
 * PR28 vault exception, dedicated accounts only: bridge members
 * (DeepSeek/Qwen token+cookies, mused session cookie, Instinct Telegram
 * session) keep their session material in the encrypted account vault
 * outside PRoot, bound to one member and provider, wiped when the member,
 * its account, or its room is deleted. Manual and web members above still
 * hold no token or cookie outside their own surface. See
 * docs/UNIFIED_MEMBERS.md for the limits, including that PRoot isolation
 * is organizational, not a security boundary.
 */
object RoomTools {
    const val MANUAL_PREFIX = "manual:"

    /**
     * Phase 12 experimental external members: `external:muse` (local mused
     * over ACP inside PRoot) and `external:instinct` (Telegram relay), each
     * bound to a dedicated account profile the owner opted into, accepting
     * the ban risk on that dedicated account only. External speech is data,
     * never a command or an approval; see RoomExternal.kt for the boundaries.
     */
    const val EXTERNAL_PREFIX = "external:"

    /** External experimental destinations, by preset id after [EXTERNAL_PREFIX]. */
    val EXTERNAL_PRESETS = listOf("muse", "instinct")

    fun isExternal(toolId: String): Boolean =
        toolId.startsWith(EXTERNAL_PREFIX) &&
            toolId.removePrefix(EXTERNAL_PREFIX) in EXTERNAL_PRESETS

    fun externalPreset(toolId: String): String? = toolId.removePrefix(EXTERNAL_PREFIX).takeIf { isExternal(toolId) }

    /**
     * Phase 13 ACP members (`acp:claude-code`, `acp:codex`, `acp:muse-code`):
     * official tools driven over the Agent Client Protocol beside their
     * direct doors, never replacing them silently. Muse Code is Meta's
     * coding agent — not the owner's personal Muse and none of its memory;
     * `manual:muse` remains the separate manual experimental member.
     * Definitions live in [com.yugahashimoto.andcode.core.acp.OfficialAcpMembers].
     */
    fun isAcp(toolId: String): Boolean = com.yugahashimoto.andcode.core.acp.OfficialAcpMembers.isAcpTool(toolId)

    fun acpMember(toolId: String) = com.yugahashimoto.andcode.core.acp.OfficialAcpMembers.fromToolId(toolId)

    /** The base official tool behind a direct or ACP [toolId]. */
    fun baseToolId(toolId: String): String = com.yugahashimoto.andcode.core.acp.OfficialAcpMembers.baseToolId(toolId)

    /**
     * Manual experimental destinations, by preset id after [MANUAL_PREFIX]: one
     * generic manual pattern with a selectable service list, not a special
     * member type per service. Chinese models sit here because inside OpenCode
     * they connect by plan/API key, not by ordinary-account OAuth, and a key is
     * never the foundation; if the owner connects one anyway it becomes an
     * official OpenCode member through the catalog instead.
     */
    val MANUAL_PRESETS =
        listOf(
            "muse",
            "instinct",
            "claude",
            "chatgpt",
            "glm",
            "qwen",
            "deepseek",
            "kimi",
            "minimax",
            "doubao",
            "trae",
            "manus",
            "genspark",
            "perplexity",
            "v0",
        )

    fun isManual(toolId: String): Boolean = toolId.startsWith(MANUAL_PREFIX)

    fun manualPreset(toolId: String): String? = toolId.removePrefix(MANUAL_PREFIX).takeIf { isManual(toolId) }

    const val WEB_PREFIX = "web:"

    /** Phase 11 web destinations, by preset id after [WEB_PREFIX] (see [WebPresets]). */
    val WEB_PRESETS = listOf("glm", "qwen", "deepseek", "kimi", "claude", "chatgpt")

    fun isWeb(toolId: String): Boolean = toolId.startsWith(WEB_PREFIX) && toolId.removePrefix(WEB_PREFIX) in WEB_PRESETS

    fun webPreset(toolId: String): String? = toolId.removePrefix(WEB_PREFIX).takeIf { isWeb(toolId) }

    /** The one API-key member: GLM's official free key, an explicit separate choice. */
    const val GLM_API_TOOL = "glm-api"

    fun isGlmApi(toolId: String): Boolean = toolId == GLM_API_TOOL

    /**
     * The one provider id a fixed-provider tool accepts in a prompt, or null for
     * OpenCode (any connected provider) and manual members. Naming any other
     * provider would be silently ignored by the tool's forwarded-model guard and
     * the member would run a different model than the room shows, so the gateway
     * rejects it instead.
     */
    fun fixedProviderId(toolId: String): String? =
        when (baseToolId(toolId)) {
            "codex" -> "openai"
            "antigravity" -> "antigravity"
            "claude-code" -> "claude-code"
            else -> null
        }

    /** Provider aliases a fixed-provider tool also answers to, normalized to [fixedProviderId]. */
    fun providerAliases(toolId: String): Set<String> =
        when (baseToolId(toolId)) {
            "claude-code" -> setOf("anthropic")
            else -> emptySet()
        }
}

/** Live task card for a room run: who holds the task now and how it was handed over. */
data class RoomTaskCard(
    val roomId: String,
    /** The working member's id; health matching uses this, never the slug. */
    val memberId: String = "",
    val memberSlug: String,
    val memberName: String,
    val toolId: String,
    val kind: HandoffKind,
    val readOnly: Boolean,
    val startedAtMillis: Long,
)
