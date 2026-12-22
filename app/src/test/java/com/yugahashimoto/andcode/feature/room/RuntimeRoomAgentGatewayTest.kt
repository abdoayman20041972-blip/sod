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
import com.yugahashimoto.andcode.data.room.RoomDao
import com.yugahashimoto.andcode.data.room.RoomEntity
import com.yugahashimoto.andcode.data.room.RoomMessageEntity
import com.yugahashimoto.andcode.data.room.RoomRepository
import com.yugahashimoto.andcode.data.room.RunEntity
import com.yugahashimoto.andcode.data.room.TaskEntity
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeConnectionStore
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.WorkspaceRef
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

class RuntimeRoomAgentGatewayTest {
    private class FakeDao : RoomDao {
        val runs = mutableListOf<RunEntity>()
        val sessions = mutableListOf<MemberSessionEntity>()
        val approvals = mutableListOf<ApprovalRecordEntity>()

        override fun observeRooms(): Flow<List<RoomEntity>> = flowOf(emptyList())

        override suspend fun room(roomId: String): RoomEntity? = null

        override suspend fun upsertRoom(room: RoomEntity) = Unit

        override suspend fun upsertAccountProfile(profile: AccountProfileEntity) = Unit

        override fun observeAccountProfiles(): Flow<List<AccountProfileEntity>> = flowOf(emptyList())

        override suspend fun upsertMember(member: MemberEntity) = Unit

        override fun observeMembers(roomId: String): Flow<List<MemberEntity>> = flowOf(emptyList())

        override suspend fun members(roomId: String): List<MemberEntity> = emptyList()

        override suspend fun accountProfile(profileId: String): AccountProfileEntity? = null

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

        override suspend fun unfinishedRuns(): List<RunEntity> = runs.filter { it.state in setOf("sending", "running") }

        override suspend fun upsertApprovalRecord(record: ApprovalRecordEntity) {
            approvals += record
        }
    }

    private class FakeTarget(
        override val agent: LocalAgent? = LocalAgent.OPEN_CODE,
        override val type: RuntimeType = RuntimeType.LOCAL,
        override val kind: BackendKind = BackendKind.LOCAL,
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

    private fun member(toolId: String = "opencode") =
        RoomMember(
            id = "member-1",
            displayName = "منفذ",
            mentionSlug = "منفذ",
            role = "implementer",
            accountProfileId = "acct-1",
            toolId = toolId,
            providerId = "opencode",
            modelId = "free-model",
        )

    private fun gateway(
        target: FakeTarget,
        dao: FakeDao = FakeDao(),
        broker: RoomApprovalBroker = RoomApprovalBroker(),
    ): RuntimeRoomAgentGateway {
        val registry = RuntimeRegistry(store = FakeStore(), localTarget = target)
        return RuntimeRoomAgentGateway(
            registry = registry,
            repository = RoomRepository(dao),
            roomId = "room-1",
            workspacePath = "/workspace/sod-rooms/test",
            approvals = broker,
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
    fun `non-opencode member is refused honestly in 5b`() =
        runTest {
            val target = FakeTarget()
            val result =
                gateway(target).runTurn(
                    RoomTurnRequest(
                        member = member(toolId = "codex"),
                        contextPacket = "task",
                        kind = HandoffKind.ASK,
                        readOnly = false,
                    ),
                )
            assertTrue(result is RoomTurnResult.Failure)
            assertTrue(target.sentPrompts.isEmpty())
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
}
