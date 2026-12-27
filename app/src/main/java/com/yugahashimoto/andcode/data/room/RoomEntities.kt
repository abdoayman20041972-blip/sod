package com.yugahashimoto.andcode.data.room

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Phase 5a persistence for group rooms, in a database separate from the agent
 * session database. No entity here ever holds a token, key, or credential:
 * an account profile is a neutral descriptor, and each account signs in itself
 * inside its official tool.
 */

@Entity(tableName = "rooms")
data class RoomEntity(
    @PrimaryKey val id: String,
    val title: String,
    val workspacePath: String,
    val state: String,
    val summary: String = "",
    /** Coordinator handoff limit; 0 means unlimited (owner order 2026-12-27). */
    val maxHops: Int = 0,
    /** Coordinator turn limit per owner message; 0 means unlimited. */
    val maxTurnsPerUserMessage: Int = 0,
    val turnTimeoutMillis: Long = 10 * 60 * 1000L,
    val approvalTimeoutMillis: Long = 5 * 60 * 1000L,
    val dailyMemberTurnBudget: Int = 0,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
)

@Entity(tableName = "account_profiles")
data class AccountProfileEntity(
    @PrimaryKey val id: String,
    val displayName: String,
    val toolId: String,
    val providerId: String? = null,
    /** Reference to the account's isolated config directory; never credential material. */
    val configDirRef: String,
    /** Honest label of what the account provides, e.g. "free quota (amount unpublished)". */
    val sourceLabel: String,
)

@Entity(
    tableName = "room_members",
    indices = [Index(value = ["roomId", "mentionSlug"], unique = true)],
)
data class MemberEntity(
    @PrimaryKey val id: String,
    val roomId: String,
    val displayName: String,
    val mentionSlug: String,
    /** Owner-written role/persona. */
    val role: String,
    val accountProfileId: String,
    val toolId: String,
    val providerId: String? = null,
    val modelId: String? = null,
    val permission: String,
    val isLeader: Boolean = false,
    val enabled: Boolean = true,
    val lastSeenSeq: Long = 0L,
)

/** Member-to-session binding, separate from the member so sessions can be replaced. */
@Entity(
    tableName = "member_sessions",
    indices = [Index(value = ["runtimeId", "sessionId"], unique = true)],
)
data class MemberSessionEntity(
    @PrimaryKey val id: String,
    val memberId: String,
    val runtimeId: String,
    val sessionId: String,
    val generation: Int = 1,
    val state: String,
    val updatedAtMillis: Long,
    /**
     * Phase 10 identity of the account this session was opened under.
     * Null on pre-Phase-10 bindings, whose account cannot be proven; such
     * a binding is never resumed, a fresh session replaces it instead.
     */
    val accountProfileId: String? = null,
    val toolId: String? = null,
    /** SHA-256 over member+account+tool+runtime+session (RoomFingerprints.session). */
    val identityFingerprint: String? = null,
)

@Entity(
    tableName = "room_messages",
    indices = [Index(value = ["roomId", "seq"], unique = true)],
)
data class RoomMessageEntity(
    @PrimaryKey val id: String,
    val roomId: String,
    /** Monotonic per room; ordering and delta cursor, not wall-clock time. */
    val seq: Long,
    val authorKind: String,
    val authorMemberId: String? = null,
    /** Stored already secret-redacted. */
    val text: String,
    val handoffDepth: Int = 0,
    val createdAtMillis: Long,
)

@Entity(tableName = "room_tasks")
data class TaskEntity(
    @PrimaryKey val id: String,
    val roomId: String,
    val title: String,
    val brief: String,
    val assigneeMemberId: String? = null,
    val reviewerMemberId: String? = null,
    val state: String,
    val expectedOutput: String = "",
    val resultSummary: String = "",
    val turnsUsed: Int = 0,
)

/**
 * One member turn, written before sending (outbox) so a kill cannot double-run it.
 *
 * Phase 5d adds what an honest resume needs, all recorded before the prompt is
 * sent: the member session it went to, the baseline of session message ids
 * taken before sending (newline-joined; null when the baseline could not be
 * read, which disables reply import rather than guessing), the send
 * fingerprint, and whether the turn was read-only — a follow-up after an
 * interruption must not silently become a write turn. No prompt text, token,
 * or credential is stored here.
 */
@Entity(tableName = "room_runs")
data class RunEntity(
    @PrimaryKey val id: String,
    val roomId: String,
    val memberId: String,
    val state: String,
    val startedAtMillis: Long,
    val finishedAtMillis: Long? = null,
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    /** Reported cost only; null means "not reported", never a false zero. */
    val reportedCost: Double? = null,
    /** Member session the turn was sent to; null for manual members. */
    val sessionId: String? = null,
    /** Local runtime that owns [sessionId]; null for manual members. */
    val runtimeId: String? = null,
    /** Session message ids present before sending, newline-joined; null = unread. */
    val baselineMessageIds: String? = null,
    /** SHA-256 of the sent packet (see RoomFingerprints); never the packet. */
    val sendFingerprint: String? = null,
    /** Handoff kind name (ASK/DELEGATE) the turn ran under. */
    val kind: String? = null,
    /** True when the turn was read-only; a resume follow-up stays read-only. */
    val readOnly: Boolean = false,
    /**
     * Phase 10 identity the turn ran under. Null on pre-Phase-10 runs.
     * A reply is only imported for the same member+account+tool, so an
     * interrupted turn's session is never read under another account.
     */
    val accountProfileId: String? = null,
    val toolId: String? = null,
)

@Entity(tableName = "approval_records")
data class ApprovalRecordEntity(
    @PrimaryKey val id: String,
    val roomId: String,
    val memberId: String,
    /** Secret-redacted description of the requested action. */
    val description: String,
    val decision: String,
    val decidedAtMillis: Long? = null,
)

/**
 * Phase 5f append-only audit event. While the room exists the DAO offers
 * insert and read only - no update, no per-event delete - so history cannot
 * be rewritten from inside the app; whole-room deletion by the owner is
 * the one delete, removing the room and its trail together.
 *
 * An event records that something happened, never what was said: no context
 * packet text, no member reply, no user message, no secret. [detail] is a
 * short, secret-redacted, bounded label written by the app itself (for
 * example the handoff kind), and a redaction is recorded as a count plus the
 * kinds matched ([redactionCount]/[redactionKinds]), never the secret.
 */
@Entity(
    tableName = "room_audit_events",
    indices = [
        Index(value = ["roomId", "createdAtMillis"]),
        Index(value = ["roomId", "type"]),
    ],
)
data class RoomAuditEventEntity(
    @PrimaryKey val id: String,
    val roomId: String,
    /** RoomAuditType name, e.g. ROOM_CREATED, APPROVAL_DECIDED, MANUAL_IMPORTED. */
    val type: String,
    /** USER, MEMBER, or SYSTEM. */
    val actorKind: String,
    val memberId: String? = null,
    val memberSlug: String? = null,
    val toolId: String? = null,
    /** Approval/manual decision name where one applies; never free text. */
    val decision: String? = null,
    /** ApprovalPolicy risk class name where one applies. */
    val riskClass: String? = null,
    /** How many secrets were scrubbed at this boundary; 0 when none were. */
    val redactionCount: Int = 0,
    /** Comma-joined SecretKind names with counts, e.g. "API_KEY×2,JWT×1". */
    val redactionKinds: String = "",
    /** Short app-written label, secret-redacted and bounded; never packet/reply text. */
    val detail: String = "",
    val createdAtMillis: Long,
)
