package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.core.security.SecretRedaction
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
import com.yugahashimoto.andcode.data.room.SodRoomDatabase
import com.yugahashimoto.andcode.data.room.TaskEntity
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 5f: redaction report and new secret shapes, header/question-option
 * scrubbing, repository-enforced redaction, append-only audit with filter
 * and redacted export, mention completion, and conversation helpers. All
 * "secrets" here are synthetic shapes, never real credentials.
 */
class RoomPhase5fTest {
    private val fakeGithub = "ghp_" + "A".repeat(36)
    private val fakeJwt =
        "eyJ" + "a".repeat(12) + "." + "b".repeat(12) + "." + "c".repeat(12)

    @Test
    fun `redactWithReport counts kinds and is idempotent`() {
        val text = "token $fakeGithub and jwt $fakeJwt and again $fakeGithub"
        val report = SecretRedaction.redactWithReport(text)
        assertEquals(3, report.totalCount)
        assertEquals(2, report.countsByKind[SecretRedaction.SecretKind.GITHUB_TOKEN])
        assertEquals(1, report.countsByKind[SecretRedaction.SecretKind.JWT])
        assertFalse(report.text.contains(fakeGithub))
        assertFalse(report.text.contains(fakeJwt))
        val second = SecretRedaction.redactWithReport(report.text)
        assertEquals(0, second.totalCount)
        assertEquals(report.text, second.text)
    }

    @Test
    fun `new provider shapes are scrubbed`() {
        val cases =
            mapOf(
                ("AIza" + "B".repeat(35)) to SecretRedaction.SecretKind.GOOGLE_API_KEY,
                ("ya29." + "C".repeat(20)) to SecretRedaction.SecretKind.GOOGLE_OAUTH_TOKEN,
                ("glpat-" + "D".repeat(20)) to SecretRedaction.SecretKind.GITLAB_TOKEN,
                ("xoxb-" + "1".repeat(12)) to SecretRedaction.SecretKind.SLACK_TOKEN,
                ("AKIA" + "E".repeat(16)) to SecretRedaction.SecretKind.AWS_ACCESS_KEY,
                ("123456789:" + "F".repeat(35)) to SecretRedaction.SecretKind.TELEGRAM_BOT_TOKEN,
            )
        cases.forEach { (secret, kind) ->
            val report = SecretRedaction.redactWithReport("leaked $secret here")
            assertEquals(kind, report.countsByKind.keys.single())
            assertFalse(report.text.contains(secret))
        }
    }

    @Test
    fun `pem private key block is scrubbed whole`() {
        val pem =
            "before\n-----BEGIN RSA PRIVATE KEY-----\n" +
                "G".repeat(64) + "\n-----END RSA PRIVATE KEY-----\nafter"
        val report = SecretRedaction.redactWithReport(pem)
        assertEquals(1, report.countsByKind[SecretRedaction.SecretKind.PRIVATE_KEY])
        assertFalse(report.text.contains("G".repeat(64)))
        assertTrue(report.text.contains("before"))
        assertTrue(report.text.contains("after"))
    }

    @Test
    fun `prose credentials in english and arabic are scrubbed`() {
        val english = SecretRedaction.redactWithReport("the password is hunter2x please")
        assertEquals(1, english.countsByKind[SecretRedaction.SecretKind.PROSE_CREDENTIAL])
        assertFalse(english.text.contains("hunter2x"))
        val arabic = SecretRedaction.redactWithReport("كلمة السر هي سرّي123 لا تشاركها")
        assertEquals(1, arabic.countsByKind[SecretRedaction.SecretKind.PROSE_CREDENTIAL])
        assertFalse(arabic.text.contains("سرّي123"))
        // Ordinary prose about tokens stays readable.
        assertEquals(
            "the token is expired",
            SecretRedaction.redact("the token is expired"),
        )
        assertFalse(SecretRedaction.hasSecret("the token is expired"))
    }

    @Test
    fun `context packet header name and role are scrubbed with a report`() {
        val member =
            RoomMember(
                id = "m1",
                displayName = "Helper $fakeGithub",
                mentionSlug = "helper",
                role = "reviewer, password is hunter2x",
                accountProfileId = "p1",
                toolId = "opencode",
            )
        val built =
            RoomContextBuilder.buildWithReport(
                member = member,
                roomSummary = "",
                delta = emptyList(),
                membersById = mapOf(member.id to member),
                taskText = "do the thing",
                kind = HandoffKind.ASK,
                charBudget = 6_000,
            )
        assertFalse(built.text.contains(fakeGithub))
        assertFalse(built.text.contains("hunter2x"))
        assertTrue(built.redaction.hasSecrets)
    }

    @Test
    fun `approval broker scrubs description and question options`() =
        runTest {
            val broker = RoomApprovalBroker()
            val waiting =
                async {
                    broker.awaitDecision(
                        PendingRoomApproval(
                            id = "a1",
                            roomId = "r1",
                            memberId = "m1",
                            memberSlug = "helper",
                            memberName = "Helper $fakeGithub",
                            kind = PendingRoomApproval.Kind.QUESTION,
                            description = "use $fakeJwt ?",
                            options = listOf("yes $fakeGithub", "no"),
                        ),
                    )
                }
            val pending = broker.pending.first { it.isNotEmpty() }.single()
            assertFalse(pending.memberName.contains(fakeGithub))
            assertFalse(pending.description.contains(fakeJwt))
            assertFalse(pending.options.first().contains(fakeGithub))
            broker.decide("a1", RoomApprovalDecision.Reject)
            waiting.await()
        }

    @Test
    fun `manual broker scrubs the packet and reports the count`() =
        runTest {
            val broker = RoomManualBroker()
            val waiting =
                async {
                    broker.awaitDecision(
                        PendingManualTask(
                            id = "t1",
                            roomId = "r1",
                            memberId = "m1",
                            memberSlug = "helper",
                            memberName = "Helper",
                            preset = "glm",
                            kind = HandoffKind.ASK,
                            packet = "task with $fakeGithub inside",
                        ),
                    )
                }
            val pending = broker.pending.first { it.isNotEmpty() }.single()
            assertFalse(pending.packet.contains(fakeGithub))
            assertEquals(1, pending.redactionCount)
            broker.decide("t1", ManualTaskDecision.Cancelled)
            waiting.await()
        }

    @Test
    fun `mention completion queries and applies at the cursor`() {
        assertEquals("hel", MentionParser.completionQuery("ask @hel", 8))
        assertEquals("", MentionParser.completionQuery("ask @", 5))
        assertNull(MentionParser.completionQuery("mail a@hel", 10))
        assertNull(MentionParser.completionQuery("no mention", 4))
        val (text, cursor) = MentionParser.applyCompletion("ask @hel please", 8, "helper")
        assertEquals("ask @helper  please", text)
        assertEquals(12, cursor)
    }

    @Test
    fun `audit filter and export are structured and redacted`() {
        val events =
            listOf(
                auditEvent("1", RoomAuditType.ROOM_CREATED, detail = "room $fakeGithub"),
                auditEvent(
                    "2",
                    RoomAuditType.APPROVAL_DECIDED,
                    memberId = "m1",
                    decision = "approved-once",
                    riskClass = "DANGEROUS",
                ),
                auditEvent("3", RoomAuditType.REDACTION_APPLIED, memberId = "m1", redactionCount = 2),
            )
        val approvals =
            RoomAuditFilter(category = RoomAuditType.Category.APPROVALS).apply(events)
        assertEquals(listOf("2"), approvals.map { it.id })
        val byMember = RoomAuditFilter(memberId = "m1").apply(events)
        assertEquals(listOf("2", "3"), byMember.map { it.id })

        val markdown = RoomAuditExport.toMarkdown("Room $fakeGithub", events, 0L)
        assertFalse(markdown.contains(fakeGithub))
        assertTrue(markdown.contains("APPROVAL_DECIDED"))
        assertTrue(markdown.contains("DANGEROUS"))
        val json = RoomAuditExport.toJson("Room", events, 0L)
        assertFalse(json.contains(fakeGithub))
        assertTrue(json.contains("\"type\": \"REDACTION_APPLIED\""))
        assertTrue(json.contains("\"redactionCount\": 2"))
    }

    @Test
    fun `repository enforces redaction and audits the scrub`() =
        runTest {
            val dao = FakeDao()
            val repository = RoomRepository(dao, clock = { 1_000L })
            repository.upsertMember(
                MemberEntity(
                    id = "m1",
                    roomId = "r1",
                    displayName = "Helper $fakeGithub",
                    mentionSlug = "helper",
                    role = "password is hunter2x",
                    accountProfileId = "p1",
                    toolId = "opencode",
                    permission = "WRITE_WITH_APPROVAL",
                ),
            )
            val stored = dao.members.single()
            assertFalse(stored.displayName.contains(fakeGithub))
            assertFalse(stored.role.contains("hunter2x"))

            val message =
                repository.appendMessage("r1", "MEMBER", "m1", "leaked $fakeJwt")
            assertFalse(message.text.contains(fakeJwt))
            // Member scrub + message scrub each land a redaction audit event,
            // count and kinds only - never the secret.
            val redactions = dao.auditEvents.filter { it.type == "REDACTION_APPLIED" }
            assertEquals(2, redactions.size)
            assertTrue(redactions.all { it.redactionCount > 0 })
            assertFalse(redactions.any { it.detail.contains(fakeGithub) })

            repository.upsertApprovalRecord(
                ApprovalRecordEntity(
                    id = "a1",
                    roomId = "r1",
                    memberId = "m1",
                    description = "run with $fakeGithub",
                    decision = "rejected",
                    decidedAtMillis = 2_000L,
                ),
            )
            assertFalse(dao.approvals.single().description.contains(fakeGithub))
            assertEquals(1, repository.audit.approvals("r1").size)
        }

    @Test
    fun `audit store bounds and scrubs detail`() =
        runTest {
            val dao = FakeDao()
            val repository = RoomRepository(dao, clock = { 5L })
            val event =
                repository.audit.append(
                    roomId = "r1",
                    type = RoomAuditType.MANUAL_IMPORTED.name,
                    actorKind = "USER",
                    detail = "x".repeat(900) + fakeGithub,
                )
            assertTrue(event.detail.length <= 500)
            assertFalse(event.detail.contains(fakeGithub))
        }

    @Test
    fun `database migrates v2 to v3`() {
        assertEquals(2, SodRoomDatabase.MIGRATION_2_3.startVersion)
        assertEquals(3, SodRoomDatabase.MIGRATION_2_3.endVersion)
    }

    @Test
    fun `conversation helpers are stable`() {
        assertEquals(memberColor("m1"), memberColor("m1"))
        assertEquals("AB", memberInitials("Abdo B"))
        assertEquals("ع", memberInitials("عبدو"))
        assertEquals("?", memberInitials("  "))
        assertEquals("5:00", formatCountdown(300_000L))
        assertEquals("0:01", formatCountdown(1L))
    }

    private fun auditEvent(
        id: String,
        type: RoomAuditType,
        memberId: String? = null,
        decision: String? = null,
        riskClass: String? = null,
        redactionCount: Int = 0,
        detail: String = "",
    ): RoomAuditEventEntity =
        RoomAuditEventEntity(
            id = id,
            roomId = "r1",
            type = type.name,
            actorKind = "USER",
            memberId = memberId,
            memberSlug = memberId?.let { "helper" },
            decision = decision,
            riskClass = riskClass,
            redactionCount = redactionCount,
            redactionKinds = if (redactionCount > 0) "JWT×$redactionCount" else "",
            detail = detail,
            createdAtMillis = id.toLong(),
        )

    /** In-memory DAO: only the surfaces 5f touches keep state. */
    private class FakeDao : RoomDao {
        val members = mutableListOf<MemberEntity>()
        val messages = mutableListOf<RoomMessageEntity>()
        val approvals = mutableListOf<ApprovalRecordEntity>()
        val auditEvents = mutableListOf<RoomAuditEventEntity>()

        override fun observeRooms(): Flow<List<RoomEntity>> = flowOf(emptyList())

        override suspend fun room(roomId: String): RoomEntity? =
            RoomEntity(
                id = roomId,
                title = "room",
                workspacePath = "/workspace/room",
                state = "active",
                createdAtMillis = 1,
                updatedAtMillis = 1,
            )

        override suspend fun upsertRoom(room: RoomEntity) = Unit

        override suspend fun updateRoomLimits(
            roomId: String,
            maxHops: Int,
            maxTurnsPerUserMessage: Int,
        ) = 0

        override suspend fun upsertAccountProfile(profile: AccountProfileEntity) = Unit

        override fun observeAccountProfiles(): Flow<List<AccountProfileEntity>> = flowOf(emptyList())

        override suspend fun accountProfiles(): List<AccountProfileEntity> = emptyList()

        override suspend fun accountProfile(profileId: String): AccountProfileEntity? = null

        override suspend fun upsertMember(member: MemberEntity) {
            members.removeAll { it.id == member.id }
            members += member
        }

        override fun observeMembers(roomId: String): Flow<List<MemberEntity>> = flowOf(members.toList())

        override suspend fun members(roomId: String): List<MemberEntity> = members.toList()

        override fun observeAllMembers(): Flow<List<MemberEntity>> = flowOf(members.toList())

        override suspend fun member(memberId: String): MemberEntity? = members.firstOrNull { it.id == memberId }

        override suspend fun deleteMember(memberId: String) {
            members.removeAll { it.id == memberId }
        }

        override suspend fun clearOtherLeaders(
            roomId: String,
            exceptMemberId: String,
        ) = Unit

        override suspend fun updateLastSeenSeq(
            memberId: String,
            seq: Long,
        ) = Unit

        override suspend fun upsertMemberSession(session: MemberSessionEntity) = Unit

        override suspend fun latestMemberSession(memberId: String): MemberSessionEntity? = null

        override suspend fun deleteMemberSessions(memberId: String) = Unit

        override suspend fun deleteRoom(roomId: String) = Unit

        override suspend fun deleteMembersOfRoom(roomId: String) = Unit

        override suspend fun deleteMemberSessionsOfRoom(roomId: String) = Unit

        override suspend fun deleteMessagesOfRoom(roomId: String) = Unit

        override suspend fun deleteTasksOfRoom(roomId: String) = Unit

        override suspend fun deleteRunsOfRoom(roomId: String) = Unit

        override suspend fun deleteApprovalRecordsOfRoom(roomId: String) = Unit

        override suspend fun deleteAuditEventsOfRoom(roomId: String) = Unit

        override suspend fun insertMessage(message: RoomMessageEntity) {
            messages += message
        }

        override suspend fun maxSeq(roomId: String): Long = messages.filter { it.roomId == roomId }.maxOfOrNull { it.seq } ?: 0L

        override fun observeMessages(roomId: String): Flow<List<RoomMessageEntity>> = flowOf(messages.toList())

        override suspend fun messages(roomId: String): List<RoomMessageEntity> = messages.toList()

        override suspend fun messagesAfter(
            roomId: String,
            afterSeq: Long,
        ): List<RoomMessageEntity> = messages.filter { it.seq > afterSeq }

        override suspend fun upsertTask(task: TaskEntity) = Unit

        override fun observeTasks(roomId: String): Flow<List<TaskEntity>> = flowOf(emptyList())

        override suspend fun runs(roomId: String): List<RunEntity> = emptyList()

        override suspend fun run(runId: String): RunEntity? = null

        override fun observeInterruptedRuns(roomId: String): Flow<List<RunEntity>> = flowOf(emptyList())

        override suspend fun upsertRun(run: RunEntity) = Unit

        override suspend fun transitionRunState(
            runId: String,
            fromState: String,
            toState: String,
        ): Int = 0

        override suspend fun unfinishedRuns(): List<RunEntity> = emptyList()

        override suspend fun upsertApprovalRecord(record: ApprovalRecordEntity) {
            approvals += record
        }

        override fun observeApprovalRecords(roomId: String): Flow<List<ApprovalRecordEntity>> = flowOf(approvals.toList())

        override suspend fun approvalRecords(roomId: String): List<ApprovalRecordEntity> = approvals.toList()

        override suspend fun insertAuditEvent(event: RoomAuditEventEntity) {
            auditEvents += event
        }

        override fun observeAuditEvents(roomId: String): Flow<List<RoomAuditEventEntity>> = flowOf(auditEvents.reversed())

        override suspend fun auditEvents(roomId: String): List<RoomAuditEventEntity> = auditEvents.toList()
    }
}
