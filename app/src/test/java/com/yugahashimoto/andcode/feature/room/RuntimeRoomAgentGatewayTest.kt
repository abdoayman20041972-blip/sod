package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodeModel
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeProvider
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.data.connection.ConnectionProfile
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
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RateLimitGroup
import com.yugahashimoto.andcode.runtime.RateLimitWindow
import com.yugahashimoto.andcode.runtime.RuntimeCapabilities
import com.yugahashimoto.andcode.runtime.RuntimeConnectionStore
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.SubscriptionRateLimit
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import com.yugahashimoto.andcode.runtime.local.AgentAccountStore
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

@Suppress("LargeClass", "TooManyFunctions") // One gateway surface, fakes included; split by phase if it grows further.
class RuntimeRoomAgentGatewayTest {
    private class FakeDao : RoomDao {
        val runs = mutableListOf<RunEntity>()
        val sessions = mutableListOf<MemberSessionEntity>()
        val approvals = mutableListOf<ApprovalRecordEntity>()
        val auditEvents = mutableListOf<RoomAuditEventEntity>()

        /** Explicit profiles by id; a null value means the profile is deleted. */
        val profiles = mutableMapOf<String, AccountProfileEntity?>()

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

        override suspend fun upsertMember(member: MemberEntity) = Unit

        override fun observeMembers(roomId: String): Flow<List<MemberEntity>> = flowOf(emptyList())

        override suspend fun members(roomId: String): List<MemberEntity> = emptyList()

        override suspend fun accountProfile(profileId: String): AccountProfileEntity? {
            if (profiles.containsKey(profileId)) return profiles[profileId]
            // Default: a valid isolated profile whose id encodes its tool,
            // e.g. "acct-codex" -> home:codex:acct-codex.
            val toolId = profileId.removePrefix("acct-")
            return AccountProfileEntity(
                id = profileId,
                displayName = profileId,
                toolId = toolId,
                providerId = null,
                configDirRef = "home:$toolId:$profileId",
                sourceLabel = "test",
            )
        }

        override suspend fun updateLastSeenSeq(
            memberId: String,
            seq: Long,
        ) = Unit

        override suspend fun upsertMemberSession(session: MemberSessionEntity) {
            sessions += session
        }

        override suspend fun latestMemberSession(memberId: String): MemberSessionEntity? =
            sessions.filter { it.memberId == memberId }.maxByOrNull { it.generation }

        override suspend fun insertMessage(message: RoomMessageEntity) = Unit

        override suspend fun maxSeq(roomId: String): Long = 0L

        override fun observeMessages(roomId: String): Flow<List<RoomMessageEntity>> = flowOf(emptyList())

        override suspend fun messages(roomId: String): List<RoomMessageEntity> = emptyList()

        override suspend fun messagesAfter(
            roomId: String,
            afterSeq: Long,
        ): List<RoomMessageEntity> = emptyList()

        override suspend fun upsertTask(task: TaskEntity) = Unit

        override suspend fun upsertRun(run: RunEntity) {
            runs.removeAll { it.id == run.id }
            runs += run
        }

        override suspend fun unfinishedRuns(): List<RunEntity> = runs.filter { it.state in setOf("sending", "running", "resume-claimed") }

        override suspend fun run(runId: String): RunEntity? = runs.firstOrNull { it.id == runId }

        override fun observeInterruptedRuns(roomId: String): Flow<List<RunEntity>> =
            flowOf(runs.filter { it.roomId == roomId && it.state == "interrupted" })

        override suspend fun transitionRunState(
            runId: String,
            fromState: String,
            toState: String,
        ): Int {
            val index = runs.indexOfFirst { it.id == runId && it.state == fromState }
            if (index < 0) return 0
            runs[index] = runs[index].copy(state = toState)
            return 1
        }

        override suspend fun upsertApprovalRecord(record: ApprovalRecordEntity) {
            approvals += record
        }

        override fun observeTasks(roomId: String): Flow<List<TaskEntity>> = flowOf(emptyList())

        override suspend fun runs(roomId: String): List<RunEntity> = runs.toList()

        // Phase 5e member/profile surface (the fake keeps no members).
        override fun observeAllMembers(): Flow<List<MemberEntity>> = flowOf(emptyList())

        override suspend fun member(memberId: String): MemberEntity? =
            MemberEntity(
                id = memberId,
                roomId = "room",
                displayName = memberId,
                mentionSlug = memberId,
                role = "member",
                accountProfileId = "acct-opencode",
                toolId = "opencode",
                permission = "WRITE_WITH_APPROVAL",
            )

        override suspend fun deleteMember(memberId: String) = Unit

        override suspend fun clearOtherLeaders(
            roomId: String,
            exceptMemberId: String,
        ) = Unit

        override suspend fun deleteMemberSessions(memberId: String) = Unit

        override suspend fun deleteRoom(roomId: String) = Unit

        override suspend fun deleteMembersOfRoom(roomId: String) = Unit

        override suspend fun deleteMemberSessionsOfRoom(roomId: String) = Unit

        override suspend fun deleteMessagesOfRoom(roomId: String) = Unit

        override suspend fun deleteTasksOfRoom(roomId: String) = Unit

        override suspend fun deleteRunsOfRoom(roomId: String) = Unit

        override suspend fun deleteApprovalRecordsOfRoom(roomId: String) = Unit

        override suspend fun deleteAuditEventsOfRoom(roomId: String) = Unit

        // Phase 5f audit trail: append-only in the fake too.
        override suspend fun insertAuditEvent(event: RoomAuditEventEntity) {
            auditEvents += event
        }

        override fun observeAuditEvents(roomId: String): Flow<List<RoomAuditEventEntity>> =
            flowOf(auditEvents.filter { it.roomId == roomId }.reversed())

        override suspend fun auditEvents(roomId: String): List<RoomAuditEventEntity> = auditEvents.filter { it.roomId == roomId }

        override fun observeApprovalRecords(roomId: String): Flow<List<ApprovalRecordEntity>> =
            flowOf(approvals.filter { it.roomId == roomId }.reversed())

        override suspend fun approvalRecords(roomId: String): List<ApprovalRecordEntity> = approvals.filter { it.roomId == roomId }
    }

    private class FakeTarget(
        override val agent: LocalAgent? = LocalAgent.OPEN_CODE,
        override val type: RuntimeType = RuntimeType.LOCAL,
        override val kind: BackendKind = BackendKind.LOCAL,
        override val capabilities: RuntimeCapabilities =
            RuntimeCapabilities(permissions = true, questions = true),
        override val rateLimits: StateFlow<SubscriptionRateLimit?> =
            MutableStateFlow<SubscriptionRateLimit?>(null).asStateFlow(),
    ) : RuntimeTarget {
        override val id: String = agent?.targetId ?: "remote-1"
        override val displayName: String = "Fake"
        override val state: StateFlow<RuntimeState> =
            MutableStateFlow<RuntimeState>(RuntimeState.Connected("test")).asStateFlow()

        val eventFlow = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 64)
        val messages = mutableListOf<OpenCodeMessage>()
        val sentPrompts = mutableListOf<PromptRequest>()
        val permissionResponses = mutableListOf<Pair<String, PermissionResponse>>()
        var createdSessions = 0
        var onSend: (suspend FakeTarget.(String) -> Unit)? = null

        override suspend fun health(): OpenCodeHealth = OpenCodeHealth(true, "test")

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = emptyList()

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession {
            createdSessions++
            return OpenCodeSession(id = "session-$createdSessions", directory = directory)
        }

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> = messages.toList()

        var catalog: ProviderCatalog = ProviderCatalog()

        override suspend fun listProviders(): ProviderCatalog = catalog

        override suspend fun listAgents() = emptyList<com.yugahashimoto.andcode.core.api.OpenCodeAgent>()

        override suspend fun sendMessage(
            sessionId: String,
            request: PromptRequest,
        ) {
            sentPrompts += request
            messages += message("user-${sentPrompts.size}", sessionId, "user", request.text)
            onSend?.invoke(this, sessionId)
        }

        override suspend fun abortSession(sessionId: String): Boolean = true

        override suspend fun respondToPermission(
            sessionId: String,
            permissionId: String,
            response: PermissionResponse,
            remember: Boolean,
        ): Boolean {
            permissionResponses += permissionId to response
            return true
        }

        override fun events(): Flow<OpenCodeEvent> = eventFlow

        override suspend fun connect(): Result<OpenCodeHealth> = Result.success(health())

        override fun disconnect() = Unit

        override suspend fun listWorkspaces(): List<WorkspaceRef> = emptyList()

        fun reply(
            sessionId: String,
            id: String,
            text: String,
        ) {
            messages += message(id, sessionId, "assistant", text, completed = 2L)
        }

        private fun message(
            id: String,
            sessionId: String,
            role: String,
            text: String,
            completed: Long? = null,
        ) = OpenCodeMessage(
            info =
                OpenCodeMessageInfo(
                    id = id,
                    sessionId = sessionId,
                    role = role,
                    time = OpenCodeTime(created = 1L, completed = completed),
                ),
            parts = listOf(OpenCodePart(type = "text", text = text)),
        )
    }

    private class FakeStore : RuntimeConnectionStore {
        override var selectedRuntimeId: String? = null

        override fun connections(): List<ConnectionProfile> = emptyList()

        override fun upsertConnection(profile: ConnectionProfile) = Unit

        override fun deleteConnection(id: String) = Unit
    }

    private fun member(
        toolId: String = "opencode",
        providerId: String? = "opencode",
        modelId: String? = "free-model",
        slug: String = "منفذ",
    ) = RoomMember(
        id = "member-$slug",
        displayName = slug,
        mentionSlug = slug,
        role = "implementer",
        accountProfileId = "acct-$toolId",
        toolId = toolId,
        providerId = providerId,
        modelId = modelId,
    )

    private fun gateway(
        target: FakeTarget,
        dao: FakeDao = FakeDao(),
        broker: RoomApprovalBroker = RoomApprovalBroker(),
        additionalTargets: List<FakeTarget> = emptyList(),
        manual: RoomManualBroker = RoomManualBroker(),
    ): RuntimeRoomAgentGateway {
        val registry =
            RuntimeRegistry(
                store = FakeStore(),
                localTarget = target,
                additionalTargets = additionalTargets,
            )
        return RuntimeRoomAgentGateway(
            registry = registry,
            repository = RoomRepository(dao),
            roomId = "room-1",
            workspacePath = "/workspace/sod-rooms/test",
            approvals = broker,
            manual = manual,
            ensureLocalRuntime = { null },
            approvalTimeoutMillis = 5_000,
            pollIntervalMillis = 10,
        )
    }

    private fun request(
        readOnly: Boolean = false,
        member: RoomMember = member(),
    ) = RoomTurnRequest(
        member = member,
        contextPacket = "do the task",
        kind = HandoffKind.DELEGATE,
        readOnly = readOnly,
    )

    @Test
    fun `reply is extracted against the baseline and the session is reused`() =
        runTest {
            val target = FakeTarget()
            target.onSend = { sessionId ->
                reply(sessionId, "a-${sentPrompts.size}", "done ${sentPrompts.size} [FINAL]")
                eventFlow.emit(OpenCodeEvent.SessionIdle(sessionId))
            }
            val dao = FakeDao()
            val gateway = gateway(target, dao)

            val first = gateway.runTurn(request())
            val second = gateway.runTurn(request())

            assertEquals(RoomTurnResult.Reply("done 1 [FINAL]"), first)
            assertEquals(RoomTurnResult.Reply("done 2 [FINAL]"), second)
            assertEquals(1, target.createdSessions)
            assertEquals("opencode", target.sentPrompts.first().providerId)
            assertEquals("free-model", target.sentPrompts.first().modelId)
            assertTrue(dao.runs.all { it.state == RuntimeRoomAgentGateway.RUN_COMPLETED })
        }

    @Test
    fun `permission waits for the user card and approves once only`() =
        runTest {
            val target = FakeTarget()
            target.onSend = { sessionId ->
                eventFlow.emit(
                    OpenCodeEvent.PermissionAsked(
                        PermissionRequest(
                            id = "perm-1",
                            sessionId = sessionId,
                            permission = "edit",
                            patterns = listOf("/workspace/sod-rooms/test/file.txt"),
                        ),
                    ),
                )
            }
            val dao = FakeDao()
            val broker = RoomApprovalBroker()
            val gateway = gateway(target, dao, broker)

            val turn = async { gateway.runTurn(request()) }
            val pending = withTimeout(5_000) { broker.pending.first { it.isNotEmpty() } }.first()
            assertEquals("منفذ", pending.memberSlug)
            broker.decide(pending.id, RoomApprovalDecision.ApproveOnce)
            // The member finishes after the approval lands.
            target.reply("session-1", "a-1", "file written [FINAL]")
            target.eventFlow.emit(OpenCodeEvent.SessionIdle("session-1"))

            assertEquals(RoomTurnResult.Reply("file written [FINAL]"), withTimeout(5_000) { turn.await() })
            assertEquals(listOf("perm-1" to PermissionResponse.ONCE), target.permissionResponses)
            assertEquals(
                listOf(RuntimeRoomAgentGateway.DECISION_APPROVED_ONCE),
                dao.approvals.map { it.decision },
            )
        }

    @Test
    fun `read-only turn rejects every permission and uses the plan agent`() =
        runTest {
            val target = FakeTarget()
            target.onSend = { sessionId ->
                eventFlow.emit(
                    OpenCodeEvent.PermissionAsked(
                        PermissionRequest(id = "perm-1", sessionId = sessionId, permission = "bash"),
                    ),
                )
                reply(sessionId, "a-1", "opinion only")
                eventFlow.emit(OpenCodeEvent.SessionIdle(sessionId))
            }
            val dao = FakeDao()
            val result = gateway(target, dao).runTurn(request(readOnly = true))

            assertEquals(RoomTurnResult.Reply("opinion only"), result)
            assertEquals("plan", target.sentPrompts.first().agent)
            // Give the launched permission handler a chance to land.
            withTimeout(5_000) {
                while (target.permissionResponses.isEmpty()) {
                    kotlinx.coroutines.delay(10)
                }
            }
            assertEquals(listOf("perm-1" to PermissionResponse.REJECT), target.permissionResponses)
            assertEquals(
                listOf(RuntimeRoomAgentGateway.DECISION_REJECTED_READ_ONLY),
                dao.approvals.map { it.decision },
            )
        }

    @Test
    fun `write turn uses the build agent explicitly`() =
        runTest {
            val target = FakeTarget()
            target.onSend = { sessionId ->
                reply(sessionId, "a-1", "built [FINAL]")
                eventFlow.emit(OpenCodeEvent.SessionIdle(sessionId))
            }
            val result = gateway(target, FakeDao()).runTurn(request(readOnly = false))

            assertEquals(RoomTurnResult.Reply("built [FINAL]"), result)
            assertEquals("build", target.sentPrompts.first().agent)
        }

    @Test
    fun `remote target is never substituted for the local account`() =
        runTest {
            val remote =
                FakeTarget(agent = null, type = RuntimeType.REMOTE, kind = BackendKind.REMOTE)
            val result = gateway(remote).runTurn(request())
            assertTrue(result is RoomTurnResult.Failure)
            assertTrue((result as RoomTurnResult.Failure).message.contains("remote", ignoreCase = true))
            assertTrue(remote.sentPrompts.isEmpty())
        }

    @Test
    fun `codex member runs on its own provider and model`() =
        runTest {
            val codex = FakeTarget(agent = LocalAgent.CODEX)
            codex.onSend = { sessionId ->
                reply(sessionId, "a-1", "codex done [FINAL]")
                eventFlow.emit(OpenCodeEvent.SessionIdle(sessionId))
            }
            val result =
                gateway(FakeTarget(), additionalTargets = listOf(codex)).runTurn(
                    request(
                        member =
                            member(
                                toolId = "codex",
                                providerId = "openai",
                                modelId = "gpt-test",
                                slug = "كودكس",
                            ),
                    ),
                )
            assertEquals(RoomTurnResult.Reply("codex done [FINAL]"), result)
            assertEquals("openai", codex.sentPrompts.first().providerId)
            assertEquals("gpt-test", codex.sentPrompts.first().modelId)
            assertEquals(null, codex.sentPrompts.first().agent)
        }

    @Test
    fun `antigravity account default resolves from its catalog`() =
        runTest {
            val antigravity = FakeTarget(agent = LocalAgent.ANTIGRAVITY)
            antigravity.catalog =
                ProviderCatalog(
                    all =
                        listOf(
                            OpenCodeProvider(
                                id = "antigravity",
                                models =
                                    mapOf(
                                        "gemini-test" to OpenCodeModel(id = "gemini-test"),
                                    ),
                            ),
                        ),
                    default = mapOf("antigravity" to "gemini-test"),
                    connected = listOf("antigravity"),
                )
            antigravity.onSend = { sessionId ->
                reply(sessionId, "a-1", "agy done [FINAL]")
                eventFlow.emit(OpenCodeEvent.SessionIdle(sessionId))
            }
            val result =
                gateway(FakeTarget(), additionalTargets = listOf(antigravity)).runTurn(
                    request(
                        member =
                            member(
                                toolId = "antigravity",
                                providerId = null,
                                modelId = null,
                                slug = "جيميناي",
                            ),
                    ),
                )
            assertEquals(RoomTurnResult.Reply("agy done [FINAL]"), result)
            assertEquals("antigravity", antigravity.sentPrompts.first().providerId)
            assertEquals("gemini-test", antigravity.sentPrompts.first().modelId)
        }

    @Test
    fun `mismatched provider for a fixed tool is rejected before sending`() =
        runTest {
            val codex = FakeTarget(agent = LocalAgent.CODEX)
            val result =
                gateway(FakeTarget(), additionalTargets = listOf(codex)).runTurn(
                    request(
                        member =
                            member(
                                toolId = "codex",
                                providerId = "deepseek",
                                modelId = "deepseek-chat",
                                slug = "كودكس",
                            ),
                    ),
                )
            assertTrue(result is RoomTurnResult.Failure)
            assertTrue(codex.sentPrompts.isEmpty())
        }

    @Test
    fun `claude code write turn without permission bridge fails honestly`() =
        runTest {
            val claude =
                FakeTarget(
                    agent = LocalAgent.CLAUDE_CODE,
                    capabilities = RuntimeCapabilities(permissions = false, questions = false),
                )
            val result =
                gateway(FakeTarget(), additionalTargets = listOf(claude)).runTurn(
                    request(
                        member =
                            member(
                                toolId = "claude-code",
                                providerId = "anthropic",
                                modelId = "sonnet-test",
                                slug = "كلود",
                            ),
                    ),
                )
            assertTrue(result is RoomTurnResult.Failure)
            assertTrue(
                (result as RoomTurnResult.Failure).message.contains("permission bridge"),
            )
            assertTrue(claude.sentPrompts.isEmpty())
        }

    @Test
    fun `manual member waits for the owner to import the reply`() =
        runTest {
            val manual = RoomManualBroker()
            val dao = FakeDao()
            val turn =
                async {
                    gateway(FakeTarget(), dao = dao, manual = manual).runTurn(
                        request(
                            member =
                                member(
                                    toolId = "manual:glm",
                                    providerId = null,
                                    modelId = null,
                                    slug = "جلم",
                                ),
                        ),
                    )
                }
            val pending = withTimeout(5_000) { manual.pending.first { it.isNotEmpty() } }.first()
            assertEquals("glm", pending.preset)
            assertTrue(pending.packet.contains("do the task"))
            manual.decide(pending.id, ManualTaskDecision.Imported("glm reply [FINAL]"))
            assertEquals(
                RoomTurnResult.Reply("glm reply [FINAL]"),
                withTimeout(5_000) { turn.await() },
            )
            assertTrue(dao.runs.all { it.state == RuntimeRoomAgentGateway.RUN_COMPLETED })
        }

    @Test
    fun `manual member cancel fails the turn honestly`() =
        runTest {
            val manual = RoomManualBroker()
            val turn =
                async {
                    gateway(FakeTarget(), manual = manual).runTurn(
                        request(
                            member =
                                member(
                                    toolId = "manual:muse",
                                    providerId = null,
                                    modelId = null,
                                    slug = "ميوز",
                                ),
                        ),
                    )
                }
            val pending = withTimeout(5_000) { manual.pending.first { it.isNotEmpty() } }.first()
            manual.decide(pending.id, ManualTaskDecision.Cancelled)
            val result = withTimeout(5_000) { turn.await() }
            assertTrue(result is RoomTurnResult.Failure)
        }

    @Test
    fun `usage counter reports only what the tool reported`() {
        val runs =
            listOf(
                RunEntity(
                    id = "r1",
                    roomId = "room-1",
                    memberId = "member-1",
                    state = RuntimeRoomAgentGateway.RUN_COMPLETED,
                    startedAtMillis = 1L,
                    inputTokens = 100L,
                    outputTokens = 40L,
                    reportedCost = 0.01,
                ),
                RunEntity(
                    id = "r2",
                    roomId = "room-1",
                    memberId = "member-1",
                    state = RuntimeRoomAgentGateway.RUN_COMPLETED,
                    startedAtMillis = 2L,
                ),
            )
        val withQuota =
            RoomUsage.summarize(
                memberId = "member-1",
                modelId = "gpt-test",
                runs = runs,
                rateLimits =
                    SubscriptionRateLimit(
                        groups =
                            listOf(
                                RateLimitGroup(
                                    id = "codex",
                                    fiveHour = RateLimitWindow(usedPercent = 25f, resetsAtEpochSeconds = 99L),
                                    weekly = RateLimitWindow(usedPercent = 60f),
                                ),
                            ),
                    ),
                accountProfileId = "acct-codex",
                toolId = "codex",
                quotaAccountProfileId = "acct-codex",
            )
        assertEquals(2, withQuota.turns)
        assertEquals(100L, withQuota.inputTokens)
        assertEquals(60f, withQuota.quotaUsedPercent)

        val unreported =
            RoomUsage.summarize(
                memberId = "member-2",
                modelId = null,
                runs = runs,
                rateLimits = null,
            )
        assertEquals(0, unreported.turns)
        assertEquals(null, unreported.inputTokens)
        assertEquals(null, unreported.quotaUsedPercent)
    }

    @Test
    fun `approval timeout rejects instead of approving by silence`() =
        runTest {
            val target = FakeTarget()
            target.onSend = { sessionId ->
                eventFlow.emit(
                    OpenCodeEvent.PermissionAsked(
                        PermissionRequest(id = "perm-1", sessionId = sessionId, permission = "bash"),
                    ),
                )
                reply(sessionId, "a-1", "could not run it [FINAL]")
                eventFlow.emit(OpenCodeEvent.SessionIdle(sessionId))
            }
            val dao = FakeDao()
            val registry = RuntimeRegistry(store = FakeStore(), localTarget = target)
            val gateway =
                RuntimeRoomAgentGateway(
                    registry = registry,
                    repository = RoomRepository(dao),
                    roomId = "room-1",
                    workspacePath = "/workspace/sod-rooms/test",
                    approvals = RoomApprovalBroker(),
                    ensureLocalRuntime = { null },
                    approvalTimeoutMillis = 50,
                    pollIntervalMillis = 10,
                )
            val result = gateway.runTurn(request())
            assertEquals(RoomTurnResult.Reply("could not run it [FINAL]"), result)
            withTimeout(5_000) {
                while (target.permissionResponses.isEmpty()) {
                    kotlinx.coroutines.delay(10)
                }
            }
            assertEquals(listOf("perm-1" to PermissionResponse.REJECT), target.permissionResponses)
            assertEquals(
                listOf(RuntimeRoomAgentGateway.DECISION_TIMEOUT_REJECTED),
                dao.approvals.map { it.decision },
            )
        }

    @Test
    fun `account-default member prompts with the catalog default model named explicitly`() =
        runTest {
            val target = FakeTarget()
            target.catalog =
                ProviderCatalog(
                    all =
                        listOf(
                            OpenCodeProvider(
                                id = "opencode",
                                models =
                                    mapOf(
                                        "big-pickle" to OpenCodeModel(id = "big-pickle"),
                                        "deepseek-free" to OpenCodeModel(id = "deepseek-free"),
                                    ),
                            ),
                        ),
                    default = mapOf("opencode" to "deepseek-free"),
                    connected = listOf("opencode"),
                )
            target.onSend = { sessionId ->
                reply(sessionId, "a-1", "done [FINAL]")
                eventFlow.emit(OpenCodeEvent.SessionIdle(sessionId))
            }
            val defaultMember = member().copy(providerId = null, modelId = null)

            val result = gateway(target).runTurn(request(member = defaultMember))

            assertEquals(RoomTurnResult.Reply("done [FINAL]"), result)
            assertEquals("opencode", target.sentPrompts.first().providerId)
            assertEquals("deepseek-free", target.sentPrompts.first().modelId)
        }

    @Test
    fun `account-default member with no connected model fails honestly before sending`() =
        runTest {
            val target = FakeTarget()
            val defaultMember = member().copy(providerId = null, modelId = null)

            val result = gateway(target).runTurn(request(member = defaultMember))

            assertTrue(result is RoomTurnResult.Failure)
            assertTrue((result as RoomTurnResult.Failure).message.contains("No connected model"))
            assertTrue(target.sentPrompts.isEmpty())
            assertEquals(0, target.createdSessions)
        }

    @Test
    fun `room workspace folder is created under the host workspace mount`() {
        val host = Files.createTempDirectory("sod-room-ws").toFile()
        try {
            assertTrue(ensureRoomWorkspaceDir(host, "/workspace/sod-rooms/abcd1234"))
            assertTrue(File(host, "sod-rooms/abcd1234").isDirectory)
            // Idempotent, and paths outside the mount are refused.
            assertTrue(ensureRoomWorkspaceDir(host, "/workspace/sod-rooms/abcd1234"))
            assertTrue(!ensureRoomWorkspaceDir(host, "/etc/passwd"))
            assertTrue(!ensureRoomWorkspaceDir(host, "/workspace/../escape"))
        } finally {
            host.deleteRecursively()
        }
    }

    @Test
    fun `outbox run records session baseline and fingerprint before sending`() =
        runTest {
            val target = FakeTarget()
            target.onSend = { sessionId ->
                reply(sessionId, "a-1", "done [FINAL]")
                eventFlow.emit(OpenCodeEvent.SessionIdle(sessionId))
            }
            val dao = FakeDao()
            gateway(target, dao).runTurn(request(readOnly = true))

            val run = dao.runs.single()
            assertEquals("session-1", run.sessionId)
            assertEquals(target.id, run.runtimeId)
            // Fresh session: baseline was read and was empty, stored as "" —
            // distinct from null (unread), which disables import.
            assertEquals("", run.baselineMessageIds)
            assertEquals(
                RoomFingerprints.turn(
                    "room-1",
                    MemberIdentity(run.memberId, "acct-opencode", "opencode"),
                    "do the task",
                ),
                run.sendFingerprint,
            )
            assertEquals(HandoffKind.DELEGATE.name, run.kind)
            assertTrue(run.readOnly)
        }

    @Test
    fun `completed reply after the baseline is imported without sending`() =
        runTest {
            val target = FakeTarget()
            // Session already holds the interrupted turn's prompt and its
            // completed reply; the baseline predates both.
            target.reply("session-1", "a-old", "older reply")
            target.reply("session-1", "a-new", "finished while killed")
            val run =
                RunEntity(
                    id = "run-1",
                    roomId = "room-1",
                    memberId = member().id,
                    state = RuntimeRoomAgentGateway.RUN_INTERRUPTED,
                    startedAtMillis = 1L,
                    sessionId = "session-1",
                    baselineMessageIds = "a-old",
                )

            val imported = gateway(target).importCompletedReply(run, member())

            assertEquals(RoomTurnResult.Reply("finished while killed"), imported)
            assertTrue(target.sentPrompts.isEmpty())
        }

    @Test
    fun `import refuses incomplete replies and unknown baselines`() =
        runTest {
            val target = FakeTarget()
            // Newest assistant message has no completion mark: still in flight
            // (or died mid-reply), so it must not be imported as finished.
            target.messages +=
                OpenCodeMessage(
                    info =
                        OpenCodeMessageInfo(
                            id = "a-partial",
                            sessionId = "session-1",
                            role = "assistant",
                            time = OpenCodeTime(created = 1L, completed = null),
                        ),
                    parts = listOf(OpenCodePart(type = "text", text = "half a reply")),
                )
            val base =
                RunEntity(
                    id = "run-1",
                    roomId = "room-1",
                    memberId = member().id,
                    state = RuntimeRoomAgentGateway.RUN_INTERRUPTED,
                    startedAtMillis = 1L,
                    sessionId = "session-1",
                    baselineMessageIds = "",
                )
            assertEquals(null, gateway(target).importCompletedReply(base, member()))
            // Baseline never read: importing could resurrect an older reply.
            assertEquals(
                null,
                gateway(target).importCompletedReply(base.copy(baselineMessageIds = null), member()),
            )
            // No session recorded (manual member): nothing to import from.
            assertEquals(
                null,
                gateway(target).importCompletedReply(base.copy(sessionId = null), member()),
            )
            assertTrue(target.sentPrompts.isEmpty())
        }

    @Test
    fun `resume claim transitions exactly once`() =
        runTest {
            val dao = FakeDao()
            dao.runs +=
                RunEntity(
                    id = "run-1",
                    roomId = "room-1",
                    memberId = "member-1",
                    state = RuntimeRoomAgentGateway.RUN_INTERRUPTED,
                    startedAtMillis = 1L,
                )
            val repository = RoomRepository(dao)

            assertTrue(
                repository.transitionRunState(
                    "run-1",
                    RuntimeRoomAgentGateway.RUN_INTERRUPTED,
                    RuntimeRoomAgentGateway.RUN_RESUME_CLAIMED,
                ),
            )
            // The concurrent second tap changes zero rows and does nothing.
            assertTrue(
                !repository.transitionRunState(
                    "run-1",
                    RuntimeRoomAgentGateway.RUN_INTERRUPTED,
                    RuntimeRoomAgentGateway.RUN_DISMISSED,
                ),
            )
            assertEquals(
                RuntimeRoomAgentGateway.RUN_RESUME_CLAIMED,
                dao.runs.single().state,
            )
        }

    @Test
    fun `deleted or corrupt account profile fails explicitly and never runs the active account`() =
        runTest {
            val cases: List<Pair<String, AccountProfileEntity?>> =
                listOf(
                    // Deleted profile.
                    "deleted" to null,
                    // Profile of another tool.
                    "other-tool" to
                        AccountProfileEntity(
                            id = "acct-opencode",
                            displayName = "x",
                            toolId = "codex",
                            configDirRef = "home:codex:acct-opencode",
                            sourceLabel = "test",
                        ),
                    // Manual ref on an official member.
                    "manual-ref" to
                        AccountProfileEntity(
                            id = "acct-opencode",
                            displayName = "x",
                            toolId = "opencode",
                            configDirRef = "manual",
                            sourceLabel = "test",
                        ),
                    // Corrupt ref.
                    "corrupt-ref" to
                        AccountProfileEntity(
                            id = "acct-opencode",
                            displayName = "x",
                            toolId = "opencode",
                            configDirRef = "home:opencode:../escape",
                            sourceLabel = "test",
                        ),
                    // Ref naming another profile's home.
                    "other-home" to
                        AccountProfileEntity(
                            id = "acct-opencode",
                            displayName = "x",
                            toolId = "opencode",
                            configDirRef = "home:opencode:someone-else",
                            sourceLabel = "test",
                        ),
                )
            for ((name, profile) in cases) {
                val dao = FakeDao()
                dao.profiles["acct-opencode"] = profile
                val target = FakeTarget()
                val result = gateway(target, dao).runTurn(request())
                assertTrue("$name must fail explicitly", result is RoomTurnResult.Failure)
                assertTrue(
                    "$name must say no account was substituted",
                    (result as RoomTurnResult.Failure).message.contains("No account was substituted"),
                )
                // Nothing was sent and no session opened on the active account.
                assertTrue("$name sent a prompt", target.sentPrompts.isEmpty())
                assertEquals("$name opened a session", 0, target.createdSessions)
            }
        }

    @Test
    fun `a malformed persisted pick recovers through the member explicit profile`() =
        runTest {
            AgentAccountStore.resetForTest()
            try {
                val dir = Files.createTempDirectory("sod-store").toFile()
                val file = File(dir, "agent-accounts.txt")
                file.writeText("opencode=../escape")
                AgentAccountStore.init(file)
                // The persisted pick alone fails explicitly...
                assertTrue(runCatching { AgentAccountStore.activeAccount("opencode") }.isFailure)
                // ...but the room is not bricked: the member's own valid
                // profile is the fresh explicit pick that recovers it.
                val target = FakeTarget()
                target.onSend = { sessionId ->
                    reply(sessionId, "a-1", "recovered [FINAL]")
                    eventFlow.emit(OpenCodeEvent.SessionIdle(sessionId))
                }
                val result = gateway(target).runTurn(request())
                assertEquals(RoomTurnResult.Reply("recovered [FINAL]"), result)
                assertEquals("acct-opencode", AgentAccountStore.activeAccount("opencode"))
            } finally {
                AgentAccountStore.resetForTest()
            }
        }

    @Test
    fun `session from another account is never resumed under this account`() =
        runTest {
            // Phase 10: the stored binding belongs to a different account
            // profile (and, in the second case, a pre-Phase-10 binding with
            // no recorded identity). The tool would still answer for that
            // session id, but resuming it would continue one account's
            // session under another account.
            val bindings =
                listOf(
                    MemberSessionEntity(
                        id = "binding-other",
                        memberId = "member-منفذ",
                        runtimeId = "local-android",
                        sessionId = "session-other-account",
                        generation = 1,
                        state = RuntimeRoomAgentGateway.SESSION_ACTIVE,
                        updatedAtMillis = 1L,
                        accountProfileId = "acct-other",
                        toolId = "opencode",
                        identityFingerprint =
                            RoomFingerprints.session(
                                MemberIdentity("member-منفذ", "acct-other", "opencode"),
                                "local-android",
                                "session-other-account",
                            ),
                    ),
                    MemberSessionEntity(
                        id = "binding-legacy",
                        memberId = "member-منفذ",
                        runtimeId = "local-android",
                        sessionId = "session-legacy",
                        generation = 1,
                        state = RuntimeRoomAgentGateway.SESSION_ACTIVE,
                        updatedAtMillis = 1L,
                    ),
                )
            for (binding in bindings) {
                val dao = FakeDao()
                dao.sessions += binding
                val target = FakeTarget()
                target.onSend = { sessionId ->
                    reply(sessionId, "a-1", "fresh [FINAL]")
                    eventFlow.emit(OpenCodeEvent.SessionIdle(sessionId))
                }
                val result = gateway(target, dao).runTurn(request())
                assertEquals(RoomTurnResult.Reply("fresh [FINAL]"), result)
                // A fresh session was opened; the foreign one was not reused.
                assertEquals(1, target.createdSessions)
                assertEquals("session-1", dao.runs.single().sessionId)
                assertEquals("acct-opencode", dao.runs.single().accountProfileId)
                val stored = dao.sessions.maxByOrNull { it.generation }!!
                assertEquals("acct-opencode", stored.accountProfileId)
                assertEquals(
                    RoomFingerprints.session(
                        MemberIdentity("member-منفذ", "acct-opencode", "opencode"),
                        target.id,
                        "session-1",
                    ),
                    stored.identityFingerprint,
                )
            }
        }

    @Test
    fun `interrupted reply is not imported under another account`() =
        runTest {
            val target = FakeTarget()
            target.reply("session-1", "a-1", "done [FINAL]")
            val run =
                RunEntity(
                    id = "run-1",
                    roomId = "room-1",
                    memberId = "member-منفذ",
                    state = RuntimeRoomAgentGateway.RUN_INTERRUPTED,
                    startedAtMillis = 1L,
                    sessionId = "session-1",
                    runtimeId = target.id,
                    baselineMessageIds = "",
                    accountProfileId = "acct-other",
                    toolId = "opencode",
                )
            val imported = gateway(target).importCompletedReply(run, member())
            assertEquals(null, imported)
        }
}
