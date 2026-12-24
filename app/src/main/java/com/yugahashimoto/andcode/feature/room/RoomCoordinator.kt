package com.yugahashimoto.andcode.feature.room

import android.content.Context
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.core.notification.RuntimeNotificationHelper
import com.yugahashimoto.andcode.core.runtime.RuntimeWorkTracker
import com.yugahashimoto.andcode.core.security.SecretRedaction
import com.yugahashimoto.andcode.data.room.AccountProfileEntity
import com.yugahashimoto.andcode.data.room.MemberEntity
import com.yugahashimoto.andcode.data.room.RoomEntity
import com.yugahashimoto.andcode.data.room.RoomMessageEntity
import com.yugahashimoto.andcode.data.room.RoomRepository
import com.yugahashimoto.andcode.data.room.RunEntity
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

    /** Double-send lock: identical submissions are claimed by fingerprint (5d). */
    private val submissionGuard = RoomSubmissionGuard(clock = clock)

    private val notifications by lazy { RuntimeNotificationHelper(context) }

    init {
        // Approval cards live in the room; the notification only brings the
        // owner to that room (deep link) and is cancelled when the card is
        // decided, timed out, or answered elsewhere. Nothing is decided from
        // the shade.
        var notified = emptyMap<String, PendingRoomApproval>()
        scope.launch {
            approvals.pending.collect { pending ->
                val current = pending.associateBy { it.id }
                (current.keys - notified.keys).forEach { id ->
                    current.getValue(id).let { approval ->
                        runCatching {
                            notifications.notifyRoomApproval(
                                approvalId = approval.id,
                                roomId = approval.roomId,
                                memberSlug = approval.memberSlug,
                                description = approval.description,
                            )
                        }
                    }
                }
                (notified.keys - current.keys).forEach { id ->
                    runCatching { notifications.cancelRoomApproval(id) }
                }
                notified = current
            }
        }
    }

    /** Live task card per room: who is working now, on what kind of handoff. */
    private val mutableTaskCards = MutableStateFlow<Map<String, RoomTaskCard>>(emptyMap())
    val taskCards: StateFlow<Map<String, RoomTaskCard>> = mutableTaskCards.asStateFlow()

    fun isRunning(roomId: String): Boolean = roomId in mutableRunningRooms.value

    /**
     * Creates a room with its first member from the wizard's [setup] (5e).
     * Returns the room id, or null with [onError] naming why the member setup
     * was refused — a refused setup creates no room at all.
     */
    suspend fun createRoom(
        title: String,
        setup: MemberSetup,
        onError: (MemberSetupResult) -> Unit = {},
    ): String? {
        val model = normalizeModelChoice(setup.toolId, setup.modelChoice)
        if (model == null) {
            onError(MemberSetupResult.INVALID_MODEL_CHOICE)
            return null
        }
        if (!isValidMentionSlug(setup.mentionSlug)) {
            onError(MemberSetupResult.INVALID_SLUG)
            return null
        }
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
        // Resolve the profile before creating the room, so a bad profile
        // choice cannot leave an empty room behind.
        val profile = resolveProfile(setup, model)
        if (profile == null) {
            onError(profileError(setup))
            return null
        }
        repository.upsertRoom(
            RoomEntity(
                id = roomId,
                title = title.ifBlank { setup.mentionSlug },
                workspacePath = workspacePath,
                state = "active",
                createdAtMillis = now,
                updatedAtMillis = now,
            ),
        )
        repository.upsertMember(memberEntity(roomId, UUID.randomUUID().toString(), setup, model, profile.id))
        return roomId
    }

    /**
     * Adds a member to an existing room from the wizard's [setup] (5e): an
     * official tool on the owner's ordinary account, or a manual experimental
     * member, reusing a saved account profile or saving a new descriptor.
     * The member's session is created at its first mention.
     */
    suspend fun addMember(
        roomId: String,
        setup: MemberSetup,
    ): MemberSetupResult {
        val model =
            normalizeModelChoice(setup.toolId, setup.modelChoice)
                ?: return MemberSetupResult.INVALID_MODEL_CHOICE
        if (!isValidMentionSlug(setup.mentionSlug)) return MemberSetupResult.INVALID_SLUG
        if (isSlugTaken(repository.members(roomId), setup.mentionSlug)) {
            return MemberSetupResult.SLUG_TAKEN
        }
        val profile = resolveProfile(setup, model) ?: return profileError(setup)
        val memberId = UUID.randomUUID().toString()
        if (setup.isLeader) repository.clearOtherLeaders(roomId, memberId)
        repository.upsertMember(memberEntity(roomId, memberId, setup, model, profile.id))
        return MemberSetupResult.SUCCESS
    }

    /**
     * Edits an existing member in place (5e): name, slug (uniqueness checked
     * against the rest of the room), role, permission, enabled, leadership
     * (taking it clears the previous leader), tool, account profile, and
     * provider/model. The edit is read fresh at the next submission, so a
     * model change applies from the next turn and never mid-turn; a tool or
     * profile change also drops the session binding, forcing a new session.
     * While the room is running only edits that cannot disturb the live turn
     * are accepted — tool/profile changes wait for the run to finish.
     */
    suspend fun updateMember(
        roomId: String,
        memberId: String,
        setup: MemberSetup,
    ): MemberSetupResult {
        val existing = repository.member(memberId)
        if (existing == null || existing.roomId != roomId) {
            return MemberSetupResult.MEMBER_NOT_FOUND
        }
        val model =
            normalizeModelChoice(setup.toolId, setup.modelChoice)
                ?: return MemberSetupResult.INVALID_MODEL_CHOICE
        if (!isValidMentionSlug(setup.mentionSlug)) return MemberSetupResult.INVALID_SLUG
        if (isSlugTaken(repository.members(roomId), setup.mentionSlug, excludingMemberId = memberId)) {
            return MemberSetupResult.SLUG_TAKEN
        }
        // Decide the session reset before saving anything: a refused edit
        // must not leave a new profile behind or rename a shared one. A new
        // profile always counts as a profile change.
        val prospectiveProfileId =
            (setup.profileChoice as? ProfileChoice.Existing)?.profileId ?: ""
        val sessionReset =
            needsNewSession(
                existing.toolId,
                existing.accountProfileId,
                setup.toolId,
                prospectiveProfileId,
            )
        if (sessionReset && isRunning(roomId)) return MemberSetupResult.ROOM_RUNNING
        val profile = resolveProfile(setup, model) ?: return profileError(setup)
        if (setup.isLeader) repository.clearOtherLeaders(roomId, memberId)
        repository.upsertMember(
            memberEntity(roomId, memberId, setup, model, profile.id)
                .copy(lastSeenSeq = existing.lastSeenSeq),
        )
        if (sessionReset) repository.deleteMemberSessions(memberId)
        return MemberSetupResult.SUCCESS
    }

    /**
     * Deletes a member (5e) after the owner's confirmation in the UI. Its
     * messages stay in the transcript as history under a former-member label,
     * its session bindings go, and no leader is auto-promoted in its place.
     * Refused while the room is running, so a live turn is never orphaned.
     */
    suspend fun deleteMember(
        roomId: String,
        memberId: String,
    ): MemberSetupResult {
        val existing = repository.member(memberId)
        if (existing == null || existing.roomId != roomId) {
            return MemberSetupResult.MEMBER_NOT_FOUND
        }
        if (isRunning(roomId)) return MemberSetupResult.ROOM_RUNNING
        repository.deleteMember(memberId)
        return MemberSetupResult.SUCCESS
    }

    /** Why [resolveProfile] refused [setup]'s profile choice. */
    private suspend fun profileError(setup: MemberSetup): MemberSetupResult {
        val choice =
            setup.profileChoice as? ProfileChoice.Existing
                ?: return MemberSetupResult.PROFILE_NOT_FOUND
        return if (repository.accountProfile(choice.profileId) == null) {
            MemberSetupResult.PROFILE_NOT_FOUND
        } else {
            MemberSetupResult.PROFILE_TOOL_MISMATCH
        }
    }

    /**
     * The account profile [setup] names, saved ready for the member to point
     * at, or null when an existing profile is missing or belongs to another
     * tool. A profile is a neutral descriptor only — display name and the
     * owner-edited source label, no token or credential ever. Reusing one
     * across rooms is the point; editing its name/label here updates the
     * shared descriptor everywhere it is used. A new official profile points
     * at today's single current sign-in slot and claims no isolation.
     */
    private suspend fun resolveProfile(
        setup: MemberSetup,
        model: ProviderModel,
    ): AccountProfileEntity? =
        when (val choice = setup.profileChoice) {
            is ProfileChoice.New -> {
                val profile =
                    AccountProfileEntity(
                        id = UUID.randomUUID().toString(),
                        displayName = choice.displayName.trim(),
                        toolId = setup.toolId,
                        providerId = model.providerId,
                        configDirRef = configDirRefFor(setup.toolId),
                        sourceLabel = choice.sourceLabel.trim(),
                    )
                repository.upsertAccountProfile(profile)
                profile
            }
            is ProfileChoice.Existing -> {
                val existing = repository.accountProfile(choice.profileId)
                if (existing == null || existing.toolId != setup.toolId) {
                    null
                } else {
                    val updated =
                        existing.copy(
                            displayName = choice.displayName.trim(),
                            sourceLabel = choice.sourceLabel.trim(),
                        )
                    repository.upsertAccountProfile(updated)
                    updated
                }
            }
        }

    private fun memberEntity(
        roomId: String,
        memberId: String,
        setup: MemberSetup,
        model: ProviderModel,
        profileId: String,
    ): MemberEntity =
        MemberEntity(
            id = memberId,
            roomId = roomId,
            displayName = setup.memberName.trim(),
            mentionSlug = setup.mentionSlug,
            role = setup.role.trim(),
            accountProfileId = profileId,
            toolId = setup.toolId,
            providerId = model.providerId,
            modelId = model.modelId,
            permission = setup.permission.name,
            isLeader = setup.isLeader,
            enabled = setup.enabled,
        )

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
            // Refresh on demand (the room screen asks on open): a successful
            // refresh stamps the check time even when the tool still reports
            // no quota, so "not reported" is dated, not implied fresh. A
            // failed refresh stamps nothing and the snapshot keeps its own
            // older timestamp.
            var checkedAtMillis: Long? = null
            if (target != null && target.canRefreshRateLimits) {
                runCatching { target.refreshRateLimits() }
                    .onSuccess { checkedAtMillis = clock() }
            }
            member.id to
                RoomUsage.summarize(
                    memberId = member.id,
                    modelId = member.modelId,
                    runs = runs,
                    rateLimits = target?.rateLimits?.value,
                    quotaCheckedAtMillis = checkedAtMillis,
                )
        }
    }

    /**
     * Submits a user message; false when the room already has a run in flight
     * or when the identical submission was just claimed (double tap / double
     * resume — [RoomSubmissionGuard]). [dedupKey] claims by key instead of
     * text, for the one follow-up an interrupted run may spawn.
     * [forceReadOnly] keeps every turn of this submission read-only (resume
     * of an interrupted read-only turn).
     */
    fun submit(
        roomId: String,
        text: String,
        forceReadOnly: Boolean = false,
        dedupKey: String? = null,
    ): Boolean {
        if (text.isBlank()) return false
        val fingerprint =
            dedupKey?.let { RoomFingerprints.key(it) }
                ?: RoomFingerprints.submission(roomId, text)
        synchronized(jobs) {
            if (roomId in mutableRunningRooms.value) return false
            if (!submissionGuard.tryClaim(roomId, fingerprint)) return false
            mutableRunningRooms.update { it + roomId }
        }
        val job =
            scope.launch {
                try {
                    RoomExecutionService.start(context, roomId)
                    runtimeWork.withLease("room:$roomId") {
                        runRoom(roomId, text, forceReadOnly)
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
                    submissionGuard.release(roomId, fingerprint)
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
        forceReadOnly: Boolean = false,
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
        val gateway = gateway(room, policy.approvalTimeoutMillis)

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
                forceReadOnly = forceReadOnly,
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

    private fun gateway(
        room: RoomEntity,
        approvalTimeoutMillis: Long,
    ): RuntimeRoomAgentGateway =
        RuntimeRoomAgentGateway(
            registry = registry,
            repository = repository,
            roomId = room.id,
            workspacePath = room.workspacePath,
            approvals = approvals,
            manual = manual,
            ensureLocalRuntime = ensureLocalRuntime,
            approvalTimeoutMillis = approvalTimeoutMillis,
        )

    /** How an owner's continue/dismiss decision on an interrupted turn ended. */
    enum class ResumeOutcome {
        /** A completed reply was found after the baseline and imported; nothing re-ran. */
        IMPORTED,

        /** No completed reply existed; one follow-up message was sent in the same session. */
        FOLLOW_UP_SENT,

        /** The owner dismissed the turn; nothing was re-sent. */
        DISMISSED,

        /** Room busy, or another tap already claimed this decision. Nothing was sent. */
        BUSY,

        /** The run or its member no longer exists; the card can only be dismissed. */
        NOT_FOUND,
    }

    /**
     * Owner chose "continue" on an interrupted turn (Phase 5d). Never called
     * automatically. The decision is claimed by compare-and-set, so concurrent
     * taps act exactly once. First the honesty check: a reply that completed
     * in the member's session after the recorded baseline is imported instead
     * of re-executing. Otherwise exactly one follow-up message is sent in the
     * same session, telling the member the previous turn was interrupted and
     * may have partly executed; the interrupted run is marked superseded
     * before that send, so a kill in between loses the resume rather than
     * ever double-running it.
     */
    suspend fun resumeInterrupted(runId: String): ResumeOutcome {
        val run = repository.run(runId) ?: return ResumeOutcome.NOT_FOUND
        if (run.state != RuntimeRoomAgentGateway.RUN_INTERRUPTED) return ResumeOutcome.BUSY
        val room = repository.room(run.roomId) ?: return ResumeOutcome.NOT_FOUND
        // Hold the room slot while deciding, so no other submission can race
        // the import's seq allocation or the follow-up.
        synchronized(jobs) {
            if (room.id in mutableRunningRooms.value) return ResumeOutcome.BUSY
            mutableRunningRooms.update { it + room.id }
        }
        var slotHeld = true
        try {
            return resumeClaimed(run, room) {
                slotHeld = false
                synchronized(jobs) { mutableRunningRooms.update { it - room.id } }
            }
        } finally {
            // Once the follow-up submission owns the slot, releasing it here
            // would mark a running room idle; only release what we still hold.
            if (slotHeld) {
                synchronized(jobs) { mutableRunningRooms.update { it - room.id } }
            }
        }
    }

    /** The claimed half of [resumeInterrupted]; the room slot is already held. */
    private suspend fun resumeClaimed(
        run: RunEntity,
        room: RoomEntity,
        releaseSlot: () -> Unit,
    ): ResumeOutcome {
        val claimed =
            repository.transitionRunState(
                run.id,
                RuntimeRoomAgentGateway.RUN_INTERRUPTED,
                RuntimeRoomAgentGateway.RUN_RESUME_CLAIMED,
            )
        if (!claimed) return ResumeOutcome.BUSY
        try {
            val memberEntity =
                repository.members(room.id).firstOrNull { it.id == run.memberId && it.enabled }
            if (memberEntity == null) {
                revertClaim(run.id)
                return ResumeOutcome.NOT_FOUND
            }
            val member = memberEntity.toRoomMember()
            val imported =
                gateway(room, room.approvalTimeoutMillis).importCompletedReply(run, member)
            if (imported != null) {
                repository.appendMessage(
                    roomId = room.id,
                    authorKind = RoomAuthorKind.MEMBER.name,
                    authorMemberId = member.id,
                    text = imported.text,
                )
                repository.upsertRun(
                    run.copy(
                        state = RuntimeRoomAgentGateway.RUN_COMPLETED,
                        finishedAtMillis = clock(),
                        inputTokens = imported.inputTokens,
                        outputTokens = imported.outputTokens,
                        reportedCost = imported.reportedCost,
                    ),
                )
                repository.appendMessage(
                    roomId = room.id,
                    authorKind = RoomAuthorKind.SYSTEM.name,
                    authorMemberId = null,
                    text =
                        context.getString(
                            R.string.sod_room_interrupted_imported,
                            member.mentionSlug,
                        ),
                )
                return ResumeOutcome.IMPORTED
            }
            // No completed reply to import. Supersede before sending (see
            // resumeInterrupted), then release the room slot so submit can
            // claim it under the submission guard with this run's dedup key.
            val superseded =
                repository.transitionRunState(
                    run.id,
                    RuntimeRoomAgentGateway.RUN_RESUME_CLAIMED,
                    RuntimeRoomAgentGateway.RUN_SUPERSEDED,
                )
            if (!superseded) return ResumeOutcome.BUSY
            releaseSlot()
            val sent =
                submit(
                    roomId = room.id,
                    text =
                        context.getString(
                            R.string.sod_room_interrupted_follow_up,
                            member.mentionSlug,
                        ),
                    forceReadOnly = run.readOnly,
                    dedupKey = "resume:${run.id}",
                )
            if (!sent) {
                // Room became busy or the guard refused: the card comes back
                // and the owner can decide again. Nothing was sent.
                repository.transitionRunState(
                    run.id,
                    RuntimeRoomAgentGateway.RUN_SUPERSEDED,
                    RuntimeRoomAgentGateway.RUN_INTERRUPTED,
                )
                return ResumeOutcome.BUSY
            }
            return ResumeOutcome.FOLLOW_UP_SENT
        } catch (cancellation: CancellationException) {
            withContext(NonCancellable) { revertClaim(run.id) }
            throw cancellation
        } catch (error: Exception) {
            revertClaim(run.id)
            throw error
        }
    }

    /** Returns a claimed resume to the interrupted card; no-op once superseded. */
    private suspend fun revertClaim(runId: String) {
        runCatching {
            repository.transitionRunState(
                runId,
                RuntimeRoomAgentGateway.RUN_RESUME_CLAIMED,
                RuntimeRoomAgentGateway.RUN_INTERRUPTED,
            )
        }
    }

    /**
     * Owner chose "dismiss" on an interrupted turn: claimed by compare-and-set
     * exactly like continue, and nothing is ever re-sent for it.
     */
    suspend fun dismissInterrupted(runId: String): ResumeOutcome {
        val run = repository.run(runId) ?: return ResumeOutcome.NOT_FOUND
        val dismissed =
            repository.transitionRunState(
                run.id,
                RuntimeRoomAgentGateway.RUN_INTERRUPTED,
                RuntimeRoomAgentGateway.RUN_DISMISSED,
            )
        if (!dismissed) return ResumeOutcome.BUSY
        if (!isRunning(run.roomId)) {
            runCatching {
                repository.appendMessage(
                    roomId = run.roomId,
                    authorKind = RoomAuthorKind.SYSTEM.name,
                    authorMemberId = null,
                    text = context.getString(R.string.sod_room_interrupted_dismissed),
                )
            }
        }
        return ResumeOutcome.DISMISSED
    }

    companion object {
        const val TASK_RUNNING = "running"
    }

    /**
     * Startup reconciliation: a run left unfinished by a killed process is marked
     * interrupted, announced in its room, and notified with a deep link to that
     * room, where the continue/dismiss card waits (Phase 5d). It is never
     * re-sent automatically — the member may already have executed tools, and
     * only the owner decides what happens next. A run killed mid-resume-claim
     * returns to the card silently; it was already announced once.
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
        unfinished
            .filter { it.state != RuntimeRoomAgentGateway.RUN_RESUME_CLAIMED }
            .map { it.roomId }
            .distinct()
            .forEach { roomId ->
                runCatching {
                    repository.appendMessage(
                        roomId = roomId,
                        authorKind = RoomAuthorKind.SYSTEM.name,
                        authorMemberId = null,
                        text = context.getString(R.string.sod_room_interrupted_announce),
                    )
                }
                runCatching { notifications.notifyRoomInterrupted(roomId) }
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
