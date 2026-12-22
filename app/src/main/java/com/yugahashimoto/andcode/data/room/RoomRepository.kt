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

    suspend fun messagesAfter(roomId: String, afterSeq: Long): List<RoomMessageEntity> =
        dao.messagesAfter(roomId, afterSeq)

    suspend fun unfinishedRuns(): List<RunEntity> = dao.unfinishedRuns()
}
