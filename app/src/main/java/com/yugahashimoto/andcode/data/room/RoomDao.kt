package com.yugahashimoto.andcode.data.room

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface RoomDao {
    @Query("SELECT * FROM rooms ORDER BY updatedAtMillis DESC")
    fun observeRooms(): Flow<List<RoomEntity>>

    @Query("SELECT * FROM rooms WHERE id = :roomId")
    suspend fun room(roomId: String): RoomEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRoom(room: RoomEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAccountProfile(profile: AccountProfileEntity)

    @Query("SELECT * FROM account_profiles ORDER BY displayName ASC")
    fun observeAccountProfiles(): Flow<List<AccountProfileEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMember(member: MemberEntity)

    @Query("SELECT * FROM room_members WHERE roomId = :roomId ORDER BY displayName ASC")
    fun observeMembers(roomId: String): Flow<List<MemberEntity>>

    @Query("SELECT * FROM room_members WHERE roomId = :roomId ORDER BY displayName ASC")
    suspend fun members(roomId: String): List<MemberEntity>

    @Query("SELECT * FROM account_profiles WHERE id = :profileId")
    suspend fun accountProfile(profileId: String): AccountProfileEntity?

    @Query("UPDATE room_members SET lastSeenSeq = :seq WHERE id = :memberId")
    suspend fun updateLastSeenSeq(memberId: String, seq: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMemberSession(session: MemberSessionEntity)

    @Query("SELECT * FROM member_sessions WHERE memberId = :memberId ORDER BY generation DESC LIMIT 1")
    suspend fun latestMemberSession(memberId: String): MemberSessionEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertMessage(message: RoomMessageEntity)

    @Query("SELECT COALESCE(MAX(seq), 0) FROM room_messages WHERE roomId = :roomId")
    suspend fun maxSeq(roomId: String): Long

    @Query("SELECT * FROM room_messages WHERE roomId = :roomId ORDER BY seq ASC")
    fun observeMessages(roomId: String): Flow<List<RoomMessageEntity>>

    @Query("SELECT * FROM room_messages WHERE roomId = :roomId ORDER BY seq ASC")
    suspend fun messages(roomId: String): List<RoomMessageEntity>

    @Query("SELECT * FROM room_messages WHERE roomId = :roomId AND seq > :afterSeq ORDER BY seq ASC")
    suspend fun messagesAfter(roomId: String, afterSeq: Long): List<RoomMessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTask(task: TaskEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRun(run: RunEntity)

    @Query("SELECT * FROM room_runs WHERE state IN ('sending', 'running')")
    suspend fun unfinishedRuns(): List<RunEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertApprovalRecord(record: ApprovalRecordEntity)
}
