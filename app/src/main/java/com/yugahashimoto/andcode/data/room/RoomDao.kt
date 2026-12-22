package com.yugahashimoto.andcode.data.room

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/** Rooms themselves: listing, lookup, and upsert. */
interface RoomsDao {
    @Query("SELECT * FROM rooms ORDER BY updatedAtMillis DESC")
    fun observeRooms(): Flow<List<RoomEntity>>

    @Query("SELECT * FROM rooms WHERE id = :roomId")
    suspend fun room(roomId: String): RoomEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRoom(room: RoomEntity)
}

/** Account profiles, room members, and their agent sessions. */
interface RoomMembersDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAccountProfile(profile: AccountProfileEntity)

    @Query("SELECT * FROM account_profiles ORDER BY displayName ASC")
    fun observeAccountProfiles(): Flow<List<AccountProfileEntity>>

    @Query("SELECT * FROM account_profiles WHERE id = :profileId")
    suspend fun accountProfile(profileId: String): AccountProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMember(member: MemberEntity)

    @Query("SELECT * FROM room_members WHERE roomId = :roomId ORDER BY displayName ASC")
    fun observeMembers(roomId: String): Flow<List<MemberEntity>>

    @Query("SELECT * FROM room_members WHERE roomId = :roomId ORDER BY displayName ASC")
    suspend fun members(roomId: String): List<MemberEntity>

    @Query("UPDATE room_members SET lastSeenSeq = :seq WHERE id = :memberId")
    suspend fun updateLastSeenSeq(
        memberId: String,
        seq: Long,
    )

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMemberSession(session: MemberSessionEntity)

    @Query("SELECT * FROM member_sessions WHERE memberId = :memberId ORDER BY generation DESC LIMIT 1")
    suspend fun latestMemberSession(memberId: String): MemberSessionEntity?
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
}

/** Tasks, agent runs, and approval records. */
interface RoomRunsDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTask(task: TaskEntity)

    @Query("SELECT * FROM room_tasks WHERE roomId = :roomId ORDER BY rowid DESC")
    fun observeTasks(roomId: String): Flow<List<TaskEntity>>

    @Query("SELECT * FROM room_runs WHERE roomId = :roomId ORDER BY startedAtMillis ASC")
    suspend fun runs(roomId: String): List<RunEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRun(run: RunEntity)

    @Query("SELECT * FROM room_runs WHERE state IN ('sending', 'running')")
    suspend fun unfinishedRuns(): List<RunEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertApprovalRecord(record: ApprovalRecordEntity)
}

/**
 * The single DAO Room generates for the rooms database, aggregating the cohesive
 * per-area interfaces above so existing callers keep one [RoomDao] type.
 */
@Dao
interface RoomDao :
    RoomsDao,
    RoomMembersDao,
    RoomMessagesDao,
    RoomRunsDao
