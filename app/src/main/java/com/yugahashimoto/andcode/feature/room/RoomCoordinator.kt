package com.yugahashimoto.andcode.feature.room

import android.content.Context
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.core.runtime.RuntimeWorkTracker
import com.yugahashimoto.andcode.data.room.AccountProfileEntity
import com.yugahashimoto.andcode.data.room.MemberEntity
import com.yugahashimoto.andcode.data.room.RoomEntity
import com.yugahashimoto.andcode.data.room.RoomMessageEntity
import com.yugahashimoto.andcode.data.room.RoomRepository
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * App-scoped owner of room runs (Phase 5b). Builds a [RoomEngine] per submission from the
 * persisted room, members and transcript, runs it under a wake-lock lease with the room
 * foreground service up, and persists every message the engine appends — in seq order.
 *
 * One run per room at a time, and the engine itself is sequential, so a room never has
 * two writers on its workspace. Nothing here rotates accounts or falls back to another
 * account/model when a quota runs out: the owner picks the member's account and model,
 * and a failure is reported in the room for the owner to act on.
 */
class RoomCoordinator(
    private val context: Context,
    private val repository: RoomRepository,
    private val registry: RuntimeRegistry,
    val approvals: RoomApprovalBroker,
    private val ensureLocalRuntime: suspend () -> String?,
    private val runtimeWork: RuntimeWorkTracker,
    /** Host directory bound to the guest `/workspace` inside PRoot. */
    private val workspaceHostDir: File,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutableRunningRooms = MutableStateFlow<Set<String>>(emptySet())
    val runningRooms: StateFlow<Set<String>> = mutableRunningRooms.asStateFlow()

    private val jobs = mutableMapOf<String, Job>()
    private val engines = mutableMapOf<String, RoomEngine>()

    fun isRunning(roomId: String): Boolean = roomId in mutableRunningRooms.value

    /**
     * Creates a room with its single Phase 5b member: an OpenCode member on the owner's
     * ordinary connected account. [sourceLabel] is the honest label of what that account
     * provides; the profile holds no credential of any kind.
     */
    suspend fun createRoom(
        title: String,
        memberName: String,
        mentionSlug: String,
        role: String,
        providerId: String?,
        modelId: String?,
        sourceLabel: String,
    ): String {
        val roomId = UUID.randomUUID().toString()
        val now = clock()
        // A fresh folder per room by default, so a first experiment cannot write into
        // an existing project by accident.
        val workspacePath = "/workspace/sod-rooms/${roomId.take(8)}"
        // The folder must exist before OpenCode opens a session in it: a session whose
        // cwd was never created fails every prompt with a generic service error.
        check(ensureRoomWorkspaceDir(workspaceHostDir, workspacePath)) {
            "Could not create the room workspace folder $workspacePath"
        }
        repository.upsertRoom(
            RoomEntity(
                id = roomId,
                title = title.ifBlank { mentionSlug },
                workspacePath = workspacePath,
                state = "active",
                createdAtMillis = now,
                updatedAtMillis = now,
            ),
        )
        val profileId = UUID.randomUUID().toString()
        repository.upsertAccountProfile(
            AccountProfileEntity(
                id = profileId,
                displayName = memberName,
                toolId = LocalAgent.OPEN_CODE.id,
                providerId = providerId,
                // Today's single OpenCode sign-in slot. Isolated per-account config
                // directories arrive with the HOME-isolation phase; until then this
                // reference names the current slot and claims no isolation.
                configDirRef = "current",
                sourceLabel = sourceLabel,
            ),
        )
        repository.upsertMember(
            MemberEntity(
                id = UUID.randomUUID().toString(),
                roomId = roomId,
                displayName = memberName,
                mentionSlug = mentionSlug,
                role = role,
                accountProfileId = profileId,
                toolId = LocalAgent.OPEN_CODE.id,
                providerId = providerId,
                modelId = modelId,
                permission = MemberPermission.WRITE_WITH_APPROVAL.name,
                isLeader = true,
                enabled = true,
            ),
        )
        return roomId
    }

    /** Connected providers/models from the local OpenCode account, for member setup. */
    suspend fun loadProviderCatalog(): Result<ProviderCatalog> {
        val target =
            registry.targets.value.firstOrNull {
                it.agent == LocalAgent.OPEN_CODE &&
                    it.type == RuntimeType.LOCAL &&
                    it.kind == BackendKind.LOCAL
            } ?: return Result.failure(IllegalStateException("Local OpenCode runtime is not available."))
        ensureLocalRuntime()?.let { reason ->
            return Result.failure(IllegalStateException(reason))
        }
        target.connect().onFailure { return Result.failure(it) }
        return runCatching { target.listProviders() }
    }

    /** Submits a user message; false when the room already has a run in flight. */
    fun submit(
        roomId: String,
        text: String,
    ): Boolean {
        if (text.isBlank()) return false
        synchronized(jobs) {
            if (roomId in mutableRunningRooms.value) return false
            mutableRunningRooms.update { it + roomId }
        }
        val job =
            scope.launch {
                try {
                    RoomExecutionService.start(context, roomId)
                    runtimeWork.withLease("room:$roomId") {
                        runRoom(roomId, text)
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Exception) {
                    runCatching {
                        repository.appendMessage(
                            roomId = roomId,
                            authorKind = RoomAuthorKind.SYSTEM.name,
                            authorMemberId = null,
                            text = "Room run failed: ${error.message ?: error.javaClass.simpleName}",
                        )
                    }
                } finally {
                    synchronized(jobs) {
                        jobs.remove(roomId)
                        engines.remove(roomId)
                    }
                    mutableRunningRooms.update { it - roomId }
                    if (mutableRunningRooms.value.isEmpty()) {
                        RoomExecutionService.stop(context)
                    }
                }
            }
        synchronized(jobs) { jobs[roomId] = job }
        return true
    }

    /** Stops the room's run now: the member's session is aborted by the gateway. */
    fun stop(roomId: String) {
        synchronized(jobs) { engines[roomId] }?.stop()
        synchronized(jobs) { jobs[roomId] }?.cancel()
    }

    private suspend fun runRoom(
        roomId: String,
        text: String,
    ) {
        val room = repository.room(roomId) ?: return
        // Rooms created before the folder was materialised get it now, before any turn.
        check(ensureRoomWorkspaceDir(workspaceHostDir, room.workspacePath)) {
            "Could not create the room workspace folder ${room.workspacePath}"
        }
        val memberEntities = repository.members(roomId).filter { it.enabled }
        val members = memberEntities.map { it.toRoomMember() }
        val history = repository.messages(roomId).map { it.toRoomMessage() }
        val policy =
            RoomPolicy(
                maxHops = room.maxHops,
                maxTurnsPerUserMessage = room.maxTurnsPerUserMessage,
                turnTimeoutMillis = room.turnTimeoutMillis,
                approvalTimeoutMillis = room.approvalTimeoutMillis,
                dailyMemberTurnBudget = room.dailyMemberTurnBudget,
            )
        val gateway =
            RuntimeRoomAgentGateway(
                registry = registry,
                repository = repository,
                roomId = roomId,
                workspacePath = room.workspacePath,
                approvals = approvals,
                ensureLocalRuntime = ensureLocalRuntime,
                approvalTimeoutMillis = policy.approvalTimeoutMillis,
            )

        // Persist in append order: the engine calls back synchronously, a single
        // consumer writes, so seq order on disk matches the transcript.
        val persistQueue = Channel<RoomMessage>(Channel.UNLIMITED)
        val persistJob =
            scope.launch {
                for (message in persistQueue) {
                    runCatching {
                        repository.insertMessageWithSeq(
                            roomId = roomId,
                            seq = message.seq,
                            authorKind = message.authorKind.name,
                            authorMemberId = message.authorMemberId,
                            text = message.text,
                            handoffDepth = message.handoffDepth,
                            createdAtMillis = message.createdAtMillis,
                        )
                    }
                }
            }
        val engine =
            RoomEngine(
                members = members,
                policy = policy,
                gateway = gateway,
                clock = clock,
                roomSummary = room.summary,
                initialMessages = history,
                initialLastSeenSeq = memberEntities.associate { it.id to it.lastSeenSeq },
                onMessage = { message -> persistQueue.trySend(message) },
            )
        synchronized(jobs) { engines[roomId] = engine }
        try {
            engine.submitUserMessage(text)
        } finally {
            // Even on user stop, what the engine already appended must reach disk.
            withContext(NonCancellable) {
                persistQueue.close()
                persistJob.join()
                engine.lastSeenSeqSnapshot().forEach { (memberId, seq) ->
                    runCatching { repository.updateLastSeenSeq(memberId, seq) }
                }
                runCatching {
                    repository.upsertRoom(room.copy(updatedAtMillis = clock()))
                }
            }
        }
    }

    /**
     * Startup reconciliation: a run left unfinished by a killed process is marked
     * interrupted and announced in its room. It is never re-sent automatically — the
     * member may already have executed tools, and only the owner decides what happens
     * next (full resume UX is Phase 5d).
     */
    suspend fun reconcileInterruptedRuns() {
        val unfinished = runCatching { repository.unfinishedRuns() }.getOrDefault(emptyList())
        if (unfinished.isEmpty()) return
        unfinished.forEach { run ->
            runCatching {
                repository.upsertRun(
                    run.copy(
                        state = RuntimeRoomAgentGateway.RUN_INTERRUPTED,
                        finishedAtMillis = clock(),
                    ),
                )
            }
        }
        unfinished.map { it.roomId }.distinct().forEach { roomId ->
            runCatching {
                repository.appendMessage(
                    roomId = roomId,
                    authorKind = RoomAuthorKind.SYSTEM.name,
                    authorMemberId = null,
                    text =
                        "A member turn was interrupted (the app was stopped). It was not " +
                            "re-sent automatically; send a new message when you are ready.",
                )
            }
        }
    }
}

private fun MemberEntity.toRoomMember(): RoomMember =
    RoomMember(
        id = id,
        displayName = displayName,
        mentionSlug = mentionSlug,
        role = role,
        accountProfileId = accountProfileId,
        toolId = toolId,
        providerId = providerId,
        modelId = modelId,
        permission =
            runCatching { MemberPermission.valueOf(permission) }
                .getOrDefault(MemberPermission.WRITE_WITH_APPROVAL),
        isLeader = isLeader,
        enabled = enabled,
    )

private fun RoomMessageEntity.toRoomMessage(): RoomMessage =
    RoomMessage(
        seq = seq,
        authorKind =
            runCatching { RoomAuthorKind.valueOf(authorKind) }
                .getOrDefault(RoomAuthorKind.SYSTEM),
        authorMemberId = authorMemberId,
        text = text,
        handoffDepth = handoffDepth,
        createdAtMillis = createdAtMillis,
    )

/**
 * Creates the host folder behind a room's guest [workspacePath] (`/workspace/...`).
 * Returns false for a path outside the workspace mount or when creation fails.
 */
internal fun ensureRoomWorkspaceDir(
    workspaceHostDir: File,
    workspacePath: String,
): Boolean {
    val relative = workspacePath.removePrefix("/workspace/").trim('/')
    if (relative.isEmpty() || relative.split('/').any { it == ".." }) return false
    val dir = File(workspaceHostDir, relative)
    return dir.isDirectory || dir.mkdirs()
}
