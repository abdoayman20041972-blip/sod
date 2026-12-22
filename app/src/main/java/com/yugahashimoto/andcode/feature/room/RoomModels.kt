package com.yugahashimoto.andcode.feature.room

/**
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

/** Hard, per-room adjustable limits. Defaults are the approved plan values. */
data class RoomPolicy(
    val maxHops: Int = 3,
    val maxTurnsPerUserMessage: Int = 6,
    val turnTimeoutMillis: Long = 10 * 60 * 1000L,
    val approvalTimeoutMillis: Long = 5 * 60 * 1000L,
    val circuitBreakerFailures: Int = 3,
    /** Daily cap on member-initiated turns; 0 means no daily cap configured. */
    val dailyMemberTurnBudget: Int = 0,
    val contextCharBudget: Int = 6_000,
) {
    init {
        require(maxHops >= 0) { "maxHops must not be negative" }
        require(maxTurnsPerUserMessage > 0) { "maxTurnsPerUserMessage must be positive" }
        require(turnTimeoutMillis > 0) { "turnTimeoutMillis must be positive" }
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
