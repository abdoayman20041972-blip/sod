package com.yugahashimoto.andcode.feature.room

import android.content.Context
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.core.runtime.RuntimeWorkTracker
import com.yugahashimoto.andcode.core.security.SecretRedaction
import com.yugahashimoto.andcode.data.room.AccountProfileEntity
import com.yugahashimoto.andcode.data.room.MemberEntity
import com.yugahashimoto.andcode.data.room.RoomEntity
import com.yugahashimoto.andcode.data.room.RoomMessageEntity
import com.yugahashimoto.andcode.data.room.RoomRepository
import com.yugahashimoto.andcode.data.room.TaskEntity
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeTarget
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
 * App-scoped owner of room runs (Phase 5b/5c). Builds a [RoomEngine] per submission from
 * the persisted room, members and transcript, runs it under a wake-lock lease with the
 * room foreground service up, and persists every message the engine appends — in seq
 * order. Members are official-tool members (OpenCode/Codex/Antigravity/Claude Code on
 * the owner's ordinary account) or manual experimental members the owner carries by
 * hand; a room can hold many of either, each with its own owner-written name and role.
 *
 * One run per room at a time, and the engine itself is sequential, so a room never has
 * two writers on its workspace. Nothing here rotates accounts or falls back to another
 * account/model when a quota runs out: the owner picks the member's account and model,
 * and a failure is reported in the room for the owner to act on.
 */
@Suppress("LongParameterList") // App-scoped coordinator: each parameter is one injected collaborator.
class RoomCoordinator(
    private val context: Context,
    private val repository: RoomRepository,
    private val registry: RuntimeRegistry,
    val approvals: RoomApprovalBroker,
    val manual: RoomManualBroker = RoomManualBroker(),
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

    /** Live task card per room: who is working now, on what kind of handoff. */
    private val mutableTaskCards = MutableStateFlow<Map<String, RoomTaskCard>>(emptyMap())
    val taskCards: StateFlow<Map<String, RoomTaskCard>> = mutableTaskCards.asStateFlow()

    fun isRunning(roomId: String): Boolean = roomId in mutableRunningRooms.value

    /**
     * Creates a room with its first member (official tool or manual experimental).
     * [sourceLabel] is the honest label of what that account provides; the profile
     * holds no credential of any kind. More members join with [addMember].
     */
    suspend fun createRoom(
        title: String,
        memberName: String,
        mentionSlug: String,
        role: String,
        providerId: String?,
        modelId: String?,
        sourceLabel: String,
        toolId: String = LocalAgent.OPEN_CODE.id,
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
        insertMember(
            roomId = roomId,
            memberName = memberName,
            mentionSlug = mentionSlug,
            role = role,
            toolId = toolId,
            providerId = providerId,
            modelId = modelId,
            sourceLabel = sourceLabel,
            isLeader = true,
        )
        return roomId
    }

    /**
     * Adds a member to an existing room: an official tool on the owner's ordinary
     * account (provider/model from that tool's connected catalog), or a manual
     * experimental member. Returns false when the mention slug is already taken
     * in the room. The member's session is created at its first mention.
     */
    suspend fun addMember(
        roomId: String,
        memberName: String,
        mentionSlug: String,
        role: String,
        toolId: String,
        providerId: String?,
        modelId: String?,
        sourceLabel: String,
        isLeader: Boolean = false,
    ): Boolean {
        val existing = repository.members(roomId)
        if (existing.any { it.mentionSlug == mentionSlug }) return false
        insertMember(
            roomId = roomId,
            memberName = memberName,
            mentionSlug = mentionSlug,
            role = role,
            toolId = toolId,
            providerId = providerId,
            modelId = modelId,
            sourceLabel = sourceLabel,
            isLeader = isLeader,
        )
        return true
    }

    private suspend fun insertMember(
        roomId: String,
        memberName: String,
        mentionSlug: String,
        role: String,
        toolId: String,
        providerId: String?,
        modelId: String?,
        sourceLabel: String,
        isLeader: Boolean,
    ) {
        val profileId = UUID.randomUUID().toString()
        repository.upsertAccountProfile(
            AccountProfileEntity(
                id = profileId,
                displayName = memberName,
                toolId = toolId,
                providerId = providerId,
                // Today's single sign-in slot per tool. Isolated per-account config
                // directories arrive with the HOME-isolation phase; until then this
                // reference names the current slot and claims no isolation. Manual
                // members have no sign-in in the app at all.
                configDirRef = if (RoomTools.isManual(toolId)) "manual" else "current",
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
                toolId = toolId,
                providerId = providerId,
                modelId = modelId,
                permission = MemberPermission.WRITE_WITH_APPROVAL.name,
                isLeader = isLeader,
                enabled = true,
            ),
        )
    }

    /**
     * Connected providers/models from [toolId]'s local account, for member setup.
     * For OpenCode this is whatever the connected account provides — including
     * account doors such as GitHub Copilot when connected, and any Chinese
     * provider the owner connected; the room labels the source honestly and
     * never treats an API key as the foundation.
     */
    suspend fun loadProviderCatalog(toolId: String = LocalAgent.OPEN_CODE.id): Result<ProviderCatalog> {
        val target = localCatalogTarget(toolId).getOrElse { return Result.failure(it) }
        ensureLocalRuntime()?.let { reason ->
            return Result.failure(IllegalStateException(reason))
        }
        target.connect().onFailure { return Result.failure(it) }
        return runCatching { target.listProviders() }
    }

    /** The local target whose connected account provides [toolId]'s catalog. */
    private fun localCatalogTarget(toolId: String): Result<RuntimeTarget> {
        val agent =
            LocalAgent.fromId(toolId)
                ?: return Result.failure(IllegalStateException("No catalog for manual member '$toolId'."))
        val target =
            registry.targets.value.firstOrNull {
                it.agent == agent &&
                    it.type == RuntimeType.LOCAL &&
                    it.kind == BackendKind.LOCAL
            } ?: return Result.failure(IllegalStateException("Local $toolId runtime is not available."))
        return Result.success(target)
    }

    /**
     * Honest usage per member: turns and tool-reported tokens/cost from finished
     * runs, plus the tool's own quota snapshot where it reports one (refreshed
     * on demand when the tool supports it). Nulls mean "not reported by the
     * tool" and are shown as such, never invented.
     */
    suspend fun usage(roomId: String): Map<String, MemberUsage> {
        val members = repository.members(roomId)
        val runs = repository.runs(roomId)
        return members.associate { member ->
            val agent = LocalAgent.fromId(member.toolId)
            val target =
                agent?.let { wanted ->
                    registry.targets.value.firstOrNull {
                        it.agent == wanted &&
                            it.type == RuntimeType.LOCAL &&
                            it.kind == BackendKind.LOCAL
                    }
                }
            if (target != null && target.canRefreshRateLimits) {
                runCatching { target.refreshRateLimits() }
            }
            member.id to
                RoomUsage.summarize(
                    memberId = member.id,
                    modelId = member.modelId,
                    runs = runs,
                    rateLimits = target?.rateLimits?.value,
                )
        }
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
                    mutableTaskCards.update { it - roomId }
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
                manual = manual,
                ensureLocalRuntime = ensureLocalRuntime,
                approvalTimeoutMillis = policy.approvalTimeoutMillis,
            )

        // Persist in append order: the engine calls back synchronously, a single
        // consumer writes, so seq order on disk matches the transcript.
        val persistQueue = Channel<RoomMessage>(Channel.UNLIMITED)
        val persistJob = launchMessagePersister(roomId, persistQueue)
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
                onTurnStart = { member, kind, readOnly ->
                    mutableTaskCards.update { cards ->
                        cards +
                            (
                                roomId to
                                    RoomTaskCard(
                                        roomId = roomId,
                                        memberSlug = member.mentionSlug,
                                        memberName = member.displayName,
                                        toolId = member.toolId,
                                        kind = kind,
                                        readOnly = readOnly,
                                        startedAtMillis = clock(),
                                    )
                            )
                    }
                },
            )
        synchronized(jobs) { engines[roomId] = engine }
        // Task card record: one per user submission, updated with how it ended.
        val task = newTask(roomId, text)
        runCatching { repository.upsertTask(task) }
        try {
            val outcome = engine.submitUserMessage(text)
            runCatching {
                repository.upsertTask(
                    task.copy(
                        state = outcome.reason.name.lowercase(),
                        resultSummary = outcome.summary,
                        turnsUsed = outcome.turnsUsed,
                    ),
                )
            }
        } finally {
            finishRoomRun(room, persistQueue, persistJob, engine)
        }
    }

    /** Task card record for one user submission, secrets redacted. */
    private fun newTask(
        roomId: String,
        text: String,
    ): TaskEntity =
        TaskEntity(
            id = UUID.randomUUID().toString(),
            roomId = roomId,
            title = SecretRedaction.redact(text.lineSequence().firstOrNull().orEmpty()).take(120),
            brief = SecretRedaction.redact(text).take(2_000),
            state = TASK_RUNNING,
        )

    /** Single consumer writing appended messages in seq order. */
    private fun launchMessagePersister(
        roomId: String,
        persistQueue: Channel<RoomMessage>,
    ): Job =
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

    /** Drains persistence and records last-seen state, even on user stop. */
    private suspend fun finishRoomRun(
        room: RoomEntity,
        persistQueue: Channel<RoomMessage>,
        persistJob: Job,
        engine: RoomEngine,
    ) {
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

    companion object {
        const val TASK_RUNNING = "running"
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
    if (!workspacePath.startsWith("/workspace/")) return false
    val relative = workspacePath.removePrefix("/workspace/").trim('/')
    if (relative.isEmpty() || relative.split('/').any { it == ".." }) return false
    val dir = File(workspaceHostDir, relative)
    return dir.isDirectory || dir.mkdirs()
}
