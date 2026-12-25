package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.core.acp.AcpElicitationMapper
import com.yugahashimoto.andcode.core.acp.AcpPermissionOption
import com.yugahashimoto.andcode.core.acp.AcpRpcException
import com.yugahashimoto.andcode.core.acp.AcpSessionUpdate
import com.yugahashimoto.andcode.core.acp.AcpStdioClient
import com.yugahashimoto.andcode.core.acp.OfficialAcpMember
import com.yugahashimoto.andcode.core.security.SecretRedaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicReference

/**
 * One ACP adapter process, as the room sees it. [closeStrict] must verify the
 * process is dead and throw when it is not: a signalled-but-alive process
 * still runs under the previous account's HOME, so account switching must
 * never proceed beside it (the Phase 8 P0 rule, applied to ACP members).
 */
interface RoomAcpTransport {
    val input: InputStream
    val output: OutputStream

    fun isAlive(): Boolean

    /** Kills the process and verifies death; throws if it survives. */
    fun closeStrict()
}

/**
 * Launches [member]'s ACP adapter inside PRoot under [accountId]'s isolated
 * HOME, in the room workspace. Implementations fail explicitly when the
 * adapter or the official CLI is absent — never by substituting another
 * tool, another account, or a downloaded-on-the-spot adapter.
 */
fun interface RoomAcpTransportFactory {
    fun launch(
        member: OfficialAcpMember,
        accountId: String,
        workspaceGuestPath: String,
    ): RoomAcpTransport
}

/** A tool permission request raised by an ACP member, for the room card. */
data class RoomAcpPermissionRequest(
    /** Secret-redacted description of the requested action. */
    val description: String,
    /** ACP permission kind of the tool call, e.g. `execute`, `edit`. */
    val kind: String,
    val options: List<AcpPermissionOption>,
)

data class RoomAcpTurnOutcome(
    val sessionId: String,
    /** True when [sessionId] is a fresh session, not the resumed binding. */
    val sessionCreated: Boolean,
    val text: String,
    val inputTokens: Long?,
    val outputTokens: Long?,
    val cancelled: Boolean,
)

/**
 * Strict room permission-option selection: an approval is once, never a
 * standing grant. Only an `allow_once` option may answer an approval and
 * only `reject_once` a rejection; when the adapter offers no once option the
 * request is cancelled (null) instead of silently upgrading to
 * `allow_always`/`reject_always`, which the generic mapper would do.
 */
internal fun strictAcpPermissionOptionId(
    options: List<AcpPermissionOption>,
    approve: Boolean,
): String? {
    val wantedKind = if (approve) "allow_once" else "reject_once"
    return options.firstOrNull { it.kind.equals(wantedKind, ignoreCase = true) }?.optionId
}

/** Parses an ACP `session/request_permission` payload for the room card. */
internal fun parseRoomAcpPermission(params: JsonObject?): RoomAcpPermissionRequest {
    val toolCall = params?.get("toolCall") as? JsonObject
    val title = (toolCall?.get("title") as? JsonPrimitive)?.contentOrNull ?: "Tool permission"
    val kind = (toolCall?.get("kind") as? JsonPrimitive)?.contentOrNull ?: "tool"
    val rawInput = toolCall?.get("rawInput")?.toString()
    val description =
        SecretRedaction.redact(
            buildString {
                append(kind).append('\n').append(title)
                if (!rawInput.isNullOrBlank() && rawInput != "null") append('\n').append(rawInput)
            },
        )
    return RoomAcpPermissionRequest(
        description = description,
        kind = kind,
        options = AcpElicitationMapper.parsePermissionOptions(params),
    )
}

/**
 * Runs one room turn over ACP: initialize, resume-or-create the member's
 * session, prompt with streaming, strict permission cards, then verified
 * process death before returning — on success, failure, timeout, and
 * cancellation alike. One process per turn is deliberate: the session
 * binding (per member and account) carries continuity through
 * `session/resume`, while process death is always confirmed before the next
 * turn may switch accounts. `session/load` is never used: it replays the
 * old transcript as updates, which would contaminate the reply.
 *
 * [decidePermission] is the room's strict approval: it receives the
 * redacted request and answers approve-once or reject; read-only turns and
 * approval timeouts are the caller's decision, expressed as reject.
 */
class RoomAcpTurnRunner(
    private val transportFactory: RoomAcpTransportFactory,
    private val clientVersion: String = "sod-room",
    private val handshakeTimeoutMillis: Long = DEFAULT_HANDSHAKE_TIMEOUT_MS,
) {
    @Suppress("LongParameterList", "LongMethod") // One turn, described whole.
    suspend fun runTurn(
        member: OfficialAcpMember,
        accountId: String,
        workspaceGuestPath: String,
        existingSessionId: String?,
        prompt: String,
        turnTimeoutMillis: Long,
        decidePermission: suspend (RoomAcpPermissionRequest) -> Boolean,
    ): RoomAcpTurnOutcome {
        val transport = transportFactory.launch(member, accountId, workspaceGuestPath)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val text = StringBuilder()
        val sessionIdRef = AtomicReference<String?>(null)
        val clientRef = AtomicReference<AcpStdioClient?>(null)
        val client =
            AcpStdioClient(
                output = transport.output,
                onSessionUpdate = { update ->
                    // Only this session's agent chunks are the reply; thought
                    // chunks and tool updates never cross into the room text.
                    if (update is AcpSessionUpdate.AgentMessageChunk &&
                        (sessionIdRef.get() == null || update.sessionId == sessionIdRef.get())
                    ) {
                        synchronized(text) { text.append(update.text) }
                    }
                },
                onPermissionRequest = { requestId, params ->
                    val active = clientRef.get()
                    if (active == null) {
                        scope.launch { runCatching { respondCancelled(active, requestId) } }
                    } else {
                        scope.launch {
                            val request = parseRoomAcpPermission(params)
                            val approve =
                                try {
                                    decidePermission(request)
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (_: Throwable) {
                                    // A broken approval path rejects; it never approves.
                                    false
                                }
                            runCatching {
                                active.respondPermission(
                                    requestId,
                                    strictAcpPermissionOptionId(request.options, approve),
                                )
                            }
                        }
                    }
                },
                // No elicitation handler: questions get the client's -32601
                // reply rather than an invented answer in the owner's name.
                onElicitationRequest = null,
            )
        clientRef.set(client)
        val readerJob = client.startReader(scope, transport.input)
        var failure: Throwable? = null
        try {
            val outcome =
                withTimeoutOrNull(turnTimeoutMillis) {
                    val initialized =
                        withTimeoutOrNull(handshakeTimeoutMillis) { client.initialize(clientVersion) }
                            ?: throw IllegalStateException(
                                "${member.displayName} did not answer ACP initialize within " +
                                    "${handshakeTimeoutMillis}ms; the adapter may be missing or " +
                                    "not signed in. Nothing was sent.",
                            )
                    check(initialized.protocolVersion >= 1) {
                        "${member.displayName} reported ACP protocol version " +
                            "${initialized.protocolVersion}; nothing was sent."
                    }
                    val (sessionId, created) = openSession(client, member, workspaceGuestPath, existingSessionId)
                    sessionIdRef.set(sessionId)
                    val result = client.prompt(sessionId, prompt)
                    RoomAcpTurnOutcome(
                        sessionId = sessionId,
                        sessionCreated = created,
                        text = synchronized(text) { text.toString() },
                        inputTokens = result.usage?.inputTokens,
                        outputTokens = result.usage?.outputTokens,
                        cancelled = result.stopReason.equals("cancelled", ignoreCase = true),
                    )
                }
            if (outcome == null) {
                // Turn timeout: ask the agent to cancel, then the strict
                // close below verifies death either way.
                sessionIdRef.get()?.let { sessionId ->
                    withContext(NonCancellable) {
                        withTimeoutOrNull(CANCEL_GRACE_MS) { runCatching { client.cancel(sessionId) } }
                    }
                }
                throw IllegalStateException(
                    "${member.displayName} did not finish within ${turnTimeoutMillis}ms; " +
                        "the turn was cancelled and its process stopped.",
                )
            }
            return outcome
        } catch (error: Throwable) {
            failure = error
            if (error is CancellationException) {
                sessionIdRef.get()?.let { sessionId ->
                    withContext(NonCancellable) {
                        withTimeoutOrNull(CANCEL_GRACE_MS) { runCatching { client.cancel(sessionId) } }
                    }
                }
            }
            throw error
        } finally {
            // Verified death before this turn returns, whatever happened: the
            // next turn may belong to another account of the same tool.
            val closeFailure =
                withContext(NonCancellable) {
                    runCatching {
                        client.close()
                        transport.closeStrict()
                    }.exceptionOrNull()
                }
            readerJob.cancel()
            scope.cancel()
            if (closeFailure != null && failure == null) {
                throw IllegalStateException(
                    "The ${member.displayName} process could not be verified dead; " +
                        "refusing to treat the turn as settled or switch accounts beside it.",
                    closeFailure,
                )
            }
        }
    }

    private suspend fun respondCancelled(
        client: AcpStdioClient?,
        requestId: JsonPrimitive,
    ) {
        client?.respondPermission(requestId, null)
    }

    private suspend fun openSession(
        client: AcpStdioClient,
        member: OfficialAcpMember,
        workspaceGuestPath: String,
        existingSessionId: String?,
    ): Pair<String, Boolean> {
        if (!existingSessionId.isNullOrBlank()) {
            try {
                withTimeoutOrNull(handshakeTimeoutMillis) {
                    client.resumeSession(existingSessionId, workspaceGuestPath)
                } ?: throw IllegalStateException(
                    "${member.displayName} did not answer ACP session/resume within " +
                        "${handshakeTimeoutMillis}ms; nothing was sent.",
                )
                return existingSessionId to false
            } catch (rpc: AcpRpcException) {
                // The binding no longer answers (adapter without resume, or a
                // session the tool forgot): open a fresh session for this
                // member/account. The context packet carries continuity and
                // the caller records the new binding generation.
                if (!rpc.isMethodNotFound && rpc.code != ACP_INVALID_PARAMS) throw rpc
            }
        }
        val created =
            withTimeoutOrNull(handshakeTimeoutMillis) { client.newSession(workspaceGuestPath) }
                ?: throw IllegalStateException(
                    "${member.displayName} did not answer ACP session/new within " +
                        "${handshakeTimeoutMillis}ms; nothing was sent.",
                )
        return created.sessionId to true
    }

    private companion object {
        const val DEFAULT_HANDSHAKE_TIMEOUT_MS = 60_000L
        const val CANCEL_GRACE_MS = 2_000L
        const val ACP_INVALID_PARAMS = -32602
    }
}
