package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageError
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.core.security.ApprovalPolicy
import com.yugahashimoto.andcode.core.security.SecretRedaction
import com.yugahashimoto.andcode.data.room.ApprovalRecordEntity
import com.yugahashimoto.andcode.data.room.MemberSessionEntity
import com.yugahashimoto.andcode.data.room.RoomRepository
import com.yugahashimoto.andcode.data.room.RunEntity
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * Phase 5b real gateway: one OpenCode member, running the official unmodified OpenCode
 * inside PRoot, signed in with the owner's ordinary account (free models / free quota /
 * subscription — the room does not distinguish; whatever the connected account provides
 * is what the member gets, labelled honestly in the UI).
 *
 * Wiring rules that must not regress:
 * - The target comes from the app's MANUAL [RuntimeRegistry] (the one built in
 *   AndCodeApplication), never from Koin, whose registry has no Claude and can drift.
 * - The target must be the LOCAL OpenCode runtime. A remote OpenCode server is never
 *   substituted: the member's account and workspace live on this device.
 * - No token is ever read or held here. Provider auth stays inside OpenCode's own store,
 *   in the account's own sign-in. The room passes no API key; note the shared OpenCode
 *   server process means per-member environment stripping is not possible in 5b — that
 *   needs the isolated-HOME phase, and the UI must not claim otherwise.
 * - Approvals are decided by the user on an in-room card, once only. Read-only turns
 *   reject every permission request. Dangerous actions (Phase 4 [ApprovalPolicy]) are
 *   labelled and, like everything else here, never auto-approved or remembered.
 *
 * Turn settling copies the schedule service's proven pattern: subscribe to events before
 * sending, then race the event stream against transcript polling, extracting the reply
 * against a baseline of message ids taken before the prompt was sent.
 */
class RuntimeRoomAgentGateway(
    private val registry: RuntimeRegistry,
    private val repository: RoomRepository,
    private val roomId: String,
    private val workspacePath: String,
    private val approvals: RoomApprovalBroker,
    /** Null when the local PRoot runtime is ready, else a user-readable reason. */
    private val ensureLocalRuntime: suspend () -> String?,
    private val approvalTimeoutMillis: Long = RoomPolicy().approvalTimeoutMillis,
    private val pollIntervalMillis: Long = DEFAULT_POLL_INTERVAL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) : RoomAgentGateway {
    override suspend fun runTurn(request: RoomTurnRequest): RoomTurnResult =
        when (val preparation = prepareTurn(request.member)) {
            is Preparation.Rejected -> preparation.failure
            is Preparation.Ready -> runPreparedTurn(request, preparation.value)
        }

    /** A turn that passed every preflight check: the connected target and its session. */
    private data class PreparedTurn(
        val target: RuntimeTarget,
        val sessionId: String,
        val member: RoomMember,
    )

    /** Preflight outcome: either the prepared turn, or the failure to report as-is. */
    private sealed interface Preparation<out T> {
        data class Ready<T>(val value: T) : Preparation<T>

        data class Rejected(val failure: RoomTurnResult.Failure) : Preparation<Nothing>
    }

    /**
     * Every check that must pass before a run is recorded, in order: the member is
     * runnable, the local target connects, and a session opens. A rejection here has
     * sent nothing and recorded nothing.
     */
    private suspend fun prepareTurn(member: RoomMember): Preparation<PreparedTurn> {
        validateMember(member)?.let { return Preparation.Rejected(it) }
        val target =
            when (val connected = connectLocalTarget(member)) {
                is Preparation.Rejected -> return connected
                is Preparation.Ready -> connected.value
            }
        val effective =
            when (val resolved = resolveEffectiveMember(target, member)) {
                is Preparation.Rejected -> return resolved
                is Preparation.Ready -> resolved.value
            }
        val session =
            when (val opened = resolveSession(target, effective)) {
                is Preparation.Rejected -> return opened
                is Preparation.Ready -> opened.value
            }
        return Preparation.Ready(PreparedTurn(target, session.id, effective))
    }

    /** Why [member] cannot run at all, or null when the selection is runnable. */
    private fun validateMember(member: RoomMember): RoomTurnResult.Failure? {
        if (member.toolId != LocalAgent.OPEN_CODE.id) {
            return RoomTurnResult.Failure(
                "Member @${member.mentionSlug} uses '${member.toolId}', which the room cannot run yet; " +
                    "Phase 5b runs one OpenCode member only.",
            )
        }
        if ((member.providerId == null) != (member.modelId == null)) {
            return RoomTurnResult.Failure(
                "Member @${member.mentionSlug} has only half a model selection " +
                    "(provider=${member.providerId}, model=${member.modelId}); pick both or neither.",
            )
        }
        return null
    }

    /**
     * The member with an explicit provider/model. A member left on the account default
     * gets the catalog's default connected model named explicitly, exactly as a normal
     * chat always sends its picked model: prompting a fresh ACP session with no model
     * selected fails every turn with a generic service error on device.
     */
    private suspend fun resolveEffectiveMember(
        target: RuntimeTarget,
        member: RoomMember,
    ): Preparation<RoomMember> {
        if (member.providerId != null && member.modelId != null) {
            return Preparation.Ready(member)
        }
        val catalog =
            runCatching { target.listProviders() }.getOrElse { error ->
                return Preparation.Rejected(
                    RoomTurnResult.Failure(
                        "Could not load the connected account's models for @${member.mentionSlug}: " +
                            (error.message ?: error.javaClass.simpleName),
                    ),
                )
            }
        val connected = catalog.all.filter { it.id in catalog.connected && it.models.isNotEmpty() }
        val defaultPick =
            connected.firstNotNullOfOrNull { provider ->
                catalog.default[provider.id]
                    ?.takeIf { it in provider.models }
                    ?.let { provider.id to it }
            }
        val pick =
            defaultPick
                ?: connected.firstOrNull()?.let { provider -> provider.id to provider.models.keys.first() }
                ?: return Preparation.Rejected(
                    RoomTurnResult.Failure(
                        "No connected model is available for @${member.mentionSlug}; " +
                            "connect a provider in OpenCode or pick a model for the member.",
                    ),
                )
        return Preparation.Ready(member.copy(providerId = pick.first, modelId = pick.second))
    }

    /** The connected local OpenCode target, or why [member] cannot reach it. */
    private suspend fun connectLocalTarget(member: RoomMember): Preparation<RuntimeTarget> {
        val target =
            localOpenCodeTarget()
                ?: return Preparation.Rejected(
                    RoomTurnResult.Failure(
                        "The local OpenCode runtime is not available, so @${member.mentionSlug} cannot run. " +
                            "A remote server is never substituted for the on-device account.",
                    ),
                )
        ensureLocalRuntime()?.let { reason ->
            return Preparation.Rejected(RoomTurnResult.Failure("Local runtime is not ready: $reason"))
        }
        target.connect().onFailure { error ->
            return Preparation.Rejected(
                RoomTurnResult.Failure(
                    "Could not connect to the local OpenCode runtime: ${error.message ?: error.javaClass.simpleName}",
                ),
            )
        }
        return Preparation.Ready(target)
    }

    /** Records the run, executes the prepared turn, and records how it settled. */
    private suspend fun runPreparedTurn(
        request: RoomTurnRequest,
        prepared: PreparedTurn,
    ): RoomTurnResult {
        val member = prepared.member
        val target = prepared.target
        val sessionId = prepared.sessionId
        val baselineIds =
            runCatching { target.listMessages(sessionId).map { it.info.id }.toSet() }
                .getOrElse { emptySet() }

        val run =
            RunEntity(
                id = UUID.randomUUID().toString(),
                roomId = roomId,
                memberId = member.id,
                state = RUN_SENDING,
                startedAtMillis = clock(),
            )
        // Outbox first: a kill after this point leaves a recorded, unfinished run that
        // startup reconciliation marks interrupted instead of silently re-running it.
        repository.upsertRun(run)

        return try {
            val result = executeTurn(target, member, sessionId, baselineIds, request, run)
            repository.upsertRun(
                run.copy(
                    state = if (result is RoomTurnResult.Reply) RUN_COMPLETED else RUN_FAILED,
                    finishedAtMillis = clock(),
                    inputTokens = (result as? RoomTurnResult.Reply)?.inputTokens,
                    outputTokens = (result as? RoomTurnResult.Reply)?.outputTokens,
                    reportedCost = (result as? RoomTurnResult.Reply)?.reportedCost,
                ),
            )
            result
        } catch (cancellation: CancellationException) {
            // Engine timeout or user stop: abort the member's session so it does not keep
            // writing after the room has moved on, record the interruption, rethrow.
            runCatching { target.abortSession(sessionId) }
            runCatching {
                repository.upsertRun(
                    run.copy(state = RUN_INTERRUPTED, finishedAtMillis = clock()),
                )
            }
            throw cancellation
        } catch (error: Exception) {
            repository.upsertRun(run.copy(state = RUN_FAILED, finishedAtMillis = clock()))
            RoomTurnResult.Failure(
                "@${member.mentionSlug} failed: ${error.message ?: error.javaClass.simpleName}",
            )
        }
    }

    private suspend fun executeTurn(
        target: RuntimeTarget,
        member: RoomMember,
        sessionId: String,
        baselineIds: Set<String>,
        request: RoomTurnRequest,
        run: RunEntity,
    ): RoomTurnResult =
        coroutineScope {
            val state = TurnState()
            // Approval handlers launch in this turn scope, never the watcher's:
            // cancelling the watcher below must not kill a handler still waiting
            // out its approval timeout, or the ask is dropped with no rejection
            // and no audit record.
            val turnScope = this
            // Subscribe before sending: a fast runtime can emit idle during sendMessage.
            val watcher: Job =
                async(start = CoroutineStart.UNDISPATCHED) {
                    watchEvents(target, member, sessionId, request.readOnly, state, turnScope)
                }
            val exitWatcher: Job? =
                target.processExits?.let { exits ->
                    launch {
                        exits.collect { state.processExited = true }
                    }
                }
            try {
                target.sendMessage(
                    sessionId,
                    PromptRequest(
                        text = request.contextPacket,
                        providerId = member.providerId,
                        modelId = member.modelId,
                        // Read-only turns also run under OpenCode's built-in plan agent;
                        // permission rejection below is the second line of defence.
                        agent = if (request.readOnly) READ_ONLY_AGENT else null,
                    ),
                )
                repository.upsertRun(run.copy(state = RUN_RUNNING))
                awaitReply(target, member, sessionId, baselineIds, state)
            } finally {
                // Drain before cancelling the watcher: the reply can settle by
                // transcript polling while a PermissionAsked event is still queued
                // in the stream, and cancelling here would drop that ask entirely
                // (no rejection, no audit record). Events are handled in order, so
                // seeing idle proves every earlier ask was launched as a handler;
                // a handler appearing proves the same for its own ask. Bounded by
                // the same grace, and skipped on cancellation.
                if (isActive && !state.idleSeen) {
                    withTimeoutOrNull(HANDLER_GRACE_MS) {
                        while (!state.idleSeen &&
                            synchronized(state.handlerJobs) { state.handlerJobs.isEmpty() }
                        ) {
                            delay(EVENT_DRAIN_POLL_MS)
                        }
                    }
                }
                watcher.cancel()
                exitWatcher?.cancel()
                // Approval handlers are children of this scope: give quick ones (a
                // read-only rejection, an answered card) a short grace to land their
                // response and audit record, then cancel any still waiting on the user
                // so a settled turn never hangs on a stale card. On cancellation
                // (timeout/user stop) skip the grace entirely.
                if (isActive) {
                    val handlers = synchronized(state.handlerJobs) { state.handlerJobs.toList() }
                    withTimeoutOrNull(HANDLER_GRACE_MS) { handlers.forEach { it.join() } }
                    handlers.forEach { it.cancel() }
                }
            }
        }

    private class TurnState {
        @Volatile var idleSeen = false

        @Volatile var sessionError: String? = null

        @Volatile var processExited = false

        val handlerJobs = mutableListOf<Job>()
    }

    private suspend fun watchEvents(
        target: RuntimeTarget,
        member: RoomMember,
        sessionId: String,
        readOnly: Boolean,
        state: TurnState,
        scope: CoroutineScope,
    ) {
        runCatching {
            target.events().collect { event ->
                handleEvent(event, target, member, sessionId, readOnly, state, scope)
            }
        }.onFailure { error ->
            if (error is CancellationException) throw error
            // Stream died; transcript polling still settles the turn.
        }
    }

    /** Routes one runtime event: session state settles the turn, asks go to the user. */
    private fun handleEvent(
        event: OpenCodeEvent,
        target: RuntimeTarget,
        member: RoomMember,
        sessionId: String,
        readOnly: Boolean,
        state: TurnState,
        scope: CoroutineScope,
    ) {
        when (event) {
            is OpenCodeEvent.SessionIdle,
            is OpenCodeEvent.SessionStatusChanged,
            is OpenCodeEvent.SessionError,
            -> handleSessionEvent(event, sessionId, state)
            is OpenCodeEvent.PermissionAsked ->
                if (event.request.sessionId == sessionId) {
                    launchHandler(state, scope) { handlePermission(target, member, event.request, readOnly) }
                }
            is OpenCodeEvent.QuestionAsked ->
                if (event.request.sessionId == sessionId) {
                    launchHandler(state, scope) { handleQuestion(target, member, event.request) }
                }
            is OpenCodeEvent.PermissionReplied ->
                if (event.sessionId == sessionId) {
                    approvals.decide(event.requestId, RoomApprovalDecision.AnsweredElsewhere)
                }
            is OpenCodeEvent.QuestionReplied ->
                if (event.sessionId == sessionId) {
                    approvals.decide(event.requestId, RoomApprovalDecision.AnsweredElsewhere)
                }
            else -> Unit
        }
    }

    /** Idle and error signals for this turn's session, recorded on [state]. */
    private fun handleSessionEvent(
        event: OpenCodeEvent,
        sessionId: String,
        state: TurnState,
    ) {
        when (event) {
            is OpenCodeEvent.SessionIdle ->
                if (event.sessionId == sessionId) state.idleSeen = true
            is OpenCodeEvent.SessionStatusChanged ->
                if (event.sessionId == sessionId && event.status == "idle") state.idleSeen = true
            is OpenCodeEvent.SessionError ->
                if (event.sessionId == null || event.sessionId == sessionId) {
                    if (!event.isAbort) state.sessionError = event.message ?: event.name
                    state.idleSeen = true
                }
            else -> Unit
        }
    }

    /**
     * Runs an approval handler off the collector: handling suspends on the user's
     * card, and the collector must keep draining events (idle, replies) meanwhile.
     * The job is tracked so a settled turn can grace, then cancel, its handlers.
     */
    private fun launchHandler(
        state: TurnState,
        scope: CoroutineScope,
        handler: suspend () -> Unit,
    ) {
        val job = scope.launch { handler() }
        synchronized(state.handlerJobs) { state.handlerJobs += job }
    }

    private suspend fun handlePermission(
        target: RuntimeTarget,
        member: RoomMember,
        permission: PermissionRequest,
        readOnly: Boolean,
    ) {
        val description =
            SecretRedaction.redact(
                buildString {
                    append(permission.permission)
                    permission.patterns.forEach { append('\n').append(it) }
                },
            )
        if (readOnly) {
            respond(target, permission, PermissionResponse.REJECT)
            recordApproval(member, description, DECISION_REJECTED_READ_ONLY)
            return
        }
        val item =
            PendingRoomApproval(
                id = permission.id,
                roomId = roomId,
                memberId = member.id,
                memberSlug = member.mentionSlug,
                memberName = member.displayName,
                kind = PendingRoomApproval.Kind.PERMISSION,
                description = description,
                riskClass = ApprovalPolicy.classify(permission),
            )
        val decision = withTimeoutOrNull(approvalTimeoutMillis) { approvals.awaitDecision(item) }
        when (decision) {
            RoomApprovalDecision.ApproveOnce -> {
                respond(target, permission, PermissionResponse.ONCE)
                recordApproval(member, description, DECISION_APPROVED_ONCE)
            }
            RoomApprovalDecision.AnsweredElsewhere ->
                recordApproval(member, description, DECISION_ANSWERED_ELSEWHERE)
            else -> {
                // Reject, an answer that makes no sense for a permission, or timeout:
                // silence never approves.
                respond(target, permission, PermissionResponse.REJECT)
                recordApproval(
                    member,
                    description,
                    if (decision == null) DECISION_TIMEOUT_REJECTED else DECISION_REJECTED,
                )
            }
        }
    }

    private suspend fun handleQuestion(
        target: RuntimeTarget,
        member: RoomMember,
        question: QuestionRequest,
    ) {
        val prompt = question.questions.firstOrNull()
        val description = SecretRedaction.redact(prompt?.question ?: "Question from @${member.mentionSlug}")
        val item =
            PendingRoomApproval(
                id = question.id,
                roomId = roomId,
                memberId = member.id,
                memberSlug = member.mentionSlug,
                memberName = member.displayName,
                kind = PendingRoomApproval.Kind.QUESTION,
                description = description,
                options = prompt?.options?.map { it.label }.orEmpty(),
            )
        val decision = withTimeoutOrNull(approvalTimeoutMillis) { approvals.awaitDecision(item) }
        when (decision) {
            is RoomApprovalDecision.Answer -> {
                runCatching {
                    target.answerQuestion(question.id, listOf(listOf(decision.option)), question.directory)
                }
                recordApproval(member, description, DECISION_ANSWERED)
            }
            RoomApprovalDecision.AnsweredElsewhere ->
                recordApproval(member, description, DECISION_ANSWERED_ELSEWHERE)
            else -> {
                runCatching { target.rejectQuestion(question.id, question.directory) }
                recordApproval(
                    member,
                    description,
                    if (decision == null) DECISION_TIMEOUT_REJECTED else DECISION_REJECTED,
                )
            }
        }
    }

    private suspend fun respond(
        target: RuntimeTarget,
        permission: PermissionRequest,
        response: PermissionResponse,
    ) {
        // remember=false always: a room approval is once, never a standing grant.
        runCatching {
            target.respondToPermission(permission.sessionId, permission.id, response, remember = false)
        }
    }

    private suspend fun recordApproval(
        member: RoomMember,
        description: String,
        decision: String,
    ) {
        runCatching {
            repository.upsertApprovalRecord(
                ApprovalRecordEntity(
                    id = UUID.randomUUID().toString(),
                    roomId = roomId,
                    memberId = member.id,
                    description = description,
                    decision = decision,
                    decidedAtMillis = clock(),
                ),
            )
        }
    }

    /**
     * Polls the transcript until the reply settles. The engine's per-turn timeout bounds
     * this loop; a dead process settles it as a failure after one final read.
     */
    private suspend fun awaitReply(
        target: RuntimeTarget,
        member: RoomMember,
        sessionId: String,
        baselineIds: Set<String>,
        state: TurnState,
    ): RoomTurnResult {
        var stableFingerprint: String? = null
        while (true) {
            delay(pollIntervalMillis)
            when (val poll = pollTranscript(target, sessionId, baselineIds, state, stableFingerprint)) {
                is PollOutcome.Settled -> return poll.result
                is PollOutcome.Waiting -> stableFingerprint = poll.stableFingerprint
            }
            state.sessionError?.let { message ->
                return RoomTurnResult.Failure(
                    "@${member.mentionSlug} failed: $message " +
                        "(workspace $workspacePath, model ${member.providerId}/${member.modelId})",
                )
            }
            if (state.processExited) {
                return processExitedResult(target, member, sessionId, baselineIds)
            }
        }
    }

    /** One transcript poll: the settled result, or the fingerprint to compare next time. */
    private sealed interface PollOutcome {
        data class Settled(val result: RoomTurnResult) : PollOutcome

        data class Waiting(val stableFingerprint: String?) : PollOutcome
    }

    /**
     * Reads the transcript once. The event stream knows a finished message from a step
     * boundary; the transcript alone needs the same finished message twice, so a reply
     * seen without idle settles only when its fingerprint repeats on the next poll. A
     * failed read keeps the previous fingerprint; a read with no finished reply clears it.
     */
    private suspend fun pollTranscript(
        target: RuntimeTarget,
        sessionId: String,
        baselineIds: Set<String>,
        state: TurnState,
        stableFingerprint: String?,
    ): PollOutcome {
        val messages =
            runCatching { target.listMessages(sessionId) }.getOrNull()
                ?: return PollOutcome.Waiting(stableFingerprint)
        val settled =
            extractReply(messages, baselineIds, state.idleSeen)
                ?: return PollOutcome.Waiting(null)
        return if (state.idleSeen || settled.fingerprint == stableFingerprint) {
            PollOutcome.Settled(settled.result)
        } else {
            PollOutcome.Waiting(settled.fingerprint)
        }
    }

    /** The turn's outcome after the process died: one final read, else the exit failure. */
    private suspend fun processExitedResult(
        target: RuntimeTarget,
        member: RoomMember,
        sessionId: String,
        baselineIds: Set<String>,
    ): RoomTurnResult {
        val finalMessages =
            runCatching { target.listMessages(sessionId) }.getOrNull().orEmpty()
        return extractReply(finalMessages, baselineIds, idleSeen = true)?.result
            ?: RoomTurnResult.Failure(
                "The local OpenCode process exited during @${member.mentionSlug}'s turn.",
            )
    }

    private data class SettledReply(
        val result: RoomTurnResult,
        val fingerprint: String,
    )

    /** The finished reply among messages newer than [baselineIds], or null while in flight. */
    private fun extractReply(
        messages: List<OpenCodeMessage>,
        baselineIds: Set<String>,
        idleSeen: Boolean,
    ): SettledReply? {
        val newAssistant = newAssistantMessages(messages, baselineIds) ?: return null
        val last = newAssistant.last()
        val fingerprint = "${last.info.id}:${last.info.time.completed}:${last.info.error?.name}"
        last.info.error?.let { error ->
            return SettledReply(RoomTurnResult.Failure(replyErrorMessage(error)), fingerprint)
        }
        if (last.info.time.completed == null && !idleSeen) return null
        val text =
            newAssistant.map { it.text.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")
        return SettledReply(finishedResult(text, last), fingerprint)
    }

    /**
     * Assistant messages newer than [baselineIds], or null while the member has not
     * started replying: no messages yet, the prompt itself still newest, or no new
     * assistant message among them.
     */
    private fun newAssistantMessages(
        messages: List<OpenCodeMessage>,
        baselineIds: Set<String>,
    ): List<OpenCodeMessage>? {
        val newest = messages.lastOrNull() ?: return null
        // The prompt itself is newest until the member starts replying.
        if (newest.info.role == "user") return null
        val newAssistant =
            messages.filter { it.info.id !in baselineIds && it.info.role == "assistant" }
        return newAssistant.takeIf { it.isNotEmpty() }
    }

    /** The user-readable wording for a reply the member's tool reported as an error. */
    private fun replyErrorMessage(error: OpenCodeMessageError): String =
        if (error.isAbort) {
            "The turn was stopped."
        } else {
            error.message ?: error.name ?: "The member's tool reported an error."
        }

    /** A finished reply's result: its text and reported usage, or the empty-reply failure. */
    private fun finishedResult(
        text: String,
        last: OpenCodeMessage,
    ): RoomTurnResult =
        if (text.isEmpty()) {
            RoomTurnResult.Failure("The member finished without a text reply.")
        } else {
            RoomTurnResult.Reply(
                text = text,
                inputTokens = last.info.tokens?.input,
                outputTokens = last.info.tokens?.output,
                reportedCost = last.info.cost,
            )
        }

    /**
     * The member's persistent session, created on first mention in the room workspace.
     * A binding whose session no longer answers is replaced (generation + 1); the context
     * packet's delta carries continuity, and the replacement is visible in the binding.
     */
    private suspend fun resolveSession(
        target: RuntimeTarget,
        member: RoomMember,
    ): Preparation<SessionRef> {
        val existing = repository.latestMemberSession(member.id)
        if (existing != null && existing.state == SESSION_ACTIVE && existing.runtimeId == target.id) {
            val alive =
                runCatching { target.listMessages(existing.sessionId) }.isSuccess
            if (alive) return Preparation.Ready(SessionRef(existing.sessionId))
        }
        val created =
            runCatching {
                target.createSession(
                    title = "Sōd room @${member.mentionSlug}",
                    directory = workspacePath,
                )
            }.getOrElse { error ->
                return Preparation.Rejected(
                    RoomTurnResult.Failure(
                        "Could not open a session for @${member.mentionSlug} in $workspacePath: " +
                            (error.message ?: error.javaClass.simpleName),
                    ),
                )
            }
        repository.upsertMemberSession(
            MemberSessionEntity(
                id = UUID.randomUUID().toString(),
                memberId = member.id,
                runtimeId = target.id,
                sessionId = created.id,
                generation = (existing?.generation ?: 0) + 1,
                state = SESSION_ACTIVE,
                updatedAtMillis = clock(),
            ),
        )
        return Preparation.Ready(SessionRef(created.id))
    }

    private data class SessionRef(val id: String)

    private fun localOpenCodeTarget(): RuntimeTarget? =
        registry.targets.value.firstOrNull { target ->
            target.agent == LocalAgent.OPEN_CODE &&
                target.type == RuntimeType.LOCAL &&
                target.kind == BackendKind.LOCAL
        }

    companion object {
        const val RUN_SENDING = "sending"
        const val RUN_RUNNING = "running"
        const val RUN_COMPLETED = "completed"
        const val RUN_FAILED = "failed"
        const val RUN_INTERRUPTED = "interrupted"
        const val SESSION_ACTIVE = "active"

        const val DECISION_APPROVED_ONCE = "approved-once"
        const val DECISION_REJECTED = "rejected"
        const val DECISION_TIMEOUT_REJECTED = "timeout-rejected"
        const val DECISION_REJECTED_READ_ONLY = "rejected-read-only"
        const val DECISION_ANSWERED = "answered"
        const val DECISION_ANSWERED_ELSEWHERE = "answered-elsewhere"

        private const val READ_ONLY_AGENT = "plan"
        private const val DEFAULT_POLL_INTERVAL_MS = 2_000L
        private const val HANDLER_GRACE_MS = 2_000L
        private const val EVENT_DRAIN_POLL_MS = 25L
    }
}
