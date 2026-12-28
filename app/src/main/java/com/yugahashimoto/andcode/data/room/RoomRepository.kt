package com.yugahashimoto.andcode.data.room

import com.yugahashimoto.andcode.core.security.SecretRedaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Thin repository over [RoomDao]. Phase 5f: redaction is enforced here, at the
 * storage boundary, for every free-text field a caller can write - room
 * title/summary, profile name/source label, member name/role, task
 * title/brief/result, approval description, and message text - so a
 * credential a member printed (or one pasted into a name or role) never
 * persists or crosses to another member even if a caller forgot to scrub.
 * A scrubbed message/task/member/room also lands a REDACTION_APPLIED audit
 * event (count and kinds only). Seq allocation is per room and monotonic.
 *
 * Phase 6: [knownSecrets] supplies, at check time only, literal values the app
 * already holds elsewhere (GitHub token, provider/TTS keys from encrypted
 * settings) so they are scrubbed wherever they appear, in any shape. The room
 * stores none of them; the provider is read per write and nothing is retained.
 */
@Suppress("TooManyFunctions") // Thin facade over the DAO areas; audit lives in [RoomAuditStore].
class RoomRepository(
    private val dao: RoomDao,
    private val clock: () -> Long = System::currentTimeMillis,
    private val knownSecrets: () -> Collection<String> = { emptyList() },
) {
    /**
     * Serializes room-row writes against whole-room deletion. A write that
     * lands after its room was deleted (a late audit event, a dismissed
     * interrupted turn's message, a member edit racing the deletion) is
     * dropped instead of resurrecting an orphan row for a room that no
     * longer exists; the existence check and the insert happen under the
     * same lock the deletion cascade holds.
     */
    private val roomWriteMutex = Mutex()

    /** Append-only audit trail and approval-record reads (5f). */
    val audit: RoomAuditStore = RoomAuditStore(dao, clock, knownSecrets, roomWriteMutex)

    /** Runs [block] under the room-write lock only while [roomId] still exists. */
    private suspend fun writeIfRoomExists(
        roomId: String,
        block: suspend () -> Unit,
    ): Boolean =
        roomWriteMutex.withLock {
            if (dao.room(roomId) == null) {
                false
            } else {
                block()
                true
            }
        }

    private fun report(text: String) = SecretRedaction.redactWithReport(text, knownSecrets())

    private fun scrub(text: String): String = SecretRedaction.redact(text, knownSecrets())

    fun observeRooms(): Flow<List<RoomEntity>> = dao.observeRooms()

    fun observeMembers(roomId: String): Flow<List<MemberEntity>> = dao.observeMembers(roomId)

    fun observeMessages(roomId: String): Flow<List<RoomMessageEntity>> = dao.observeMessages(roomId)

    fun observeAccountProfiles(): Flow<List<AccountProfileEntity>> = dao.observeAccountProfiles()

    // --- Phase 5e: reusable profiles, member edit/delete ---

    fun observeAllMembers(): Flow<List<MemberEntity>> = dao.observeAllMembers()

    suspend fun member(memberId: String): MemberEntity? = dao.member(memberId)

    /** Deletes the member and its session bindings; messages stay as history. */
    suspend fun deleteMember(memberId: String) {
        dao.deleteMemberSessions(memberId)
        dao.deleteMember(memberId)
    }

    suspend fun deleteMemberSessions(memberId: String) = dao.deleteMemberSessions(memberId)

    /**
     * Deletes one room and every local row that belongs to it: member session
     * bindings, members, messages, tasks, runs, approval records, and audit
     * events. Account profiles, tool sign-ins, and workspace files are not
     * room rows and are deliberately left untouched.
     */
    suspend fun deleteRoom(roomId: String) {
        roomWriteMutex.withLock { dao.deleteRoomCascade(roomId) }
    }

    suspend fun clearOtherLeaders(
        roomId: String,
        exceptMemberId: String,
    ) = dao.clearOtherLeaders(roomId, exceptMemberId)

    /**
     * Coordinator limits (0 = unlimited) through a plain UPDATE, never an
     * upsert: saving limits for a room deleted in the meantime must not
     * resurrect its row.
     */
    suspend fun updateRoomLimits(
        roomId: String,
        maxHops: Int,
        maxTurnsPerUserMessage: Int,
    ): Int =
        roomWriteMutex.withLock {
            dao.updateRoomLimits(roomId, maxHops, maxTurnsPerUserMessage)
        }

    suspend fun upsertRoom(room: RoomEntity) {
        val title = report(room.title)
        val summary = report(room.summary)
        dao.upsertRoom(room.copy(title = title.text, summary = summary.text))
        recordRedaction(room.id, "SYSTEM", null, null, "room", title, summary)
    }

    suspend fun upsertAccountProfile(profile: AccountProfileEntity) {
        dao.upsertAccountProfile(
            profile.copy(
                displayName = scrub(profile.displayName),
                sourceLabel = scrub(profile.sourceLabel),
            ),
        )
    }

    suspend fun upsertMember(member: MemberEntity) {
        val name = report(member.displayName)
        val role = report(member.role)
        val stored =
            writeIfRoomExists(member.roomId) {
                dao.upsertMember(member.copy(displayName = name.text, role = role.text))
            }
        if (stored) {
            recordRedaction(member.roomId, "SYSTEM", member.id, member.mentionSlug, "member", name, role)
        }
    }

    suspend fun appendMessage(
        roomId: String,
        authorKind: String,
        authorMemberId: String?,
        text: String,
        handoffDepth: Int = 0,
    ): RoomMessageEntity {
        val report = report(text)
        var message: RoomMessageEntity? = null
        val stored =
            writeIfRoomExists(roomId) {
                val built =
                    RoomMessageEntity(
                        id = UUID.randomUUID().toString(),
                        roomId = roomId,
                        seq = dao.maxSeq(roomId) + 1,
                        authorKind = authorKind,
                        authorMemberId = authorMemberId,
                        text = report.text,
                        handoffDepth = handoffDepth,
                        createdAtMillis = clock(),
                    )
                dao.insertMessage(built)
                message = built
            }
        if (stored) {
            recordRedaction(roomId, authorKind, authorMemberId, null, "message", report)
        }
        // A room deleted under this append stores nothing; the returned
        // entity is then only the would-be message, never a stored row.
        return message
            ?: RoomMessageEntity(
                id = UUID.randomUUID().toString(),
                roomId = roomId,
                seq = 0,
                authorKind = authorKind,
                authorMemberId = authorMemberId,
                text = report.text,
                handoffDepth = handoffDepth,
                createdAtMillis = clock(),
            )
    }

    suspend fun messagesAfter(
        roomId: String,
        afterSeq: Long,
    ): List<RoomMessageEntity> = dao.messagesAfter(roomId, afterSeq)

    suspend fun unfinishedRuns(): List<RunEntity> = dao.unfinishedRuns()

    // --- Phase 5b: real gateway / coordinator access ---

    suspend fun room(roomId: String): RoomEntity? = dao.room(roomId)

    suspend fun members(roomId: String): List<MemberEntity> = dao.members(roomId)

    suspend fun messages(roomId: String): List<RoomMessageEntity> = dao.messages(roomId)

    suspend fun accountProfile(profileId: String): AccountProfileEntity? = dao.accountProfile(profileId)

    suspend fun accountProfiles(): List<AccountProfileEntity> = dao.accountProfiles()

    /**
     * Stores a message with the seq the engine allocated, so the persisted transcript and the
     * engine's in-memory seq (and every member's delta cursor) stay the same numbering.
     */
    suspend fun insertMessageWithSeq(
        roomId: String,
        seq: Long,
        authorKind: String,
        authorMemberId: String?,
        text: String,
        handoffDepth: Int,
        createdAtMillis: Long,
    ) {
        val report = report(text)
        val stored =
            writeIfRoomExists(roomId) {
                dao.insertMessage(
                    RoomMessageEntity(
                        id = UUID.randomUUID().toString(),
                        roomId = roomId,
                        seq = seq,
                        authorKind = authorKind,
                        authorMemberId = authorMemberId,
                        text = report.text,
                        handoffDepth = handoffDepth,
                        createdAtMillis = createdAtMillis,
                    ),
                )
            }
        if (stored) {
            recordRedaction(roomId, authorKind, authorMemberId, null, "message", report)
        }
    }

    suspend fun updateLastSeenSeq(
        memberId: String,
        seq: Long,
    ) = dao.updateLastSeenSeq(memberId, seq)

    suspend fun latestMemberSession(memberId: String): MemberSessionEntity? = dao.latestMemberSession(memberId)

    suspend fun upsertMemberSession(session: MemberSessionEntity) {
        roomWriteMutex.withLock {
            if (dao.member(session.memberId) != null) {
                dao.upsertMemberSession(session)
            }
        }
    }

    suspend fun upsertRun(run: RunEntity) {
        writeIfRoomExists(run.roomId) { dao.upsertRun(run) }
    }

    suspend fun upsertApprovalRecord(record: ApprovalRecordEntity) {
        writeIfRoomExists(record.roomId) {
            dao.upsertApprovalRecord(
                record.copy(description = scrub(record.description)),
            )
        }
    }

    // --- Phase 5c: task cards and the honest usage counter ---

    fun observeTasks(roomId: String): Flow<List<TaskEntity>> = dao.observeTasks(roomId)

    suspend fun upsertTask(task: TaskEntity) {
        val title = report(task.title)
        val brief = report(task.brief)
        val result = report(task.resultSummary)
        val stored =
            writeIfRoomExists(task.roomId) {
                dao.upsertTask(
                    task.copy(title = title.text, brief = brief.text, resultSummary = result.text),
                )
            }
        if (stored) {
            recordRedaction(task.roomId, "SYSTEM", task.assigneeMemberId, null, "task", title, brief, result)
        }
    }

    suspend fun runs(roomId: String): List<RunEntity> = dao.runs(roomId)

    // --- Phase 5d: interrupted-turn resume ---

    suspend fun run(runId: String): RunEntity? = dao.run(runId)

    fun observeInterruptedRuns(roomId: String): Flow<List<RunEntity>> = dao.observeInterruptedRuns(roomId)

    /**
     * Claims one state transition for a run; true only for the caller that
     * actually moved it out of [fromState]. Concurrent resume/dismiss taps
     * therefore act exactly once.
     */
    suspend fun transitionRunState(
        runId: String,
        fromState: String,
        toState: String,
    ): Boolean = dao.transitionRunState(runId, fromState, toState) == 1

    /**
     * Lands one REDACTION_APPLIED audit event when any of [reports] scrubbed a
     * secret: count and kinds only, never the secret or the surrounding text.
     * Audit failure never blocks the write it describes.
     */
    private suspend fun recordRedaction(
        roomId: String,
        actorKind: String,
        memberId: String?,
        memberSlug: String?,
        boundary: String,
        vararg reports: SecretRedaction.RedactionReport,
    ) {
        val merged =
            reports.fold(emptyMap<SecretRedaction.SecretKind, Int>()) { acc, report ->
                report.countsByKind.entries.fold(acc) { inner, (kind, count) ->
                    inner + (kind to (inner[kind] ?: 0) + count)
                }
            }
        if (merged.isEmpty()) return
        runCatching {
            audit.append(
                roomId = roomId,
                type = "REDACTION_APPLIED",
                actorKind = actorKind,
                memberId = memberId,
                memberSlug = memberSlug,
                redaction = SecretRedaction.RedactionReport("", merged),
                detail = boundary,
            )
        }
    }
}
