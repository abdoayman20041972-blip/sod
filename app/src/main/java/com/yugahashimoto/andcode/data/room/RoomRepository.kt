package com.yugahashimoto.andcode.data.room

import com.yugahashimoto.andcode.core.security.SecretRedaction
import kotlinx.coroutines.flow.Flow
import java.util.UUID

/**
 * Thin repository over [RoomDao]. Message text is secret-redacted before it is
 * stored, so a credential a member printed never persists or crosses to another
 * member. Seq allocation is per room and monotonic.
 */
class RoomRepository(
    private val dao: RoomDao,
    private val clock: () -> Long = System::currentTimeMillis,
) {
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

    suspend fun clearOtherLeaders(
        roomId: String,
        exceptMemberId: String,
    ) = dao.clearOtherLeaders(roomId, exceptMemberId)

    suspend fun upsertRoom(room: RoomEntity) = dao.upsertRoom(room)

    suspend fun upsertAccountProfile(profile: AccountProfileEntity) = dao.upsertAccountProfile(profile)

    suspend fun upsertMember(member: MemberEntity) = dao.upsertMember(member)

    suspend fun appendMessage(
        roomId: String,
        authorKind: String,
        authorMemberId: String?,
        text: String,
        handoffDepth: Int = 0,
    ): RoomMessageEntity {
        val message =
            RoomMessageEntity(
                id = UUID.randomUUID().toString(),
                roomId = roomId,
                seq = dao.maxSeq(roomId) + 1,
                authorKind = authorKind,
                authorMemberId = authorMemberId,
                text = SecretRedaction.redact(text),
                handoffDepth = handoffDepth,
                createdAtMillis = clock(),
            )
        dao.insertMessage(message)
        return message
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
        dao.insertMessage(
            RoomMessageEntity(
                id = UUID.randomUUID().toString(),
                roomId = roomId,
                seq = seq,
                authorKind = authorKind,
                authorMemberId = authorMemberId,
                text = SecretRedaction.redact(text),
                handoffDepth = handoffDepth,
                createdAtMillis = createdAtMillis,
            ),
        )
    }

    suspend fun updateLastSeenSeq(
        memberId: String,
        seq: Long,
    ) = dao.updateLastSeenSeq(memberId, seq)

    suspend fun latestMemberSession(memberId: String): MemberSessionEntity? = dao.latestMemberSession(memberId)

    suspend fun upsertMemberSession(session: MemberSessionEntity) = dao.upsertMemberSession(session)

    suspend fun upsertRun(run: RunEntity) = dao.upsertRun(run)

    suspend fun upsertApprovalRecord(record: ApprovalRecordEntity) = dao.upsertApprovalRecord(record)

    // --- Phase 5c: task cards and the honest usage counter ---

    fun observeTasks(roomId: String): Flow<List<TaskEntity>> = dao.observeTasks(roomId)

    suspend fun upsertTask(task: TaskEntity) = dao.upsertTask(task)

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
}
