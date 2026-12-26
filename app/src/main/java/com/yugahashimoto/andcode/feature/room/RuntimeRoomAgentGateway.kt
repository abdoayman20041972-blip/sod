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
import com.yugahashimoto.andcode.feature.room.vault.FailureClass
import com.yugahashimoto.andcode.feature.room.vault.classifyFailureMessage
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.local.AgentAccountStore
import com.yugahashimoto.andcode.runtime.local.AntigravityPermissionMode
import com.yugahashimoto.andcode.runtime.local.AntigravityTarget
import com.yugahashimoto.andcode.runtime.local.ClaudeCodeTarget
import com.yugahashimoto.andcode.runtime.local.ClaudePermissionMode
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
 * Phase 5b/5c real gateway: official members (OpenCode, Codex, Antigravity, Claude
 * Code) running each tool's own unmodified CLI inside PRoot, signed in with the
 * owner's ordinary account (free models / free quota / subscription — the room does
 * not distinguish; whatever the connected account provides is what the member gets,
 * labelled honestly in the UI), plus manual experimental members ([RoomManualBroker])
 * for destinations with no official door in the app. Chinese models are official
 * members when connected inside OpenCode and picked as the member's provider/model;
 * otherwise they are manual members. An API key is never the foundation.
 *
 * Wiring rules that must not regress:
 * - The target comes from the app's MANUAL [RuntimeRegistry] (the one built in
 *   AndCodeApplication), never from Koin, whose registry has no Claude and can drift.
 * - The target must be the member tool's LOCAL runtime. A remote server is never
 *   substituted: the member's account and workspace live on this device.
 * - No token is ever read or held here. Provider auth stays inside each tool's own
 *   store, in the account's own sign-in. The room passes no API key. Phase 8:
 *   each member's account profile names an isolated HOME; before a turn the
 *   gateway activates that account manually (the owner's pick, recorded in
 *   the audit log) and restarts the tool process when the pick changed, so
 *   the turn runs under that account's HOME with API keys stripped. Nothing
 *   rotates automatically on quota or failure. Isolation is partial — one
 *   Android UID — and the UI states that limit.
 * - A fixed-provider tool (Codex/Antigravity/Claude Code) only ever receives its own
 *   provider id, so the model the room shows is the model that runs; a mismatched
 *   provider is rejected before sending, never silently ignored by the tool.
 * - Approvals are decided by the user on an in-room card, once only. Read-only turns
 *   reject every permission request and run in the tool's plan mode where it has one.
 *   Dangerous actions (Phase 4 [ApprovalPolicy]) are labelled and, like everything
 *   else here, never auto-approved or remembered. Where a tool's own mode decides
 *   without asking (Antigravity accept-edits, Codex's own approval policy), the room
 *   does not pretend a card appeared; the README states this limit honestly.
 *
 * Turn settling copies the schedule service's proven pattern: subscribe to events before
 * sending, then race the event stream against transcript polling, extracting the reply
 * against a baseline of message ids taken before the prompt was sent. Codex sends
 * non-blocking, Antigravity/Claude Code block until the turn ends; the watcher and
 * approval handlers run concurrently either way.
 */
@Suppress("LongParameterList", "LargeClass", "TooManyFunctions") // One gateway per room run; see class doc.
class RuntimeRoomAgentGateway(
    private val registry: RuntimeRegistry,
    private val repository: RoomRepository,
    private val roomId: String,
    private val workspacePath: String,
    private val approvals: RoomApprovalBroker,
    private val manual: RoomManualBroker = RoomManualBroker(),
    /** Phase 11 web members: the card's WebView bridge answers through here. */
    private val web: RoomWebBroker = RoomWebBroker(),
    /**
     * Phase 11 GLM API member: reads the member's own key from encrypted
     * storage at turn time (its vault entry first, the legacy
     * profile-keyed key as read-only fallback; see RoomCoordinator).
     */
    private val glmApiKeyFor: (member: RoomMember) -> String? = { null },
    private val glmApiClient: GlmApiClient = GlmApiClient(),
    /** Null when the local PRoot runtime is ready, else a user-readable reason. */
    private val ensureLocalRuntime: suspend () -> String?,
    private val approvalTimeoutMillis: Long = RoomPolicy().approvalTimeoutMillis,
    /** Phase 12 external setup resolver; null means no external member can run. */
    private val externalConfig: ExternalConfigProvider? = null,
    /** Phase 12 transports by preset; a missing preset fails loudly, never fakes a reply. */
    private val externalTransports: Map<ExternalPreset, ExternalTransport> = emptyMap(),
    private val turnTimeoutMillis: Long = RoomPolicy().turnTimeoutMillis,
    /**
     * Phase 13 ACP door launcher; null when ACP members cannot run in this
     * build/wiring, which fails their turns explicitly instead of silently
     * falling back to the direct door.
     */
    private val acpTransportFactory: RoomAcpTransportFactory? = null,
    private val pollIntervalMillis: Long = DEFAULT_POLL_INTERVAL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Phase 10 per-member/per-tool turn queue. Shared process-wide by
     * default: one tool has one process and one active account, so turns
     * of same-tool members (even in different rooms) must serialize here,
     * or one member's account switch would kill another's live turn.
     */
    private val turnGate: MemberTurnGate = MemberTurnGate.shared,
) : RoomAgentGateway {
    override suspend fun runTurn(request: RoomTurnRequest): RoomTurnResult =
        turnGate.withTurn(request.member.identity) { runTurnLocked(request) }

    private suspend fun runTurnLocked(request: RoomTurnRequest): RoomTurnResult {
        // Phase 6 boundary: whatever a member (official or manual) returns is
        // secret-redacted here, before the engine stores it or hands it to the
        // next member - the engine/repository scrub again at rest.
        val result =
            if (RoomTools.isManual(request.member.toolId)) {
                runManualTurn(request)
            } else if (RoomTools.isWeb(request.member.toolId)) {
                runWebTurn(request)
            } else if (RoomTools.isGlmApi(request.member.toolId)) {
                runGlmApiTurn(request)
            } else if (RoomTools.isExternal(request.member.toolId)) {
                runExternalTurn(request)
            } else if (RoomTools.isAcp(request.member.toolId)) {
                runAcpTurn(request)
            } else {
                when (val preparation = prepareTurn(request)) {
                    is Preparation.Rejected -> preparation.failure
                    is Preparation.Ready -> runPreparedTurn(request, preparation.value)
                }
            }
        return when (result) {
            is RoomTurnResult.Reply -> result.copy(text = SecretRedaction.redact(result.text))
            is RoomTurnResult.Failure -> result.copy(message = SecretRedaction.redact(result.message))
            else -> result
        }
    }

    /**
     * A failure whose [message] is the provider/tool's own status text,
     * classified for the "needs you" inbox ([classifyFailureMessage]).
     * Static room-configuration failures keep the default
     * [FailureClass.UNKNOWN] instead of being classified from wording
     * that was never a provider status.
     */
    private fun classifiedFailure(message: String): RoomTurnResult.Failure =
        RoomTurnResult.Failure(message, failure = classifyFailureMessage(message))

    /**
     * An owner-cancelled or empty-reply outcome: the turn failed, but
     * there is no member failure for the owner to finish, so the engine
     * records no "needs you" item for it.
     */
    private fun unrecordedFailure(message: String): RoomTurnResult.Failure =
        RoomTurnResult.Failure(message, recordInNeedsYou = false)

    /**
     * Phase 13 ACP turn: the member's official tool driven over the Agent
     * Client Protocol through its adapter, in PRoot, under the account
     * profile's isolated HOME (shared with the base tool's direct door).
     * Claude Code/Codex keep their existing direct members untouched; this
     * door runs only for a member the owner explicitly made an ACP member.
     * Muse Code is Meta's coding agent, not personal Muse or its memory.
     *
     * Strictness, same as every official member: the account is resolved
     * with no substitution, the base tool's direct process is stopped and
     * verified dead before the adapter launches (one process per account
     * HOME at a time), the packet is secret-redacted at the send, every
     * tool permission request goes to the in-room card once (read-only and
     * timeout reject, `allow_always` is never selected), and the adapter
     * process is verified dead before the turn returns, so the next turn
     * may switch accounts. The session binding is per member and account;
     * a missing adapter/CLI fails explicitly naming what is missing.
     */
    @Suppress("LongMethod", "ReturnCount", "CyclomaticComplexMethod") // One ACP turn, preflight to settlement.
    private suspend fun runAcpTurn(request: RoomTurnRequest): RoomTurnResult {
        val member = request.member
        val definition =
            RoomTools.acpMember(member.toolId)
                ?: return RoomTurnResult.Failure(
                    "Member @${member.mentionSlug} uses unknown ACP tool '${member.toolId}'.",
                )
        if (member.providerId != null || member.modelId != null) {
            return RoomTurnResult.Failure(
                "Member @${member.mentionSlug} names a provider/model, but ACP members run " +
                    "the account's own default model; pick the account default for this member.",
            )
        }
        val factory =
            acpTransportFactory
                ?: return RoomTurnResult.Failure(
                    "${definition.displayName} cannot run: no ACP launcher is wired in this build. " +
                        "The direct ${definition.baseToolId} door was not substituted.",
                )
        ensureLocalRuntime()?.let { reason ->
            return RoomTurnResult.Failure(
                "Local runtime is not ready: $reason",
                failure = classifyFailureMessage(reason),
            )
        }
        // Stop the base tool's direct process (verified dead) before the
        // adapter touches the same account HOME, switching or not: two
        // processes of one tool in one config directory can corrupt each
        // other's session store. Muse Code has no direct target yet.
        val directTarget =
            LocalAgent.fromId(definition.baseToolId)?.let { localTargetFor(it) }
        val accountId =
            when (
                val activated =
                    activateMemberAccount(member) {
                        directTarget?.disconnectAwait()
                    }
            ) {
                is Preparation.Rejected -> return activated.failure
                is Preparation.Ready -> activated.value
            }
        if (directTarget != null) {
            val stopped = runCatching { directTarget.disconnectAwait() }
            if (stopped.isFailure) {
                return RoomTurnResult.Failure(
                    "Cannot run @${member.mentionSlug}: the direct ${definition.baseToolId} " +
                        "process could not be verified dead, so the ACP adapter was not launched " +
                        "beside it under the same account HOME.",
                )
            }
        }
        val runtimeId = "${member.toolId}:$accountId"
        val existing = repository.latestMemberSession(member.id)
        val existingSessionId =
            existing
                ?.takeIf { it.state == SESSION_ACTIVE && it.runtimeId == runtimeId }
                ?.sessionId
        val run =
            RunEntity(
                id = UUID.randomUUID().toString(),
                roomId = roomId,
                memberId = member.id,
                state = RUN_SENDING,
                startedAtMillis = clock(),
                sessionId = existingSessionId,
                runtimeId = runtimeId,
                sendFingerprint = RoomFingerprints.turn(roomId, member.id, request.contextPacket),
                kind = request.kind.name,
                readOnly = request.readOnly,
            )
        repository.upsertRun(run)
        return try {
            val packetReport = SecretRedaction.redactWithReport(request.contextPacket)
            if (packetReport.hasSecrets) {
                audit(
                    RoomAuditType.REDACTION_APPLIED,
                    member,
                    actorKind = "SYSTEM",
                    redaction = packetReport,
                    detail = "acp-packet",
                )
            }
            audit(
                RoomAuditType.TURN_DELIVERED,
                member,
                actorKind = "SYSTEM",
                detail = "${request.kind.name} acp${if (request.readOnly) " read-only" else ""}",
            )
            val outcome =
                RoomAcpTurnRunner(factory).runTurn(
                    member = definition,
                    accountId = accountId,
                    workspaceGuestPath = workspacePath,
                    existingSessionId = existingSessionId,
                    prompt = packetReport.text,
                    turnTimeoutMillis = turnTimeoutMillis,
                    decidePermission = { permission ->
                        decideAcpPermission(member, permission, request.readOnly)
                    },
                )
            if (outcome.sessionCreated || outcome.sessionId != existingSessionId) {
                repository.upsertMemberSession(
                    MemberSessionEntity(
                        id = UUID.randomUUID().toString(),
                        memberId = member.id,
                        runtimeId = runtimeId,
                        sessionId = outcome.sessionId,
                        generation = (existing?.generation ?: 0) + 1,
                        state = SESSION_ACTIVE,
                        updatedAtMillis = clock(),
                    ),
                )
            }
            val result: RoomTurnResult =
                when {
                    outcome.cancelled ->
                        unrecordedFailure(
                            "@${member.mentionSlug}'s ACP turn was cancelled by the tool.",
                        )
                    outcome.text.isBlank() ->
                        unrecordedFailure(
                            "@${member.mentionSlug} returned an empty ACP reply.",
                        )
                    else ->
                        RoomTurnResult.Reply(
                            text = outcome.text,
                            inputTokens = outcome.inputTokens,
                            outputTokens = outcome.outputTokens,
                        )
                }
            repository.upsertRun(
                run.copy(
                    state = if (result is RoomTurnResult.Reply) RUN_COMPLETED else RUN_FAILED,
                    finishedAtMillis = clock(),
                    sessionId = outcome.sessionId,
                    inputTokens = (result as? RoomTurnResult.Reply)?.inputTokens,
                    outputTokens = (result as? RoomTurnResult.Reply)?.outputTokens,
                ),
            )
            result
        } catch (cancellation: CancellationException) {
            runCatching {
                repository.upsertRun(run.copy(state = RUN_INTERRUPTED, finishedAtMillis = clock()))
            }
            throw cancellation
        } catch (error: Exception) {
            repository.upsertRun(run.copy(state = RUN_FAILED, finishedAtMillis = clock()))
            classifiedFailure(
                "@${member.mentionSlug} failed: ${error.message ?: error.javaClass.simpleName}",
            )
        }
    }

    /**
     * One ACP permission request decided on the in-room card: approve once
     * or reject, read-only and timeout reject, never remembered. The
     * description arrived secret-redacted and is classified by the Phase 4
     * policy exactly like a direct member's request.
     */
    private suspend fun decideAcpPermission(
        member: RoomMember,
        permission: RoomAcpPermissionRequest,
        readOnly: Boolean,
    ): Boolean {
        val report = SecretRedaction.redactWithReport(permission.description)
        val risk =
            ApprovalPolicy.classify(
                PermissionRequest(
                    id = UUID.randomUUID().toString(),
                    sessionId = member.id,
                    permission = permission.kind,
                    patterns = listOf(report.text),
                    canAlwaysAllow = false,
                ),
            )
        if (readOnly) {
            recordApproval(member, report.text, DECISION_REJECTED_READ_ONLY, risk, "SYSTEM", report, "acp-permission")
            return false
        }
        val item =
            PendingRoomApproval(
                id = UUID.randomUUID().toString(),
                roomId = roomId,
                memberId = member.id,
                memberSlug = member.mentionSlug,
                memberName = member.displayName,
                kind = PendingRoomApproval.Kind.PERMISSION,
                description = report.text,
                riskClass = risk,
                createdAtMillis = clock(),
                timeoutMillis = approvalTimeoutMillis,
            )
        val decision = withTimeoutOrNull(approvalTimeoutMillis) { approvals.awaitDecision(item) }
        val approved = decision == RoomApprovalDecision.ApproveOnce
        recordApproval(
            member,
            report.text,
            when {
                approved -> DECISION_APPROVED_ONCE
                decision == null -> DECISION_TIMEOUT_REJECTED
                else -> DECISION_REJECTED
            },
            risk,
            if (decision == null) "SYSTEM" else "USER",
            report,
            "acp-permission",
        )
        return approved
    }

    /**
     * A manual experimental turn: record the run (outbox), show the owner the
     * secret-redacted packet on a card, and wait for the reply they paste back.
     * The imported reply is untrusted member text; it grants no approval. A
     * cancel or the engine's manual timeout fails the turn honestly.
     */
    private suspend fun runManualTurn(request: RoomTurnRequest): RoomTurnResult {
        val member = request.member
        val run =
            RunEntity(
                id = UUID.randomUUID().toString(),
                roomId = roomId,
                memberId = member.id,
                state = RUN_RUNNING,
                startedAtMillis = clock(),
                sendFingerprint = RoomFingerprints.turn(roomId, member.identity, request.contextPacket),
                kind = request.kind.name,
                readOnly = request.readOnly,
                accountProfileId = member.accountProfileId,
                toolId = member.toolId,
            )
        repository.upsertRun(run)
        val packetReport = SecretRedaction.redactWithReport(request.contextPacket)
        audit(
            RoomAuditType.TURN_DELIVERED,
            member,
            actorKind = "SYSTEM",
            detail = "manual:${RoomTools.manualPreset(member.toolId) ?: "manual"} ${request.kind.name}",
        )
        if (packetReport.hasSecrets) {
            audit(
                RoomAuditType.REDACTION_APPLIED,
                member,
                actorKind = "SYSTEM",
                redaction = packetReport,
                detail = "manual-packet",
            )
        }
        return try {
            val decision =
                manual.awaitDecision(
                    PendingManualTask(
                        id = run.id,
                        roomId = roomId,
                        memberId = member.id,
                        memberSlug = member.mentionSlug,
                        memberName = member.displayName,
                        preset = RoomTools.manualPreset(member.toolId) ?: "manual",
                        kind = request.kind,
                        packet = packetReport.text,
                        redactionCount = packetReport.totalCount,
                        redactionKinds = packetReport.kindsSummary(),
                    ),
                )
            when (decision) {
                is ManualTaskDecision.Imported -> {
                    val reply = decision.reply.trim()
                    // The reply itself is never audited - only that it was
                    // imported and how much of it had to be scrubbed.
                    audit(
                        RoomAuditType.MANUAL_IMPORTED,
                        member,
                        actorKind = "USER",
                        redaction = SecretRedaction.redactWithReport(reply),
                        detail = if (reply.isEmpty()) "empty" else "reply",
                    )
                    if (reply.isEmpty()) {
                        repository.upsertRun(run.copy(state = RUN_FAILED, finishedAtMillis = clock()))
                        unrecordedFailure("Manual reply for @${member.mentionSlug} was empty; nothing was imported.")
                    } else {
                        repository.upsertRun(run.copy(state = RUN_COMPLETED, finishedAtMillis = clock()))
                        RoomTurnResult.Reply(text = reply)
                    }
                }
                ManualTaskDecision.Cancelled -> {
                    audit(RoomAuditType.MANUAL_CANCELLED, member, actorKind = "USER")
                    repository.upsertRun(run.copy(state = RUN_FAILED, finishedAtMillis = clock()))
                    unrecordedFailure("Manual task for @${member.mentionSlug} was cancelled by the owner.")
                }
            }
        } catch (cancellation: CancellationException) {
            runCatching {
                repository.upsertRun(run.copy(state = RUN_INTERRUPTED, finishedAtMillis = clock()))
            }
            throw cancellation
        }
    }

    /**
     * A phase 11 web turn: record the run, show the owner the member's own
     * WebView card (sign-in by hand there, captcha included), and wait for
     * the bridge to type the secret-redacted packet and read the reply
     * back. The reply is untrusted member text; it grants no approval and
     * the member has no tools. A bridge failure or cancel fails the turn
     * loudly — never an invented reply, never a silent manual fallback.
     */
    private suspend fun runWebTurn(request: RoomTurnRequest): RoomTurnResult {
        val member = request.member
        val preset = RoomTools.webPreset(member.toolId) ?: "web"
        val run = experimentalRun(request)
        repository.upsertRun(run)
        val packetReport = SecretRedaction.redactWithReport(request.contextPacket)
        audit(
            RoomAuditType.TURN_DELIVERED,
            member,
            actorKind = "SYSTEM",
            detail = "web:$preset ${request.kind.name}",
        )
        if (packetReport.hasSecrets) {
            audit(
                RoomAuditType.REDACTION_APPLIED,
                member,
                actorKind = "SYSTEM",
                redaction = packetReport,
                detail = "web-packet",
            )
        }
        return try {
            val decision =
                web.awaitDecision(
                    PendingWebTask(
                        id = run.id,
                        roomId = roomId,
                        memberId = member.id,
                        memberSlug = member.mentionSlug,
                        memberName = member.displayName,
                        accountProfileId = member.accountProfileId,
                        preset = preset,
                        kind = request.kind,
                        packet = packetReport.text,
                        redactionCount = packetReport.totalCount,
                        redactionKinds = packetReport.kindsSummary(),
                    ),
                )
            when (decision) {
                is WebTaskDecision.Completed -> {
                    val reply = decision.reply.trim()
                    audit(
                        RoomAuditType.WEB_IMPORTED,
                        member,
                        actorKind = "SYSTEM",
                        redaction = SecretRedaction.redactWithReport(reply),
                        detail = if (reply.isEmpty()) "empty" else "reply",
                    )
                    if (reply.isEmpty()) {
                        repository.upsertRun(run.copy(state = RUN_FAILED, finishedAtMillis = clock()))
                        unrecordedFailure(
                            "Web reply for @${member.mentionSlug} was empty; nothing was imported.",
                        )
                    } else {
                        repository.upsertRun(run.copy(state = RUN_COMPLETED, finishedAtMillis = clock()))
                        RoomTurnResult.Reply(text = reply)
                    }
                }
                is WebTaskDecision.Failed -> {
                    audit(RoomAuditType.WEB_FAILED, member, actorKind = "SYSTEM", detail = "bridge")
                    repository.upsertRun(run.copy(state = RUN_FAILED, finishedAtMillis = clock()))
                    classifiedFailure(
                        "Web member @${member.mentionSlug} failed: ${decision.reason}",
                    )
                }
                WebTaskDecision.Cancelled -> {
                    audit(RoomAuditType.WEB_CANCELLED, member, actorKind = "USER")
                    repository.upsertRun(run.copy(state = RUN_FAILED, finishedAtMillis = clock()))
                    unrecordedFailure("Web task for @${member.mentionSlug} was cancelled by the owner.")
                }
            }
        } catch (cancellation: CancellationException) {
            runCatching {
                repository.upsertRun(run.copy(state = RUN_INTERRUPTED, finishedAtMillis = clock()))
            }
            throw cancellation
        }
    }

    /**
     * A phase 11 GLM API-key turn: one official chat completion with the
     * owner's free key, read from encrypted storage at turn time. No
     * tools, untrusted reply text, loud failure on a missing key or any
     * HTTP/parse error; the key itself is never audited or logged.
     */
    private suspend fun runGlmApiTurn(request: RoomTurnRequest): RoomTurnResult {
        val member = request.member
        val run = experimentalRun(request)
        repository.upsertRun(run)
        val packetReport = SecretRedaction.redactWithReport(request.contextPacket)
        audit(
            RoomAuditType.TURN_DELIVERED,
            member,
            actorKind = "SYSTEM",
            detail = "glm-api ${request.kind.name}",
        )
        if (packetReport.hasSecrets) {
            audit(
                RoomAuditType.REDACTION_APPLIED,
                member,
                actorKind = "SYSTEM",
                redaction = packetReport,
                detail = "glm-api-packet",
            )
        }
        return try {
            when (val outcome = glmApiClient.runTurn(glmApiKeyFor(member), packetReport.text)) {
                is GlmApiOutcome.Reply -> {
                    audit(
                        RoomAuditType.WEB_IMPORTED,
                        member,
                        actorKind = "SYSTEM",
                        redaction = SecretRedaction.redactWithReport(outcome.text),
                        detail = "glm-api-reply",
                    )
                    repository.upsertRun(run.copy(state = RUN_COMPLETED, finishedAtMillis = clock()))
                    RoomTurnResult.Reply(text = outcome.text)
                }
                is GlmApiOutcome.Failed -> {
                    audit(RoomAuditType.WEB_FAILED, member, actorKind = "SYSTEM", detail = "glm-api")
                    repository.upsertRun(run.copy(state = RUN_FAILED, finishedAtMillis = clock()))
                    classifiedFailure("GLM API member @${member.mentionSlug} failed: ${outcome.reason}")
                }
            }
        } catch (cancellation: CancellationException) {
            runCatching {
                repository.upsertRun(run.copy(state = RUN_INTERRUPTED, finishedAtMillis = clock()))
            }
            throw cancellation
        }
    }

    /** The outbox run record shared by manual/web/GLM-API experimental turns. */
    private fun experimentalRun(request: RoomTurnRequest): RunEntity =
        RunEntity(
            id = UUID.randomUUID().toString(),
            roomId = roomId,
            memberId = request.member.id,
            state = RUN_RUNNING,
            startedAtMillis = clock(),
            sendFingerprint = RoomFingerprints.turn(roomId, request.member.id, request.contextPacket),
            kind = request.kind.name,
            readOnly = request.readOnly,
        )

    /**
     * A Phase 12 external turn (external:muse via local mused ACP, or
     * external:instinct via the Telegram relay), bound to the member's
     * dedicated account profile. The packet is secret-redacted, the human
     * approves the external send once on the in-room card, and only then does
     * the transport run — inside the engine's sequential queue, so the room
     * still has one writer. An unconfigured member or unbound transport
     * fails loudly with guidance; the reply is redacted and bounded before
     * the room sees it, and it can never grant approval.
     */
    private suspend fun runExternalTurn(request: RoomTurnRequest): RoomTurnResult =
        when (val resolved = resolveExternal(request.member)) {
            is ExternalResolution.Failed -> resolved.failure
            is ExternalResolution.Ready -> executeExternalTurn(request, resolved)
        }

    /** External preflight outcome: ready to send, or the failure to report as-is. */
    private sealed interface ExternalResolution {
        data class Ready(
            val preset: ExternalPreset,
            val config: ExternalMemberConfig,
            val transport: ExternalTransport,
        ) : ExternalResolution

        data class Failed(val failure: RoomTurnResult.Failure) : ExternalResolution
    }

    private fun resolveExternal(member: RoomMember): ExternalResolution {
        val preset = ExternalPreset.fromToolId(member.toolId)
        val state = preset?.let { externalConfig?.configFor(member) }
        val transport = preset?.let { externalTransports[it] }
        return when {
            preset == null ->
                ExternalResolution.Failed(
                    RoomTurnResult.Failure(
                        "Member @${member.mentionSlug} uses unknown external tool '${member.toolId}'; nothing was sent.",
                    ),
                )
            state is ExternalConfigState.NotConfigured ->
                ExternalResolution.Failed(RoomTurnResult.Failure(state.guidance))
            state !is ExternalConfigState.Ready || transport == null ->
                ExternalResolution.Failed(
                    RoomTurnResult.Failure(ExternalBoundary.unboundGuidance(preset)),
                )
            else -> ExternalResolution.Ready(preset, state.config, transport)
        }
    }

    private suspend fun executeExternalTurn(
        request: RoomTurnRequest,
        resolved: ExternalResolution.Ready,
    ): RoomTurnResult {
        val member = request.member
        val run =
            RunEntity(
                id = UUID.randomUUID().toString(),
                roomId = roomId,
                memberId = member.id,
                state = RUN_RUNNING,
                startedAtMillis = clock(),
                sendFingerprint = RoomFingerprints.turn(roomId, member.id, request.contextPacket),
                kind = request.kind.name,
                readOnly = true,
            )
        repository.upsertRun(run)
        val packetReport = SecretRedaction.redactWithReport(request.contextPacket)
        if (packetReport.hasSecrets) {
            audit(
                RoomAuditType.REDACTION_APPLIED,
                member,
                actorKind = "SYSTEM",
                redaction = packetReport,
                detail = "external-packet",
            )
        }
        return try {
            // Sending room context to an external account is an external
            // action: it needs the human's approve-once card every turn.
            // Silence, timeout, or any member message never approves it.
            val sendApproved =
                askHumanExternal(
                    member,
                    "Send this turn's secret-redacted packet to @${member.mentionSlug} " +
                        "(${member.toolId}, dedicated account) and import its reply as untrusted data?",
                    detail = "external-send",
                )
            if (!sendApproved) {
                repository.upsertRun(run.copy(state = RUN_FAILED, finishedAtMillis = clock()))
                unrecordedFailure(
                    "External send to @${member.mentionSlug} was not approved; nothing was sent.",
                )
            } else {
                exchangeExternal(request, resolved, run, packetReport.text)
            }
        } catch (cancellation: CancellationException) {
            runCatching {
                repository.upsertRun(run.copy(state = RUN_INTERRUPTED, finishedAtMillis = clock()))
            }
            throw cancellation
        }
    }

    /** Runs the approved external exchange and settles the run record. */
    private suspend fun exchangeExternal(
        request: RoomTurnRequest,
        resolved: ExternalResolution.Ready,
        run: RunEntity,
        packet: String,
    ): RoomTurnResult {
        val member = request.member
        audit(
            RoomAuditType.TURN_DELIVERED,
            member,
            actorKind = "SYSTEM",
            detail = "external:${resolved.preset.presetId} ${request.kind.name}",
        )
        val result =
            resolved.transport.exchange(
                ExternalExchangeRequest(
                    member = member,
                    config = resolved.config,
                    packet = packet,
                    kind = request.kind,
                    readOnly = true,
                    askHuman = { description ->
                        askHumanExternal(member, description, detail = "external-action")
                    },
                ),
            )
        return when (result) {
            is ExternalExchangeResult.Reply -> {
                val replyReport = SecretRedaction.redactWithReport(result.text)
                if (replyReport.hasSecrets) {
                    audit(
                        RoomAuditType.REDACTION_APPLIED,
                        member,
                        actorKind = "SYSTEM",
                        redaction = replyReport,
                        detail = "external-reply",
                    )
                }
                val reply = ExternalBoundary.sanitizeReply(result.text)
                if (reply.isEmpty()) {
                    repository.upsertRun(run.copy(state = RUN_FAILED, finishedAtMillis = clock()))
                    unrecordedFailure(
                        "External member @${member.mentionSlug} returned an empty reply; nothing was imported.",
                    )
                } else {
                    repository.upsertRun(run.copy(state = RUN_COMPLETED, finishedAtMillis = clock()))
                    RoomTurnResult.Reply(text = reply)
                }
            }
            is ExternalExchangeResult.Failure -> {
                repository.upsertRun(run.copy(state = RUN_FAILED, finishedAtMillis = clock()))
                classifiedFailure(result.message)
            }
        }
    }

    /**
     * The human approve-once card for an external send or an action an
     * external agent asked to perform. Records the decision like every room
     * approval; only an explicit ApproveOnce returns true.
     */
    private suspend fun askHumanExternal(
        member: RoomMember,
        description: String,
        detail: String,
    ): Boolean {
        val report = SecretRedaction.redactWithReport(description)
        val item =
            PendingRoomApproval(
                id = UUID.randomUUID().toString(),
                roomId = roomId,
                memberId = member.id,
                memberSlug = member.mentionSlug,
                memberName = member.displayName,
                kind = PendingRoomApproval.Kind.PERMISSION,
                description = report.text,
                riskClass = ApprovalPolicy.RiskClass.NETWORK,
                createdAtMillis = clock(),
                timeoutMillis = approvalTimeoutMillis,
            )
        val decision = withTimeoutOrNull(approvalTimeoutMillis) { approvals.awaitDecision(item) }
        val approved = decision == RoomApprovalDecision.ApproveOnce
        recordApproval(
            member,
            report.text,
            when {
                approved -> DECISION_APPROVED_ONCE
                decision == null -> DECISION_TIMEOUT_REJECTED
                else -> DECISION_REJECTED
            },
            ApprovalPolicy.RiskClass.NETWORK,
            if (decision == null) "SYSTEM" else "USER",
            report,
            detail,
        )
        return approved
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
    private suspend fun prepareTurn(request: RoomTurnRequest): Preparation<PreparedTurn> {
        val member = request.member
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
        return openSession(request, target, effective)
    }

    /** Opens the session and checks the tool can ask for approval on write turns. */
    private suspend fun openSession(
        request: RoomTurnRequest,
        target: RuntimeTarget,
        effective: RoomMember,
    ): Preparation<PreparedTurn> {
        val member = request.member
        val session =
            when (val opened = resolveSession(target, effective)) {
                is Preparation.Rejected -> return opened
                is Preparation.Ready -> opened.value
            }
        applyPermissionMode(target, session.id, request.readOnly)
        if (!request.readOnly && !target.capabilities.permissions) {
            // Claude Code without its permission bridge cannot ask the owner;
            // running a write turn anyway would break strict approvals, so the
            // turn fails honestly before anything is sent.
            return Preparation.Rejected(
                RoomTurnResult.Failure(
                    "@${member.mentionSlug}'s tool cannot ask for approval right now " +
                        "(permission bridge not ready), so a write turn was not sent. " +
                        "Read-only turns still work.",
                ),
            )
        }
        return Preparation.Ready(PreparedTurn(target, session.id, effective))
    }

    /** Why [member] cannot run at all, or null when the selection is runnable. */
    private fun validateMember(member: RoomMember): RoomTurnResult.Failure? {
        if (LocalAgent.fromId(member.toolId) == null) {
            return RoomTurnResult.Failure(
                "Member @${member.mentionSlug} uses unknown tool '${member.toolId}'; " +
                    "official members run OpenCode, Codex, Antigravity, Claude Code, " +
                    "or an ACP member (acp:claude-code, acp:codex, acp:muse-code), " +
                    "and everything else is a manual experimental member.",
            )
        }
        val fixedProvider = RoomTools.fixedProviderId(member.toolId)
        val wrongProvider =
            fixedProvider != null &&
                member.providerId != null &&
                member.providerId != fixedProvider
        if (wrongProvider && member.providerId !in RoomTools.providerAliases(member.toolId)) {
            return RoomTurnResult.Failure(
                "Member @${member.mentionSlug} names provider '${member.providerId}', but " +
                    "'${member.toolId}' only runs its own provider '$fixedProvider'. " +
                    "Pick a model from that tool's account, or make this an OpenCode member.",
            )
        }
        if (fixedProvider == null && (member.providerId == null) != (member.modelId == null)) {
            return RoomTurnResult.Failure(
                "Member @${member.mentionSlug} has only half a model selection " +
                    "(provider=${member.providerId}, model=${member.modelId}); pick both or neither.",
            )
        }
        return null
    }

    /**
     * Puts the member's session in the mode this turn needs, where the tool has
     * modes: plan for read-only turns, and for write turns the strictest mode
     * that can still write with the owner deciding (Claude Code ask; Antigravity
     * has no ask mode, so accept-edits — edits are accepted by the tool and its
     * other permission requests still reach the in-room card). OpenCode uses its
     * plan agent per prompt instead; Codex follows its own approval policy and
     * its requests reach the card.
     */
    private fun applyPermissionMode(
        target: RuntimeTarget,
        sessionId: String,
        readOnly: Boolean,
    ) {
        when (target) {
            is AntigravityTarget ->
                target.setPermissionMode(
                    if (readOnly) AntigravityPermissionMode.PLAN else AntigravityPermissionMode.ACCEPT_EDITS,
                    sessionId,
                )
            is ClaudeCodeTarget ->
                target.setPermissionMode(
                    if (readOnly) ClaudePermissionMode.PLAN else ClaudePermissionMode.ASK,
                    sessionId,
                )
            else -> Unit
        }
    }

    /**
     * The member with an explicit provider/model. A member left on the account default
     * gets the catalog's default connected model named explicitly, exactly as a normal
     * chat always sends its picked model: prompting a fresh session with no model
     * selected fails every turn with a generic service error on device. For a
     * fixed-provider tool the provider is always that tool's own, so the model shown
     * in the room is the model that runs; a model picked without a provider gets the
     * fixed provider filled in.
     */
    private suspend fun resolveEffectiveMember(
        target: RuntimeTarget,
        member: RoomMember,
    ): Preparation<RoomMember> {
        val fixedProvider = RoomTools.fixedProviderId(member.toolId)
        if (member.modelId != null && (member.providerId != null || fixedProvider != null)) {
            return Preparation.Ready(member.copy(providerId = fixedProvider ?: member.providerId))
        }
        val catalog =
            runCatching { target.listProviders() }.getOrElse { error ->
                return Preparation.Rejected(
                    classifiedFailure(
                        "Could not load the connected account's models for @${member.mentionSlug}: " +
                            (error.message ?: error.javaClass.simpleName),
                    ),
                )
            }
        val connected =
            catalog.all.filter { provider ->
                provider.id in catalog.connected &&
                    provider.models.isNotEmpty() &&
                    (fixedProvider == null || provider.id == fixedProvider)
            }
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
                            "sign in to the member's tool account or pick a model for the member.",
                        failure = FailureClass.SESSION_EXPIRED,
                    ),
                )
        return Preparation.Ready(member.copy(providerId = pick.first, modelId = pick.second))
    }

    /**
     * Phase 8 manual account switch: activates the account home [member]'s
     * profile names before the tool connects. The room is sequential
     * (single writer), so switching the tool's active account between turns
     * cannot race another member of the same tool. A changed pick restarts
     * the tool process — a live process keeps the HOME it launched with.
     * The switch is the owner's recorded pick, never an automatic rotation:
     * quota exhaustion or failure never triggers it.
     */
    private suspend fun activateMemberAccount(
        member: RoomMember,
        target: RuntimeTarget,
    ): Preparation<Unit> =
        when (val activated = activateMemberAccount(member) { target.disconnectAwait() }) {
            is Preparation.Rejected -> activated
            is Preparation.Ready -> Preparation.Ready(Unit)
        }

    /**
     * The account activation itself, returning the resolved account id.
     * [disconnectPrevious] must stop the base tool's running process and
     * verify its death before a switch is recorded; it runs only when the
     * owner's pick actually changes.
     */
    private suspend fun activateMemberAccount(
        member: RoomMember,
        disconnectPrevious: suspend () -> Unit,
    ): Preparation<String> {
        // P0: resolving the member's account must never fall back to
        // whichever account happens to be active. A deleted profile, a
        // profile of another tool, or a malformed/manual configDirRef on an
        // official member fails the turn explicitly before connecting, so
        // no other account's sign-in or quota is ever consumed silently.
        fun reject(reason: String): Preparation<String> =
            Preparation.Rejected(
                RoomTurnResult.Failure(
                    "Cannot run @${member.mentionSlug}: $reason. " +
                        "No account was substituted; fix the member's account profile and retry.",
                ),
            )
        val profile = repository.accountProfile(member.accountProfileId)
        // Phase 10: one resolver for "which account is this member" — the
        // ref must name this profile's own home (or the legacy shared
        // "current" slot, the migrated default account). A ref pointing
        // at another profile's home would run that account, so it fails.
        val accountId =
            resolvedAccountId(profile, member)
                ?: return reject(
                    when {
                        profile == null -> "its account profile no longer exists"
                        profile.toolId != member.toolId -> "its account profile belongs to a different tool"
                        else -> "its account profile names no isolated ${member.toolId} home of its own"
                    },
                )
        // A malformed persisted pick throws in activeAccount; that must
        // not brick the room. The member's own explicit profile is the
        // fresh pick that recovers it: treat it as a switch, disconnect
        // whatever may be running, and record this account explicitly.
        val switching =
            runCatching { AgentAccountStore.activeAccount(member.toolId) }
                .getOrNull() != accountId
        if (switching) {
            // Stop the previous account's process and wait for it: an
            // async disconnect could let connect() reuse the old server
            // (and its HOME) for this member's turn.
            val stopped = runCatching { disconnectPrevious() }
            if (stopped.isFailure) {
                return reject("the previous ${member.toolId} account process could not be stopped")
            }
            val recorded = runCatching { AgentAccountStore.setActive(member.toolId, accountId) }
            if (recorded.isFailure) {
                return reject("the account switch could not be recorded")
            }
            audit(
                RoomAuditType.ACCOUNT_SWITCHED,
                member,
                actorKind = "USER",
                detail = "account:$accountId",
            )
        }
        return Preparation.Ready(accountId)
    }

    /** The connected local target for [member]'s tool, or why it cannot reach it. */
    private suspend fun connectLocalTarget(member: RoomMember): Preparation<RuntimeTarget> {
        val target = LocalAgent.fromId(member.toolId)?.let { localTargetFor(it) }
        val failure =
            when {
                target == null ->
                    "The local ${member.toolId} runtime is not available, so @${member.mentionSlug} cannot run. " +
                        "A remote server is never substituted for the on-device account."
                else -> ensureLocalRuntime()?.let { reason -> "Local runtime is not ready: $reason" }
            }
        if (target == null || failure != null) {
            return Preparation.Rejected(classifiedFailure(failure.orEmpty()))
        }
        return when (val activated = activateMemberAccount(member, target)) {
            is Preparation.Rejected -> activated
            is Preparation.Ready ->
                target.connect().fold(
                    onSuccess = { Preparation.Ready(target) },
                    onFailure = { error ->
                        Preparation.Rejected(
                            classifiedFailure(
                                "Could not connect to the local ${member.toolId} runtime: " +
                                    (error.message ?: error.javaClass.simpleName),
                            ),
                        )
                    },
                )
        }
    }

    /** Records the run, executes the prepared turn, and records how it settled. */
    private suspend fun runPreparedTurn(
        request: RoomTurnRequest,
        prepared: PreparedTurn,
    ): RoomTurnResult {
        val member = prepared.member
        val target = prepared.target
        val sessionId = prepared.sessionId
        // Null when the baseline could not be read: the turn still settles by
        // polling as before, but a later resume must not import a reply
        // against an unknown baseline — it could import an older turn's reply.
        val baselineIds: Set<String>? =
            runCatching { target.listMessages(sessionId).map { it.info.id }.toSet() }
                .getOrNull()

        val run =
            RunEntity(
                id = UUID.randomUUID().toString(),
                roomId = roomId,
                memberId = member.id,
                state = RUN_SENDING,
                startedAtMillis = clock(),
                sessionId = sessionId,
                runtimeId = target.id,
                baselineMessageIds = baselineIds?.joinToString("\n"),
                sendFingerprint = RoomFingerprints.turn(roomId, member.identity, request.contextPacket),
                kind = request.kind.name,
                readOnly = request.readOnly,
                accountProfileId = member.accountProfileId,
                toolId = member.toolId,
            )
        // Outbox first: a kill after this point leaves a recorded, unfinished run that
        // startup reconciliation marks interrupted instead of silently re-running it.
        // Session, baseline and fingerprint ride along so the owner can later
        // import a reply that did complete, instead of re-executing the turn.
        repository.upsertRun(run)

        return try {
            val result =
                executeTurn(target, member, sessionId, baselineIds.orEmpty(), request, run)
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
            classifiedFailure(
                "@${member.mentionSlug} failed: ${error.message ?: error.javaClass.simpleName}",
            )
        }
    }

    /**
     * Phase 5d resume honesty check: if the interrupted turn's reply actually
     * completed in the member's session after the recorded baseline, return it
     * for import instead of re-executing anything. Only a reply the tool
     * itself marked completed, with no error and non-empty text, qualifies;
     * anything else (no baseline recorded, session gone, reply still in
     * flight, manual member) returns null and the owner chooses a follow-up.
     * This reads the transcript only — it sends nothing.
     *
     * Reading the session switches the tool to this member's account, so it
     * queues on the same gate as a turn: it must never switch the account
     * under another member's live turn.
     */
    suspend fun importCompletedReply(
        run: RunEntity,
        member: RoomMember,
    ): RoomTurnResult.Reply? = turnGate.withTurn(member.identity) { importCompletedReplyLocked(run, member) }

    private suspend fun importCompletedReplyLocked(
        run: RunEntity,
        member: RoomMember,
    ): RoomTurnResult.Reply? {
        // Phase 10: a run recorded under another member/account/tool is
        // never read back under this member's account. Legacy runs without
        // a recorded identity still require the same member id.
        val foreignAccount =
            run.accountProfileId != null && run.accountProfileId != member.accountProfileId
        val foreignTool = run.toolId != null && run.toolId != member.toolId
        if (run.memberId != member.id || foreignAccount || foreignTool) return null
        val sessionId =
            run.sessionId.takeUnless {
                isExperimentalTool(member.toolId) || RoomTools.isExternal(member.toolId)
            }
        val baselineIds =
            run.baselineMessageIds?.split("\n")?.filter { it.isNotEmpty() }?.toSet()
        val target: RuntimeTarget? =
            if (sessionId != null && baselineIds != null) {
                when (val connected = connectLocalTarget(member)) {
                    is Preparation.Ready -> connected.value
                    is Preparation.Rejected -> null
                }
            } else {
                null
            }
        val messages =
            if (target != null && sessionId != null) {
                runCatching { target.listMessages(sessionId) }.getOrNull()
            } else {
                null
            }
        val newAssistant =
            if (messages != null && baselineIds != null) {
                newAssistantMessages(messages, baselineIds)
            } else {
                null
            }
        val last = newAssistant?.lastOrNull()
        val text =
            newAssistant
                ?.map { it.text.trim() }
                ?.filter { it.isNotEmpty() }
                ?.joinToString("\n\n")
                .orEmpty()
        return if (last != null && last.info.time.completed != null && last.info.error == null) {
            finishedResult(text, last) as? RoomTurnResult.Reply
        } else {
            null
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
                // Phase 6 boundary: the packet is re-scrubbed at the send itself
                // (the manual path already did this), so no caller can hand an
                // official member an unredacted packet. Count/kinds are audited.
                val packetReport = SecretRedaction.redactWithReport(request.contextPacket)
                if (packetReport.hasSecrets) {
                    audit(
                        RoomAuditType.REDACTION_APPLIED,
                        member,
                        actorKind = "SYSTEM",
                        redaction = packetReport,
                        detail = "official-packet",
                    )
                }
                target.sendMessage(
                    sessionId,
                    PromptRequest(
                        text = packetReport.text,
                        providerId = member.providerId,
                        modelId = member.modelId,
                        // OpenCode turns name their built-in agent explicitly:
                        // read-only runs under plan, a write turn under build —
                        // never null, which would inherit whatever agent the
                        // session last used. Other tools got their plan mode in
                        // prepareTurn, and permission rejection below is the
                        // second line of defence.
                        agent =
                            if (member.toolId == LocalAgent.OPEN_CODE.id) {
                                if (request.readOnly) READ_ONLY_AGENT else WRITE_AGENT
                            } else {
                                null
                            },
                    ),
                )
                repository.upsertRun(run.copy(state = RUN_RUNNING))
                audit(
                    RoomAuditType.TURN_DELIVERED,
                    member,
                    actorKind = "SYSTEM",
                    detail = "${request.kind.name}${if (request.readOnly) " read-only" else ""}",
                )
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
        val report =
            SecretRedaction.redactWithReport(
                buildString {
                    append(permission.permission)
                    permission.patterns.forEach { append('\n').append(it) }
                },
            )
        val description = report.text
        val risk = ApprovalPolicy.classify(permission)
        if (readOnly) {
            respond(target, permission, PermissionResponse.REJECT)
            recordApproval(member, description, DECISION_REJECTED_READ_ONLY, risk, "SYSTEM", report)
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
                riskClass = risk,
                createdAtMillis = clock(),
                timeoutMillis = approvalTimeoutMillis,
            )
        val decision = withTimeoutOrNull(approvalTimeoutMillis) { approvals.awaitDecision(item) }
        when (decision) {
            RoomApprovalDecision.ApproveOnce -> {
                respond(target, permission, PermissionResponse.ONCE)
                recordApproval(member, description, DECISION_APPROVED_ONCE, risk, "USER", report)
            }
            RoomApprovalDecision.AnsweredElsewhere ->
                recordApproval(member, description, DECISION_ANSWERED_ELSEWHERE, risk, "SYSTEM", report)
            else -> {
                // Reject, an answer that makes no sense for a permission, or timeout:
                // silence never approves.
                respond(target, permission, PermissionResponse.REJECT)
                recordApproval(
                    member,
                    description,
                    if (decision == null) DECISION_TIMEOUT_REJECTED else DECISION_REJECTED,
                    risk,
                    if (decision == null) "SYSTEM" else "USER",
                    report,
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
        // Question text and every option are scrubbed before the card (5f);
        // the broker enforces it again, this pass keeps the count for audit.
        val descriptionReport =
            SecretRedaction.redactWithReport(prompt?.question ?: "Question from @${member.mentionSlug}")
        val optionReports =
            prompt?.options?.map { SecretRedaction.redactWithReport(it.label) }.orEmpty()
        val description = descriptionReport.text
        val report = mergeReports(listOf(descriptionReport) + optionReports)
        val item =
            PendingRoomApproval(
                id = question.id,
                roomId = roomId,
                memberId = member.id,
                memberSlug = member.mentionSlug,
                memberName = member.displayName,
                kind = PendingRoomApproval.Kind.QUESTION,
                description = description,
                options = optionReports.map { it.text },
                createdAtMillis = clock(),
                timeoutMillis = approvalTimeoutMillis,
            )
        val decision = withTimeoutOrNull(approvalTimeoutMillis) { approvals.awaitDecision(item) }
        when (decision) {
            is RoomApprovalDecision.Answer -> {
                runCatching {
                    target.answerQuestion(question.id, listOf(listOf(decision.option)), question.directory)
                }
                recordApproval(member, description, DECISION_ANSWERED, null, "USER", report, "question")
            }
            RoomApprovalDecision.AnsweredElsewhere ->
                recordApproval(member, description, DECISION_ANSWERED_ELSEWHERE, null, "SYSTEM", report, "question")
            else -> {
                runCatching { target.rejectQuestion(question.id, question.directory) }
                recordApproval(
                    member,
                    description,
                    if (decision == null) DECISION_TIMEOUT_REJECTED else DECISION_REJECTED,
                    null,
                    if (decision == null) "SYSTEM" else "USER",
                    report,
                    "question",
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

    /**
     * Records an approval/question outcome twice over (5f): the approval
     * record (redacted description, readable in the audit sheet) and an
     * append-only audit event carrying the decision and risk class - never
     * the description text itself.
     */
    @Suppress("LongParameterList") // One decided approval, recorded whole.
    private suspend fun recordApproval(
        member: RoomMember,
        description: String,
        decision: String,
        riskClass: ApprovalPolicy.RiskClass?,
        actorKind: String,
        redaction: SecretRedaction.RedactionReport,
        detail: String = "permission",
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
        audit(
            RoomAuditType.APPROVAL_DECIDED,
            member,
            actorKind = actorKind,
            decision = decision,
            riskClass = riskClass?.name,
            redaction = redaction,
            detail = detail,
        )
        if (redaction.hasSecrets) {
            audit(
                RoomAuditType.REDACTION_APPLIED,
                member,
                actorKind = "SYSTEM",
                redaction = redaction,
                detail = "approval-$detail",
            )
        }
    }

    /** Append-only audit event for this room; audit failure never breaks a turn. */
    @Suppress("LongParameterList") // One structured audit event; see RoomAuditStore.
    private suspend fun audit(
        type: RoomAuditType,
        member: RoomMember,
        actorKind: String,
        decision: String? = null,
        riskClass: String? = null,
        redaction: SecretRedaction.RedactionReport? = null,
        detail: String = "",
    ) {
        runCatching {
            repository.audit.append(
                roomId = roomId,
                type = type.name,
                actorKind = actorKind,
                memberId = member.id,
                memberSlug = member.mentionSlug,
                toolId = member.toolId,
                decision = decision,
                riskClass = riskClass,
                redaction = redaction,
                detail = detail,
            )
        }
    }

    private fun mergeReports(reports: List<SecretRedaction.RedactionReport>): SecretRedaction.RedactionReport {
        val merged =
            reports.fold(emptyMap<SecretRedaction.SecretKind, Int>()) { acc, report ->
                report.countsByKind.entries.fold(acc) { inner, (kind, count) ->
                    inner + (kind to (inner[kind] ?: 0) + count)
                }
            }
        return SecretRedaction.RedactionReport("", merged)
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
                return classifiedFailure(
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
                "The local ${member.toolId} process exited during @${member.mentionSlug}'s turn.",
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
            val message = replyErrorMessage(error)
            val failure = if (error.isAbort) unrecordedFailure(message) else classifiedFailure(message)
            return SettledReply(failure, fingerprint)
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
            unrecordedFailure("The member finished without a text reply.")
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
    @Suppress("ComplexCondition") // Every identity field must match before a session resumes.
    private suspend fun resolveSession(
        target: RuntimeTarget,
        member: RoomMember,
    ): Preparation<SessionRef> {
        val existing = repository.latestMemberSession(member.id)
        // Phase 10: resume only a binding proven to belong to this exact
        // identity (member + account profile + tool + runtime + session).
        // A binding from another account, or a pre-Phase-10 binding with no
        // recorded identity, is never resumed under this account — even if
        // the tool would still answer for that session id.
        val resumable =
            existing != null &&
                existing.state == SESSION_ACTIVE &&
                existing.runtimeId == target.id &&
                existing.accountProfileId == member.accountProfileId &&
                existing.toolId == member.toolId &&
                existing.identityFingerprint == RoomFingerprints.session(member.identity, target.id, existing.sessionId)
        if (resumable && existing != null) {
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
                    classifiedFailure(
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
                accountProfileId = member.accountProfileId,
                toolId = member.toolId,
                identityFingerprint =
                    RoomFingerprints.session(member.identity, target.id, created.id),
            ),
        )
        return Preparation.Ready(SessionRef(created.id))
    }

    private data class SessionRef(val id: String)

    private fun localTargetFor(agent: LocalAgent): RuntimeTarget? =
        registry.targets.value.firstOrNull { target ->
            target.agent == agent &&
                target.type == RuntimeType.LOCAL &&
                target.kind == BackendKind.LOCAL
        }

    companion object {
        const val RUN_SENDING = "sending"
        const val RUN_RUNNING = "running"
        const val RUN_COMPLETED = "completed"
        const val RUN_FAILED = "failed"
        const val RUN_INTERRUPTED = "interrupted"

        /** Claimed by one resume tap (compare-and-set); see RoomCoordinator. */
        const val RUN_RESUME_CLAIMED = "resume-claimed"

        /** Owner dismissed the interrupted turn; nothing was re-sent. */
        const val RUN_DISMISSED = "dismissed"

        /** Owner chose a follow-up message instead; this turn itself never re-ran. */
        const val RUN_SUPERSEDED = "superseded"
        const val SESSION_ACTIVE = "active"

        const val DECISION_APPROVED_ONCE = "approved-once"
        const val DECISION_REJECTED = "rejected"
        const val DECISION_TIMEOUT_REJECTED = "timeout-rejected"
        const val DECISION_REJECTED_READ_ONLY = "rejected-read-only"
        const val DECISION_ANSWERED = "answered"
        const val DECISION_ANSWERED_ELSEWHERE = "answered-elsewhere"

        private const val READ_ONLY_AGENT = "plan"
        private const val WRITE_AGENT = "build"
        private const val DEFAULT_POLL_INTERVAL_MS = 2_000L
        private const val HANDLER_GRACE_MS = 2_000L
        private const val EVENT_DRAIN_POLL_MS = 25L
    }
}
