package com.yugahashimoto.andcode.data.room

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/** Rooms themselves: listing, lookup, and upsert. */
interface RoomsDao {
    @Query("SELECT * FROM rooms ORDER BY updatedAtMillis DESC")
    fun observeRooms(): Flow<List<RoomEntity>>

    @Query("SELECT * FROM rooms WHERE id = :roomId")
    suspend fun room(roomId: String): RoomEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRoom(room: RoomEntity)

    /**
     * Coordinator limits for one room (0 = unlimited). An UPDATE, not an
     * upsert: a room deleted while its settings were open stays deleted
     * instead of being resurrected by the save.
     */
    @Query(
        "UPDATE rooms SET maxHops = :maxHops, " +
            "maxTurnsPerUserMessage = :maxTurnsPerUserMessage WHERE id = :roomId",
    )
    suspend fun updateRoomLimits(
        roomId: String,
        maxHops: Int,
        maxTurnsPerUserMessage: Int,
    ): Int

    @Query("DELETE FROM rooms WHERE id = :roomId")
    suspend fun deleteRoom(roomId: String)
}

/** Saved account-profile descriptors, reusable across rooms (5e). */
interface AccountProfilesDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAccountProfile(profile: AccountProfileEntity)

    @Query("SELECT * FROM account_profiles ORDER BY displayName ASC")
    fun observeAccountProfiles(): Flow<List<AccountProfileEntity>>

    @Query("SELECT * FROM account_profiles WHERE id = :profileId")
    suspend fun accountProfile(profileId: String): AccountProfileEntity?

    /** Every saved profile; Phase 10 usage attribution resolves each member's own. */
    @Query("SELECT * FROM account_profiles ORDER BY displayName ASC")
    suspend fun accountProfiles(): List<AccountProfileEntity>
}

/** Room members themselves. */
interface RoomMembersDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMember(member: MemberEntity)

    @Query("SELECT * FROM room_members WHERE roomId = :roomId ORDER BY displayName ASC")
    fun observeMembers(roomId: String): Flow<List<MemberEntity>>

    @Query("SELECT * FROM room_members WHERE roomId = :roomId ORDER BY displayName ASC")
    suspend fun members(roomId: String): List<MemberEntity>

    /** Every member in every room; profile reuse/conflict checks span rooms (5e). */
    @Query("SELECT * FROM room_members ORDER BY displayName ASC")
    fun observeAllMembers(): Flow<List<MemberEntity>>

    @Query("SELECT * FROM room_members WHERE id = :memberId")
    suspend fun member(memberId: String): MemberEntity?

    /**
     * Deletes the member row only. Room messages keep their author id as
     * history (shown as a former member); runs/tasks keep theirs too.
     */
    @Query("DELETE FROM room_members WHERE id = :memberId")
    suspend fun deleteMember(memberId: String)

    @Query("DELETE FROM room_members WHERE roomId = :roomId")
    suspend fun deleteMembersOfRoom(roomId: String)

    /** Leadership is single: making one member leader clears the rest (5e). */
    @Query("UPDATE room_members SET isLeader = 0 WHERE roomId = :roomId AND id != :exceptMemberId")
    suspend fun clearOtherLeaders(
        roomId: String,
        exceptMemberId: String,
    )

    @Query("UPDATE room_members SET lastSeenSeq = :seq WHERE id = :memberId")
    suspend fun updateLastSeenSeq(
        memberId: String,
        seq: Long,
    )
}

/** Member-to-session bindings. */
interface MemberSessionsDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMemberSession(session: MemberSessionEntity)

    @Query("SELECT * FROM member_sessions WHERE memberId = :memberId ORDER BY generation DESC LIMIT 1")
    suspend fun latestMemberSession(memberId: String): MemberSessionEntity?

    /**
     * Drops every session binding of a member, forcing a fresh session on the
     * next turn (tool/profile change or member deletion, 5e). The tool-side
     * session itself is left alone; only the room's binding goes.
     */
    @Query("DELETE FROM member_sessions WHERE memberId = :memberId")
    suspend fun deleteMemberSessions(memberId: String)

    @Query(
        "DELETE FROM member_sessions WHERE memberId IN " +
            "(SELECT id FROM room_members WHERE roomId = :roomId)",
    )
    suspend fun deleteMemberSessionsOfRoom(roomId: String)
}

/** Room messages and their per-room sequence numbers. */
interface RoomMessagesDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertMessage(message: RoomMessageEntity)

    @Query("SELECT COALESCE(MAX(seq), 0) FROM room_messages WHERE roomId = :roomId")
    suspend fun maxSeq(roomId: String): Long

    @Query("SELECT * FROM room_messages WHERE roomId = :roomId ORDER BY seq ASC")
    fun observeMessages(roomId: String): Flow<List<RoomMessageEntity>>

    @Query("SELECT * FROM room_messages WHERE roomId = :roomId ORDER BY seq ASC")
    suspend fun messages(roomId: String): List<RoomMessageEntity>

    @Query("SELECT * FROM room_messages WHERE roomId = :roomId AND seq > :afterSeq ORDER BY seq ASC")
    suspend fun messagesAfter(
        roomId: String,
        afterSeq: Long,
    ): List<RoomMessageEntity>

    @Query("DELETE FROM room_messages WHERE roomId = :roomId")
    suspend fun deleteMessagesOfRoom(roomId: String)
}

/** Tasks, agent runs, and approval records. */
interface RoomRunsDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTask(task: TaskEntity)

    @Query("SELECT * FROM room_tasks WHERE roomId = :roomId ORDER BY rowid DESC")
    fun observeTasks(roomId: String): Flow<List<TaskEntity>>

    @Query("SELECT * FROM room_runs WHERE roomId = :roomId ORDER BY startedAtMillis ASC")
    suspend fun runs(roomId: String): List<RunEntity>

    @Query("SELECT * FROM room_runs WHERE id = :runId")
    suspend fun run(runId: String): RunEntity?

    /**
     * Interrupted turns awaiting the owner's continue/dismiss decision
     * (Phase 5d), oldest first. The card derives from this state, so it
     * survives process death until the owner decides.
     */
    @Query(
        "SELECT * FROM room_runs WHERE roomId = :roomId AND state = 'interrupted' " +
            "ORDER BY startedAtMillis ASC",
    )
    fun observeInterruptedRuns(roomId: String): Flow<List<RunEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRun(run: RunEntity)

    /**
     * Compare-and-set state transition: updates only while the run is still in
     * [fromState] and returns the rows changed. This is the claim that makes
     * two concurrent resume/dismiss taps decide exactly once — the loser
     * changes zero rows and does nothing.
     */
    @Query("UPDATE room_runs SET state = :toState WHERE id = :runId AND state = :fromState")
    suspend fun transitionRunState(
        runId: String,
        fromState: String,
        toState: String,
    ): Int

    /**
     * Runs a killed process may have left mid-flight. `resume-claimed` is
     * included: a kill between claiming a resume and recording its outcome
     * returns the turn to the interrupted card instead of losing it.
     */
    @Query("SELECT * FROM room_runs WHERE state IN ('sending', 'running', 'resume-claimed')")
    suspend fun unfinishedRuns(): List<RunEntity>

    @Query("DELETE FROM room_tasks WHERE roomId = :roomId")
    suspend fun deleteTasksOfRoom(roomId: String)

    @Query("DELETE FROM room_runs WHERE roomId = :roomId")
    suspend fun deleteRunsOfRoom(roomId: String)
}

/** Approval records: written by the gateway, readable since 5f. */
interface ApprovalRecordsDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertApprovalRecord(record: ApprovalRecordEntity)

    @Query("SELECT * FROM approval_records WHERE roomId = :roomId ORDER BY decidedAtMillis DESC")
    fun observeApprovalRecords(roomId: String): Flow<List<ApprovalRecordEntity>>

    @Query("SELECT * FROM approval_records WHERE roomId = :roomId ORDER BY decidedAtMillis DESC")
    suspend fun approvalRecords(roomId: String): List<ApprovalRecordEntity>

    @Query("DELETE FROM approval_records WHERE roomId = :roomId")
    suspend fun deleteApprovalRecordsOfRoom(roomId: String)
}

/**
 * Phase 5f audit trail: insert and read only while the room exists. The one
 * delete is whole-room deletion by the owner, which removes the room and all
 * of its local data together; no event ever carries packet or reply text.
 */
interface RoomAuditDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAuditEvent(event: RoomAuditEventEntity)

    @Query("SELECT * FROM room_audit_events WHERE roomId = :roomId ORDER BY createdAtMillis DESC, rowid DESC")
    fun observeAuditEvents(roomId: String): Flow<List<RoomAuditEventEntity>>

    @Query("SELECT * FROM room_audit_events WHERE roomId = :roomId ORDER BY createdAtMillis ASC, rowid ASC")
    suspend fun auditEvents(roomId: String): List<RoomAuditEventEntity>

    @Query("DELETE FROM room_audit_events WHERE roomId = :roomId")
    suspend fun deleteAuditEventsOfRoom(roomId: String)
}

/**
 * The single DAO Room generates for the rooms database, aggregating the cohesive
 * per-area interfaces above so existing callers keep one [RoomDao] type.
 */
@Dao
interface RoomDao :
    RoomsDao,
    AccountProfilesDao,
    RoomMembersDao,
    MemberSessionsDao,
    RoomMessagesDao,
    RoomRunsDao,
    ApprovalRecordsDao,
    RoomAuditDao {
    /**
     * Whole-room deletion as one transaction: either the room and every
     * local row belonging to it go together, or nothing does. Account
     * profiles are not room rows and are deliberately left untouched.
     */
    @Transaction
    suspend fun deleteRoomCascade(roomId: String) {
        deleteMemberSessionsOfRoom(roomId)
        deleteMessagesOfRoom(roomId)
        deleteTasksOfRoom(roomId)
        deleteRunsOfRoom(roomId)
        deleteApprovalRecordsOfRoom(roomId)
        deleteAuditEventsOfRoom(roomId)
        deleteMembersOfRoom(roomId)
        deleteRoom(roomId)
    }
}
