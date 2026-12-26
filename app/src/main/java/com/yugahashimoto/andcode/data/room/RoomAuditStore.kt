package com.yugahashimoto.andcode.data.room

import com.yugahashimoto.andcode.core.security.SecretRedaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Phase 5f append-only audit trail over [RoomAuditDao], plus read access to the
 * approval records that were write-only before 5f.
 *
 * [append] is the only write. It takes structured fields only - type, actor,
 * member, decision, risk, redaction count/kinds, and a short app-written
 * [detail] label that is secret-redacted and bounded here regardless of what a
 * caller passes. Callers must never pass context-packet text, a member reply,
 * or a user message as [detail]; the audit records that an event happened and
 * how it was decided, never what was said.
 */
class RoomAuditStore(
    private val dao: RoomDao,
    private val clock: () -> Long = System::currentTimeMillis,
    private val knownSecrets: () -> Collection<String> = { emptyList() },
    /** Shared with [RoomRepository] so a late event cannot outlive its room. */
    private val roomWriteMutex: Mutex = Mutex(),
) {
    @Suppress("LongParameterList") // One structured audit event; see class doc.
    suspend fun append(
        roomId: String,
        type: String,
        actorKind: String,
        memberId: String? = null,
        memberSlug: String? = null,
        toolId: String? = null,
        decision: String? = null,
        riskClass: String? = null,
        redaction: SecretRedaction.RedactionReport? = null,
        detail: String = "",
    ): RoomAuditEventEntity {
        val event =
            RoomAuditEventEntity(
                id = UUID.randomUUID().toString(),
                roomId = roomId,
                type = type,
                actorKind = actorKind,
                memberId = memberId,
                memberSlug = memberSlug?.let { SecretRedaction.redact(it, knownSecrets()) },
                toolId = toolId,
                decision = decision,
                riskClass = riskClass,
                redactionCount = redaction?.totalCount ?: 0,
                redactionKinds = redaction?.kindsSummary().orEmpty(),
                detail = SecretRedaction.redact(detail, knownSecrets()).take(MAX_DETAIL_CHARS),
                createdAtMillis = clock(),
            )
        // An event that lands after its room was deleted is dropped, never
        // stored as an orphan: the check and the insert hold the same lock
        // the deletion cascade holds. The returned event is then unstored.
        roomWriteMutex.withLock {
            if (dao.room(roomId) != null) {
                dao.insertAuditEvent(event)
            }
        }
        return event
    }

    /** Newest first, for the audit sheet. */
    fun observe(roomId: String): Flow<List<RoomAuditEventEntity>> = dao.observeAuditEvents(roomId)

    /** Oldest first, for export. */
    suspend fun list(roomId: String): List<RoomAuditEventEntity> = dao.auditEvents(roomId)

    /** Approval records for the room, newest first (readable since 5f). */
    fun observeApprovals(roomId: String): Flow<List<ApprovalRecordEntity>> = dao.observeApprovalRecords(roomId)

    suspend fun approvals(roomId: String): List<ApprovalRecordEntity> = dao.approvalRecords(roomId)

    companion object {
        const val MAX_DETAIL_CHARS = 500
    }
}
