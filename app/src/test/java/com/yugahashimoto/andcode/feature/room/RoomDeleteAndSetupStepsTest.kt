package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.data.room.AccountProfileEntity
import com.yugahashimoto.andcode.data.room.ApprovalRecordEntity
import com.yugahashimoto.andcode.data.room.MemberEntity
import com.yugahashimoto.andcode.data.room.MemberSessionEntity
import com.yugahashimoto.andcode.data.room.RoomAuditEventEntity
import com.yugahashimoto.andcode.data.room.RoomDao
import com.yugahashimoto.andcode.data.room.RoomEntity
import com.yugahashimoto.andcode.data.room.RoomMessageEntity
import com.yugahashimoto.andcode.data.room.RoomRepository
import com.yugahashimoto.andcode.data.room.RunEntity
import com.yugahashimoto.andcode.data.room.TaskEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Two-step member setup decisions and whole-room deletion (owner order
 * 2026-12-26): step one settles room/tool/account/model, step two the role,
 * editable mention name, and plan/build; deleting a room removes its local
 * rows only, never workspace files or account profiles, and a running room
 * is refused.
 */
class RoomDeleteAndSetupStepsTest {
    private fun member(
        id: String,
        slug: String,
        roomId: String = "r1",
    ): MemberEntity =
        MemberEntity(
            id = id,
            roomId = roomId,
            displayName = slug,
            mentionSlug = slug,
            role = "مراجع",
            accountProfileId = "p1",
            toolId = "opencode",
            permission = MemberPermission.WRITE_WITH_APPROVAL.name,
        )

    @Test
    fun `first step needs room account tool setup and model only`() {
        assertTrue(
            memberSetupFirstStepReady(
                roomName = "غرفة",
                accountName = "حسابي",
                roomNameRequired = true,
                externalSetupValid = true,
                modelReady = true,
            ),
        )
        assertFalse(
            memberSetupFirstStepReady(
                roomName = "",
                accountName = "حسابي",
                roomNameRequired = true,
                externalSetupValid = true,
                modelReady = true,
            ),
        )
        assertFalse(
            memberSetupFirstStepReady(
                roomName = "غرفة",
                accountName = "حسابي",
                roomNameRequired = true,
                externalSetupValid = false,
                modelReady = true,
            ),
        )
        assertFalse(
            memberSetupFirstStepReady(
                roomName = "غرفة",
                accountName = "حسابي",
                roomNameRequired = false,
                externalSetupValid = true,
                modelReady = false,
            ),
        )
    }

    @Test
    fun `mention name is editable and checked for format and duplication`() {
        val members = listOf(member("m1", "ali"), member("m2", "sara"))
        assertNull(mentionSlugError("omar", members))
        assertNull(mentionSlugError("ali", members, excludingMemberId = "m1"))
        assertEquals(
            MemberSetupResult.SLUG_TAKEN,
            mentionSlugError("ALI", members, excludingMemberId = "m2"),
        )
        assertEquals(
            MemberSetupResult.INVALID_SLUG,
            mentionSlugError("ali omar", members),
        )
        assertEquals(
            MemberSetupResult.INVALID_SLUG,
            mentionSlugError("all", members),
        )
        assertEquals(
            MemberSetupResult.INVALID_SLUG,
            mentionSlugError("  ", members),
        )
    }

    @Test
    fun `running or missing room is refused deletion`() {
        assertNull(roomDeleteRefusal(roomExists = true, roomRunning = false))
        assertEquals(
            RoomDeleteResult.ROOM_RUNNING,
            roomDeleteRefusal(roomExists = true, roomRunning = true),
        )
        assertEquals(
            RoomDeleteResult.ROOM_NOT_FOUND,
            roomDeleteRefusal(roomExists = false, roomRunning = false),
        )
    }

    @Test
    fun `deleting a room removes its rows and keeps files and accounts`() {
        runBlocking {
            val workspace = Files.createTempDirectory("sod-room-delete").toFile()
            val keptFile = File(workspace, "keep.txt").apply { writeText("keep") }
            val dao = FakeDao()
            val repository = RoomRepository(dao)
            seedDeleteFixture(dao, workspace.absolutePath)

            repository.deleteRoom("r1")

            // Every r2 row of every kind survives: a delete without its
            // room filter would fail here, not pass green.
            assertEquals(listOf("r2"), dao.rooms.map { it.id })
            assertEquals(listOf("m2"), dao.members.map { it.id })
            assertEquals(listOf("s2"), dao.sessions.map { it.id })
            assertEquals(listOf("msg2"), dao.messages.map { it.id })
            assertEquals(listOf("t2"), dao.tasks.map { it.id })
            assertEquals(listOf("run2"), dao.runs.map { it.id })
            assertEquals(listOf("a2"), dao.approvals.map { it.id })
            assertEquals(listOf("e2"), dao.auditEvents.map { it.id })
            // Accounts and workspace files are not room data.
            assertEquals(listOf("p1"), dao.profiles.map { it.id })
            assertTrue(keptFile.exists())
            assertEquals("keep", keptFile.readText())

            // Late writes for the deleted room are dropped, never stored
            // as orphans: audit, message, member, and run alike.
            repository.audit.append("r1", "RUN_STOPPED", "USER")
            repository.appendMessage("r1", "SYSTEM", null, "late")
            repository.upsertMember(member("m3", "omar"))
            repository.upsertRun(
                RunEntity(
                    id = "run3",
                    roomId = "r1",
                    memberId = "m1",
                    state = "done",
                    startedAtMillis = 2,
                ),
            )
            assertEquals(listOf("e2"), dao.auditEvents.map { it.id })
            assertEquals(listOf("msg2"), dao.messages.map { it.id })
            assertEquals(listOf("m2"), dao.members.map { it.id })
            assertEquals(listOf("run2"), dao.runs.map { it.id })
            workspace.deleteRecursively()
        }
    }

    @Test
    fun `guarded deletion refuses running and missing and always releases the slot`() {
        runBlocking {
            var claimed = false
            var deleted = false
            val claim = {
                if (claimed) {
                    false
                } else {
                    claimed = true
                    true
                }
            }
            val release = { claimed = false }

            // Running: refused before any claim or delete.
            assertEquals(
                RoomDeleteResult.ROOM_RUNNING,
                deleteRoomGuarded(
                    roomExists = { true },
                    roomRunning = true,
                    claimSlot = claim,
                    releaseSlot = release,
                    delete = { deleted = true },
                ),
            )
            assertFalse(claimed)
            assertFalse(deleted)

            // Missing: refused, nothing claimed.
            assertEquals(
                RoomDeleteResult.ROOM_NOT_FOUND,
                deleteRoomGuarded(
                    roomExists = { false },
                    roomRunning = false,
                    claimSlot = claim,
                    releaseSlot = release,
                    delete = { deleted = true },
                ),
            )
            assertFalse(claimed)
            assertFalse(deleted)

            // Slot already held by a run: refused as running.
            claimed = true
            assertEquals(
                RoomDeleteResult.ROOM_RUNNING,
                deleteRoomGuarded(
                    roomExists = { true },
                    roomRunning = false,
                    claimSlot = claim,
                    releaseSlot = release,
                    delete = { deleted = true },
                ),
            )
            assertFalse(deleted)
            claimed = false

            // Success: deletes under the slot and releases it after.
            assertEquals(
                RoomDeleteResult.SUCCESS,
                deleteRoomGuarded(
                    roomExists = { true },
                    roomRunning = false,
                    claimSlot = claim,
                    releaseSlot = release,
                    delete = {
                        assertTrue(claimed)
                        deleted = true
                    },
                ),
            )
            assertTrue(deleted)
            assertFalse(claimed)

            // Failure inside the delete: FAILED, never a throw, and the
            // slot is still released so the room is not wedged.
            assertEquals(
                RoomDeleteResult.FAILED,
                deleteRoomGuarded(
                    roomExists = { true },
                    roomRunning = false,
                    claimSlot = claim,
                    releaseSlot = release,
                    delete = { throw IllegalStateException("disk") },
                ),
            )
            assertFalse(claimed)
        }
    }

    /** One row of every room-scoped kind for r1, plus a second room/profile. */
    private fun seedDeleteFixture(
        dao: FakeDao,
        workspacePath: String,
    ) {
        dao.rooms += roomEntity("r1", "غرفة", workspacePath)
        dao.rooms += roomEntity("r2", "أخرى", "/workspace/other")
        dao.profiles +=
            AccountProfileEntity(
                id = "p1",
                displayName = "حسابي",
                toolId = "opencode",
                configDirRef = "home:opencode:p1",
                sourceLabel = "label",
            )
        dao.members += member("m1", "ali")
        dao.members += member("m2", "sara", roomId = "r2")
        dao.sessions +=
            MemberSessionEntity(
                id = "s1",
                memberId = "m1",
                runtimeId = "opencode",
                sessionId = "session-1",
                state = "active",
                updatedAtMillis = 1,
            )
        dao.messages +=
            RoomMessageEntity(
                id = "msg1",
                roomId = "r1",
                seq = 1,
                authorKind = "USER",
                text = "hello",
                createdAtMillis = 1,
            )
        dao.tasks += TaskEntity(id = "t1", roomId = "r1", title = "task", brief = "brief", state = "open")
        dao.runs += RunEntity(id = "run1", roomId = "r1", memberId = "m1", state = "done", startedAtMillis = 1)
        dao.approvals +=
            ApprovalRecordEntity(
                id = "a1",
                roomId = "r1",
                memberId = "m1",
                description = "action",
                decision = "approved",
            )
        dao.auditEvents +=
            RoomAuditEventEntity(
                id = "e1",
                roomId = "r1",
                type = "ROOM_CREATED",
                actorKind = "USER",
                createdAtMillis = 1,
            )
        seedSecondRoomRows(dao)
    }

    /** One row of every kind for the second room, which must survive. */
    private fun seedSecondRoomRows(dao: FakeDao) {
        dao.sessions +=
            MemberSessionEntity(
                id = "s2",
                memberId = "m2",
                runtimeId = "opencode",
                sessionId = "session-2",
                state = "active",
                updatedAtMillis = 1,
            )
        dao.messages +=
            RoomMessageEntity(
                id = "msg2",
                roomId = "r2",
                seq = 1,
                authorKind = "USER",
                text = "keep",
                createdAtMillis = 1,
            )
        dao.tasks += TaskEntity(id = "t2", roomId = "r2", title = "task", brief = "brief", state = "open")
        dao.runs += RunEntity(id = "run2", roomId = "r2", memberId = "m2", state = "done", startedAtMillis = 1)
        dao.approvals +=
            ApprovalRecordEntity(
                id = "a2",
                roomId = "r2",
                memberId = "m2",
                description = "action",
                decision = "approved",
            )
        dao.auditEvents +=
            RoomAuditEventEntity(
                id = "e2",
                roomId = "r2",
                type = "ROOM_CREATED",
                actorKind = "USER",
                createdAtMillis = 1,
            )
    }

    private fun roomEntity(
        id: String,
        title: String,
        workspacePath: String,
    ): RoomEntity =
        RoomEntity(
            id = id,
            title = title,
            workspacePath = workspacePath,
            state = "active",
            createdAtMillis = 1,
            updatedAtMillis = 1,
        )

    /** In-memory DAO keeping every row deletion touches. */
    @Suppress("TooManyFunctions") // The whole RoomDao surface, in memory.
    private class FakeDao : RoomDao {
        val rooms = mutableListOf<RoomEntity>()
        val profiles = mutableListOf<AccountProfileEntity>()
        val members = mutableListOf<MemberEntity>()
        val sessions = mutableListOf<MemberSessionEntity>()
        val messages = mutableListOf<RoomMessageEntity>()
        val tasks = mutableListOf<TaskEntity>()
        val runs = mutableListOf<RunEntity>()
        val approvals = mutableListOf<ApprovalRecordEntity>()
        val auditEvents = mutableListOf<RoomAuditEventEntity>()

        override fun observeRooms(): Flow<List<RoomEntity>> = flowOf(rooms.toList())

        override suspend fun room(roomId: String): RoomEntity? = rooms.firstOrNull { it.id == roomId }

        override suspend fun upsertRoom(room: RoomEntity) {
            rooms.removeAll { it.id == room.id }
            rooms += room
        }

        override suspend fun updateRoomLimits(
            roomId: String,
            maxHops: Int,
            maxTurnsPerUserMessage: Int,
        ): Int {
            val index = rooms.indexOfFirst { it.id == roomId }
            if (index < 0) return 0
            rooms[index] =
                rooms[index].copy(
                    maxHops = maxHops,
                    maxTurnsPerUserMessage = maxTurnsPerUserMessage,
                )
            return 1
        }

        override suspend fun deleteRoom(roomId: String) {
            rooms.removeAll { it.id == roomId }
        }

        override suspend fun upsertAccountProfile(profile: AccountProfileEntity) {
            profiles.removeAll { it.id == profile.id }
            profiles += profile
        }

        override fun observeAccountProfiles(): Flow<List<AccountProfileEntity>> = flowOf(profiles.toList())

        override suspend fun accountProfile(profileId: String): AccountProfileEntity? = profiles.firstOrNull { it.id == profileId }

        override suspend fun accountProfiles(): List<AccountProfileEntity> = profiles.toList()

        override suspend fun upsertMember(member: MemberEntity) {
            members.removeAll { it.id == member.id }
            members += member
        }

        override fun observeMembers(roomId: String): Flow<List<MemberEntity>> = flowOf(members.filter { it.roomId == roomId })

        override suspend fun members(roomId: String): List<MemberEntity> = members.filter { it.roomId == roomId }

        override fun observeAllMembers(): Flow<List<MemberEntity>> = flowOf(members.toList())

        override suspend fun member(memberId: String): MemberEntity? = members.firstOrNull { it.id == memberId }

        override suspend fun deleteMember(memberId: String) {
            members.removeAll { it.id == memberId }
        }

        override suspend fun deleteMembersOfRoom(roomId: String) {
            members.removeAll { it.roomId == roomId }
        }

        override suspend fun clearOtherLeaders(
            roomId: String,
            exceptMemberId: String,
        ) = Unit

        override suspend fun updateLastSeenSeq(
            memberId: String,
            seq: Long,
        ) = Unit

        override suspend fun upsertMemberSession(session: MemberSessionEntity) {
            sessions.removeAll { it.id == session.id }
            sessions += session
        }

        override suspend fun latestMemberSession(memberId: String): MemberSessionEntity? = sessions.lastOrNull { it.memberId == memberId }

        override suspend fun deleteMemberSessions(memberId: String) {
            sessions.removeAll { it.memberId == memberId }
        }

        override suspend fun deleteMemberSessionsOfRoom(roomId: String) {
            val memberIds = members.filter { it.roomId == roomId }.map { it.id }.toSet()
            sessions.removeAll { it.memberId in memberIds }
        }

        override suspend fun insertMessage(message: RoomMessageEntity) {
            messages += message
        }

        override suspend fun maxSeq(roomId: String): Long = messages.filter { it.roomId == roomId }.maxOfOrNull { it.seq } ?: 0L

        override fun observeMessages(roomId: String): Flow<List<RoomMessageEntity>> = flowOf(messages.filter { it.roomId == roomId })

        override suspend fun messages(roomId: String): List<RoomMessageEntity> = messages.filter { it.roomId == roomId }

        override suspend fun messagesAfter(
            roomId: String,
            afterSeq: Long,
        ): List<RoomMessageEntity> = messages.filter { it.roomId == roomId && it.seq > afterSeq }

        override suspend fun deleteMessagesOfRoom(roomId: String) {
            messages.removeAll { it.roomId == roomId }
        }

        override suspend fun upsertTask(task: TaskEntity) {
            tasks.removeAll { it.id == task.id }
            tasks += task
        }

        override fun observeTasks(roomId: String): Flow<List<TaskEntity>> = flowOf(tasks.filter { it.roomId == roomId })

        override suspend fun runs(roomId: String): List<RunEntity> = runs.filter { it.roomId == roomId }

        override suspend fun run(runId: String): RunEntity? = runs.firstOrNull { it.id == runId }

        override fun observeInterruptedRuns(roomId: String): Flow<List<RunEntity>> = flowOf(emptyList())

        override suspend fun upsertRun(run: RunEntity) {
            runs.removeAll { it.id == run.id }
            runs += run
        }

        override suspend fun transitionRunState(
            runId: String,
            fromState: String,
            toState: String,
        ): Int = 0

        override suspend fun unfinishedRuns(): List<RunEntity> = emptyList()

        override suspend fun deleteTasksOfRoom(roomId: String) {
            tasks.removeAll { it.roomId == roomId }
        }

        override suspend fun deleteRunsOfRoom(roomId: String) {
            runs.removeAll { it.roomId == roomId }
        }

        override suspend fun upsertApprovalRecord(record: ApprovalRecordEntity) {
            approvals.removeAll { it.id == record.id }
            approvals += record
        }

        override fun observeApprovalRecords(roomId: String): Flow<List<ApprovalRecordEntity>> =
            flowOf(approvals.filter { it.roomId == roomId })

        override suspend fun approvalRecords(roomId: String): List<ApprovalRecordEntity> = approvals.filter { it.roomId == roomId }

        override suspend fun deleteApprovalRecordsOfRoom(roomId: String) {
            approvals.removeAll { it.roomId == roomId }
        }

        override suspend fun insertAuditEvent(event: RoomAuditEventEntity) {
            auditEvents += event
        }

        override fun observeAuditEvents(roomId: String): Flow<List<RoomAuditEventEntity>> =
            flowOf(auditEvents.filter { it.roomId == roomId })

        override suspend fun auditEvents(roomId: String): List<RoomAuditEventEntity> = auditEvents.filter { it.roomId == roomId }

        override suspend fun deleteAuditEventsOfRoom(roomId: String) {
            auditEvents.removeAll { it.roomId == roomId }
        }
    }
}
