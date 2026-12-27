package com.yugahashimoto.andcode.feature.room.bridge

import com.yugahashimoto.andcode.feature.room.ExternalBoundary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import java.io.IOException
import java.util.Base64

/*
 * Reverse bridges to the free consumer chat accounts (DeepSeek here,
 * Qwen in QwenBridge.kt), following the recipe working MIT-licensed
 * projects use against the web backends (chriz-3656/deepseek-tui and
 * AnonymoDGH/Qwen-Reverse / encryptarun/qwen-api, all MIT; this is a
 * reimplementation of the observed wire recipe, no code copied).
 *
 * The owner signs in himself once in a WebView; only the captured
 * session token/cookies reach this layer. No passwords are handled,
 * accounts are never rotated or pooled, and every failure is explicit
 * and classified so the room can ask for a fresh sign-in instead of
 * silently falling back.
 *
 * Boundary contract (enforced inside each bridge, never left to the
 * caller): the outbound prompt is scrubbed of the session's own
 * token/cookie values and credential-shaped text before any request
 * body is built, and the inbound reply is scrubbed the same way and
 * passed through [ExternalBoundary.sanitizeReply] before it is
 * returned as [BridgeResult.Reply]. Failure messages are scrubbed
 * before and after truncation. A bridge is bound to one member and
 * one pinned https provider origin; a session tagged for another
 * member/provider, any other base URL, and any redirect are refused
 * before credentials move. Bodies, streams, replies, prompts, and
 * proof-of-work are hard-capped, every call has a timeout inside an
 * overall deadline, and cancelling the coroutine cancels the call.
 * [ChatBridge.send] therefore never transmits a raw prompt, never
 * returns a raw reply, and reports malformed input or configuration
 * as a classified [BridgeResult.Failure] instead of throwing; only
 * coroutine cancellation propagates.
 */

/** The free-chat providers a bridge session can be tagged for. */
enum class BridgeProvider(
    val providerId: String,
    val displayName: String,
    /** The only host credentials for this provider may ever be sent to. */
    val host: String,
) {
    DEEPSEEK("deepseek", "DeepSeek", "chat.deepseek.com"),
    QWEN("qwen", "Qwen", "chat.qwen.ai"),
}

/**
 * One member's captured web session, tagged with the [memberId] and
 * [provider] it was captured for. [token] is the bearer token the web
 * app keeps (DeepSeek `userToken`, Qwen access token); [cookies] is a
 * raw `Cookie` header value captured from the same sign-in (WAF/session
 * cookies). Either may be null when that provider does not need it.
 * An untagged or mismatched session is refused by every bridge: a
 * session must never be usable for another member or provider by
 * accident at a call site.
 */
data class BridgeSession(
    val memberId: String? = null,
    val provider: BridgeProvider? = null,
    val token: String? = null,
    val cookies: String? = null,
) {
    // Never let a session leak through a log line or audit detail.
    override fun toString(): String =
        "BridgeSession(memberId=$memberId, provider=$provider, " +
            "token=${if (token.isNullOrBlank()) "none" else "present"}, " +
            "cookies=${if (cookies.isNullOrBlank()) "none" else "present"})"
}

/**
 * Why [session] may not be used by the [provider] bridge bound to
 * [expectedMemberId], or null when it may. Covers the tag mismatch
 * and credential size caps; the failure is UNKNOWN because no
 * provider verdict exists and nothing was sent.
 */
internal fun bridgeSessionProblem(
    session: BridgeSession,
    provider: BridgeProvider,
    expectedMemberId: String,
): BridgeResult.Failure? {
    val reason =
        when {
            session.provider == null -> "session is not tagged with a provider"
            session.provider != provider ->
                "session is tagged for ${session.provider.displayName}, not ${provider.displayName}"
            session.memberId.isNullOrBlank() -> "session is not tagged with a member id"
            session.memberId != expectedMemberId -> "session belongs to a different member"
            (session.token?.length ?: 0) > MAX_BRIDGE_TOKEN_CHARS ->
                "session token exceeds $MAX_BRIDGE_TOKEN_CHARS characters"
            (session.cookies?.length ?: 0) > MAX_BRIDGE_COOKIE_CHARS ->
                "session cookies exceed $MAX_BRIDGE_COOKIE_CHARS characters"
            else -> null
        } ?: return null
    return BridgeResult.Failure(
        BridgeFailureKind.UNKNOWN,
        "$reason; nothing was sent",
    )
}

/** Why a bridge turn failed; the room reacts differently to each kind. */
enum class BridgeFailureKind {
    /** Token/cookies missing, rejected, or expired: sign in again. */
    SESSION_EXPIRED,

    /** A captcha/WAF human check stands in the way: finish it in a WebView. */
    HUMAN_CHALLENGE,

    /** The provider is throttling this account/IP: wait, do not retry hot. */
    RATE_LIMITED,

    /** The request never completed (DNS, TLS, timeout, reset). */
    NETWORK,

    /** The provider refuses this account/environment outright. */
    BLOCKED,

    /** Anything else, including an unreadable or empty reply. */
    UNKNOWN,
}

/** Outcome of one bridge turn; [Failure] always carries a loud reason. */
sealed interface BridgeResult {
    data class Reply(val text: String) : BridgeResult

    data class Failure(
        val kind: BridgeFailureKind,
        val message: String,
        val httpStatus: Int? = null,
    ) : BridgeResult
}

/**
 * One free-chat account member reachable over plain HTTP.
 *
 * Implementations own the secret boundary described at the top of
 * this file: redact the prompt outbound, sanitize the reply inbound,
 * scrub failure messages, and classify failures (including malformed
 * input) instead of throwing. Callers may hand over a raw room
 * packet; they must not rely on having redacted it themselves, and
 * they receive an already-sanitized reply. Each implementation is
 * bound to one member id at construction and refuses a session
 * tagged for anyone else.
 */
interface ChatBridge {
    suspend fun send(
        session: BridgeSession,
        prompt: String,
    ): BridgeResult
}

internal val bridgeJson = Json { ignoreUnknownKeys = true }
internal val bridgeJsonMediaType = "application/json; charset=utf-8".toMediaType()

/**
 * DeepSeekHashV1 proof of work: Keccak-f[1600] restricted to rounds
 * 1–23 (the standard 24-round permutation minus round 0), a 136-byte
 * rate, SHA3-style `0x06` padding, and a 32-byte digest. It is not
 * SHA3-256. The answer is the nonce in `[0, difficulty)` whose
 * `salt_expireAt_nonce` hashes to the server-issued challenge digest.
 */
internal object DeepSeekPow {
    private const val RATE = 136
    private const val DIGEST_BYTES = 32

    /**
     * Hard difficulty ceiling. The observed live difficulty is 144,000;
     * anything past this cap is refused instead of burning the owner's
     * phone on a hostile or broken challenge. The bridge also bounds
     * solving time, so the cap is a backstop, not the only limit.
     */
    const val MAX_DIFFICULTY = 2_000_000L
    const val MAX_SALT_CHARS = 256

    // Keccak-f[1600] round constants (iota), standard values.
    private val roundConstants =
        longArrayOf(
            0x0000000000000001,
            0x0000000000008082u.toLong(),
            0x800000000000808Au.toLong(),
            0x8000000080008000u.toLong(),
            0x000000000000808B,
            0x0000000080000001,
            0x8000000080008081u.toLong(),
            0x8000000000008009u.toLong(),
            0x000000000000008A,
            0x0000000000000088,
            0x0000000080008009,
            0x000000008000000A,
            0x000000008000808B,
            0x800000000000008Bu.toLong(),
            0x8000000000008089u.toLong(),
            0x8000000000008003u.toLong(),
            0x8000000000008002u.toLong(),
            0x8000000000000080u.toLong(),
            0x000000000000800A,
            0x800000008000000Au.toLong(),
            0x8000000080008081u.toLong(),
            0x8000000000008080u.toLong(),
            0x0000000080000001,
            0x8000000080008008u.toLong(),
        )

    // Rho rotation offsets indexed [x][y], standard Keccak values.
    private val rotations =
        arrayOf(
            intArrayOf(0, 36, 3, 41, 18),
            intArrayOf(1, 44, 10, 45, 2),
            intArrayOf(62, 6, 43, 15, 61),
            intArrayOf(28, 55, 25, 21, 56),
            intArrayOf(27, 20, 39, 8, 14),
        )

    fun hash(data: ByteArray): ByteArray {
        val state = LongArray(25)
        var offset = 0
        while (data.size - offset >= RATE) {
            absorbBlock(state, data, offset)
            permute(state)
            offset += RATE
        }
        val block = ByteArray(RATE)
        val remaining = data.size - offset
        data.copyInto(block, 0, offset, data.size)
        block[remaining] = 0x06
        block[RATE - 1] = (block[RATE - 1].toInt() or 0x80).toByte()
        absorbBlock(state, block, 0)
        permute(state)
        return squeeze(state)
    }

    fun hashHex(data: ByteArray): String = hash(data).joinToString("") { "%02x".format(it) }

    /**
     * Brute-forces the nonce, or returns null when the challenge is
     * malformed or no nonce in range matches. [shouldContinue] is polled
     * so a cancelled turn stops burning CPU.
     */
    fun solve(
        challengeHex: String,
        salt: String,
        expireAt: Long,
        difficulty: Long,
        shouldContinue: () -> Boolean = { true },
    ): Long? {
        val target = decodeHex(challengeHex)?.takeIf { it.size == DIGEST_BYTES }
        val malformed = target == null || salt.isEmpty() || salt.length > MAX_SALT_CHARS
        val outOfRange = difficulty <= 0 || difficulty > MAX_DIFFICULTY
        if (malformed || outOfRange) return null
        val prefix = "${salt}_${expireAt}_".toByteArray(Charsets.UTF_8)
        // Prefix plus nonce digits always fits one rate block in practice;
        // fall back to the general hash if a future salt grows past it.
        val singleBlock = prefix.size + 20 < RATE
        var nonce = 0L
        while (nonce < difficulty) {
            if (nonce % 8192L == 0L && !shouldContinue()) return null
            val digest =
                if (singleBlock) {
                    val block = ByteArray(RATE)
                    prefix.copyInto(block)
                    val digits = nonce.toString().toByteArray(Charsets.US_ASCII)
                    digits.copyInto(block, prefix.size)
                    block[prefix.size + digits.size] = 0x06
                    block[RATE - 1] = (block[RATE - 1].toInt() or 0x80).toByte()
                    val state = LongArray(25)
                    absorbBlock(state, block, 0)
                    permute(state)
                    squeeze(state)
                } else {
                    hash(prefix + nonce.toString().toByteArray(Charsets.US_ASCII))
                }
            if (digest.contentEquals(target)) return nonce
            nonce++
        }
        return null
    }

    private fun absorbBlock(
        state: LongArray,
        block: ByteArray,
        offset: Int,
    ) {
        for (lane in 0 until RATE / 8) {
            var value = 0L
            for (byteIndex in 7 downTo 0) {
                value = (value shl 8) or (block[offset + lane * 8 + byteIndex].toLong() and 0xFF)
            }
            state[lane] = state[lane] xor value
        }
    }

    private fun squeeze(state: LongArray): ByteArray {
        val out = ByteArray(DIGEST_BYTES)
        for (lane in 0 until DIGEST_BYTES / 8) {
            var value = state[lane]
            for (byteIndex in 0 until 8) {
                out[lane * 8 + byteIndex] = (value and 0xFF).toByte()
                value = value ushr 8
            }
        }
        return out
    }

    private fun permute(state: LongArray) {
        val column = LongArray(5)
        val moved = LongArray(25)
        // DeepSeekHashV1 skips round 0 of Keccak-f[1600].
        for (round in 1..23) {
            // Theta.
            for (x in 0..4) {
                column[x] = state[x] xor state[x + 5] xor state[x + 10] xor
                    state[x + 15] xor state[x + 20]
            }
            for (x in 0..4) {
                val delta = column[(x + 4) % 5] xor column[(x + 1) % 5].rotateLeft(1)
                for (y in 0..4) state[x + 5 * y] = state[x + 5 * y] xor delta
            }
            // Rho + Pi: lane (x, y) moves to (y, 2x + 3y mod 5), rotated.
            for (x in 0..4) {
                for (y in 0..4) {
                    moved[y + 5 * ((2 * x + 3 * y) % 5)] =
                        state[x + 5 * y].rotateLeft(rotations[x][y])
                }
            }
            // Chi.
            for (y in 0..4) {
                for (x in 0..4) {
                    state[x + 5 * y] = moved[x + 5 * y] xor
                        (moved[(x + 1) % 5 + 5 * y].inv() and moved[(x + 2) % 5 + 5 * y])
                }
            }
            // Iota.
            state[0] = state[0] xor roundConstants[round]
        }
    }

    private fun decodeHex(hex: String): ByteArray? {
        val cleaned = hex.trim()
        if (cleaned.isEmpty() || cleaned.length % 2 != 0) return null
        val out = ByteArray(cleaned.length / 2)
        for (i in out.indices) {
            val value = cleaned.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null
            out[i] = value.toByte()
        }
        return out
    }
}

/**
 * Accumulates the visible reply from DeepSeek's SSE patch dialect:
 * events carry `{p, o, v}` patches against `response/fragments/...`,
 * fragments are typed (`THINK` reasoning is dropped, `RESPONSE` kept),
 * and a patch without `p` continues the previous path.
 */
internal class DeepSeekStreamAccumulator {
    private class FragmentState(
        var type: String,
        var sent: Int,
    )

    private val reply = StringBuilder()
    private val fragments = mutableListOf<FragmentState>()
    private var lastPath: String = ""

    val replyText: String get() = reply.toString()

    val replyLength: Int get() = reply.length

    /** Returns a structured upstream error, or null when the event was fine. */
    fun onEvent(
        event: String,
        data: String,
    ): BridgeStreamError? =
        when (event) {
            "close" -> null
            "error" -> {
                val root = parseBridgeJsonObject(data)
                val code = root?.intField("code")
                val msg = root?.stringField("msg")?.takeIf { it.isNotBlank() }
                val message =
                    when {
                        msg != null && code != null && code != 0 -> "code $code: $msg"
                        msg != null -> msg
                        else -> "upstream stream error"
                    }
                // Classification sees only the structured msg/code
                // fields and matches them exactly; free text in the
                // stream can never reclassify the session.
                BridgeStreamError(code = msg ?: code?.toString(), message = message)
            }
            "ready" -> null
            "", "message", "update_session", "title" -> {
                applyPatch(data)
                null
            }
            else -> null
        }

    @Suppress("NestedBlockDepth") // mirrors the wire patch shapes one-to-one
    private fun applyPatch(data: String) {
        val patch = parseBridgeJsonObject(data)
        val value = patch?.get("v")
        if (patch == null || value == null) return
        val path = (patch["p"] as? JsonPrimitive)?.contentOrNull
        if (path == null) {
            val text = (value as? JsonPrimitive)?.contentOrNull
            if (text != null) {
                appendContinuation(text)
            } else {
                val response = (value as? JsonObject)?.get("response") as? JsonObject
                (response?.get("fragments") as? JsonArray)?.let { snapshot(it) }
            }
            return
        }
        lastPath = path
        when {
            path == "response/content" ->
                (value as? JsonPrimitive)?.contentOrNull?.let { reply.append(it) }
            path == "response/fragments" -> {
                val array = value as? JsonArray
                if (array != null && patch.stringField("o") == "APPEND") {
                    array.forEach { element ->
                        (element as? JsonObject)?.let { appendFragment(it) }
                    }
                } else if (array != null) {
                    snapshot(array)
                }
            }
            path.startsWith("response/fragments/") && path.endsWith("/content") ->
                (value as? JsonPrimitive)?.contentOrNull?.let { appendToFragmentPath(path, it) }
            else -> Unit
        }
    }

    private fun appendContinuation(text: String) {
        when {
            lastPath == "response/content" -> reply.append(text)
            lastPath.startsWith("response/fragments/") && lastPath.endsWith("/content") ->
                appendToFragmentPath(lastPath, text)
            else -> Unit
        }
    }

    private fun appendToFragmentPath(
        path: String,
        text: String,
    ) {
        if (text.isEmpty()) return
        if (fragments.isEmpty()) {
            reply.append(text)
            return
        }
        val indexText = path.removePrefix("response/fragments/").substringBefore('/')
        val parsed = indexText.toIntOrNull()
        val index = if (parsed != null && parsed in fragments.indices) parsed else fragments.lastIndex
        val fragment = fragments[index]
        fragment.sent += text.length
        if (fragment.type == "RESPONSE") reply.append(text)
    }

    private fun appendFragment(fragment: JsonObject) {
        val type = fragment.stringField("type").orEmpty()
        val content = fragment.stringField("content").orEmpty()
        fragments += FragmentState(type, content.length)
        if (type == "RESPONSE") reply.append(content)
    }

    private fun snapshot(array: JsonArray) {
        val previous = fragments.toList()
        val next = mutableListOf<FragmentState>()
        array.forEachIndexed { index, element ->
            val fragment = element as? JsonObject ?: return@forEachIndexed
            val type = fragment.stringField("type").orEmpty()
            val content = fragment.stringField("content").orEmpty()
            val old = previous.getOrNull(index)?.takeIf { it.type == type }
            var already = old?.sent ?: 0
            if (already > content.length) already = 0
            if (type == "RESPONSE" && already < content.length) {
                reply.append(content.substring(already))
            }
            next += FragmentState(type, content.length)
        }
        fragments.clear()
        fragments += next
        lastPath = "response/fragments/-1/content"
    }
}

/**
 * Pure-HTTP client for one free DeepSeek chat account: create a chat
 * session, fetch and solve the DeepSeekHashV1 proof-of-work challenge,
 * then stream the completion. [session] carries the `userToken` (and
 * WAF cookies when captured), tagged for the member this bridge is
 * bound to ([expectedMemberId]); an expired WAF cookie surfaces as
 * [BridgeFailureKind.HUMAN_CHALLENGE] only when a WAF header or
 * structured provider code confirms it, otherwise UNKNOWN. One fresh
 * server-side chat per [send]; the room packet is the whole context,
 * exactly like a web member. [baseUrl] must be the pinned provider
 * origin (see [validatedBridgeBaseUrl]); the internal constructor is
 * the loopback-only test seam.
 */
class DeepSeekBridge(
    private val expectedMemberId: String,
    httpClient: OkHttpClient = defaultBridgeHttpClient(),
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val thinkingEnabled: Boolean = false,
    private val searchEnabled: Boolean = false,
    private val overallTimeoutMillis: Long = BRIDGE_OVERALL_TIMEOUT_MILLIS,
) : ChatBridge {
    private val client = bridgeHttpClient(httpClient)
    private var allowLoopbackHttpForTests = false

    init {
        require(expectedMemberId.isNotBlank()) { "expectedMemberId must not be blank" }
    }

    internal constructor(
        expectedMemberId: String,
        httpClient: OkHttpClient = defaultBridgeHttpClient(),
        testBaseUrl: HttpUrl,
        overallTimeoutMillis: Long = BRIDGE_OVERALL_TIMEOUT_MILLIS,
    ) : this(
        expectedMemberId,
        httpClient,
        testBaseUrl.toString(),
        overallTimeoutMillis = overallTimeoutMillis,
    ) {
        allowLoopbackHttpForTests = true
    }

    @Suppress("ReturnCount") // Guard clauses: each refusal has its own reason.
    override suspend fun send(
        session: BridgeSession,
        prompt: String,
    ): BridgeResult {
        bridgeSessionProblem(session, BridgeProvider.DEEPSEEK, expectedMemberId)?.let { return it }
        val root =
            validatedBridgeBaseUrl(baseUrl, BridgeProvider.DEEPSEEK, allowLoopbackHttpForTests)
                ?: return BridgeResult.Failure(
                    BridgeFailureKind.UNKNOWN,
                    "DeepSeek bridge base URL is not the pinned https provider origin; nothing was sent",
                )
        val token = session.token?.trim().orEmpty()
        if (token.isEmpty()) {
            return BridgeResult.Failure(
                BridgeFailureKind.SESSION_EXPIRED,
                "no DeepSeek session token is saved for this member; sign in again in the member setup",
            )
        }
        if (prompt.length > MAX_BRIDGE_PROMPT_CHARS) {
            return BridgeResult.Failure(
                BridgeFailureKind.UNKNOWN,
                "prompt exceeds $MAX_BRIDGE_PROMPT_CHARS characters; nothing was sent",
            )
        }
        val safePrompt = scrubBridgeMessage(prompt, session)
        val execution =
            BridgeExecution(
                context = currentCoroutineContext(),
                deadlineMillis =
                    System.currentTimeMillis() +
                        overallTimeoutMillis.coerceIn(1, BRIDGE_OVERALL_TIMEOUT_MILLIS),
                callTimeoutMillis = client.callTimeoutMillis.toLong(),
            )
        return try {
            withContext(Dispatchers.IO) { sendBlocking(execution, root, session, token, safePrompt) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: BridgeLimitExceeded) {
            bridgeExceptionFailure(
                PROVIDER,
                BridgeFailureKind.UNKNOWN,
                "stopped: ${scrubbedBridgeSnippet(error.message.orEmpty(), session)}",
                session,
            )
        } catch (error: IOException) {
            bridgeExceptionFailure(
                PROVIDER,
                BridgeFailureKind.NETWORK,
                "request could not be completed: " +
                    scrubbedBridgeSnippet(error.message ?: error.javaClass.simpleName, session),
                session,
            )
        } catch (error: IllegalArgumentException) {
            bridgeExceptionFailure(
                PROVIDER,
                BridgeFailureKind.UNKNOWN,
                "received invalid input or configuration: " +
                    scrubbedBridgeSnippet(error.message ?: error.javaClass.simpleName, session),
                session,
            )
        }
    }

    private suspend fun sendBlocking(
        execution: BridgeExecution,
        root: HttpUrl,
        session: BridgeSession,
        token: String,
        prompt: String,
    ): BridgeResult {
        val chatSessionId =
            when (val created = createChatSession(execution, root, session, token)) {
                is Step.Ok -> created.value
                is Step.Failed -> return created.failure
            }
        val challenge =
            when (val fetched = fetchPowChallenge(execution, root, session, token)) {
                is Step.Ok -> fetched.value
                is Step.Failed -> return fetched.failure
            }
        val context = currentCoroutineContext()
        val solveDeadline =
            minOf(execution.deadlineMillis, System.currentTimeMillis() + POW_SOLVE_TIMEOUT_MILLIS)
        val answer =
            withContext(Dispatchers.Default) {
                DeepSeekPow.solve(
                    challengeHex = challenge.challenge,
                    salt = challenge.salt,
                    expireAt = challenge.expireAt,
                    difficulty = challenge.difficulty,
                    shouldContinue = {
                        context.isActive && System.currentTimeMillis() < solveDeadline
                    },
                )
            }
        context.ensureActive()
        if (answer == null) {
            return BridgeResult.Failure(
                BridgeFailureKind.UNKNOWN,
                scrubBridgeMessage(
                    "DeepSeek proof-of-work challenge could not be solved within limits " +
                        "(algorithm ${scrubbedBridgeSnippet(challenge.algorithm, session)}, " +
                        "difficulty ${challenge.difficulty})",
                    session,
                ),
            )
        }
        return streamCompletion(
            execution,
            root,
            session,
            token,
            chatSessionId,
            prompt,
            powResponseHeader(challenge, answer),
        )
    }

    private sealed interface Step<out T> {
        data class Ok<T>(val value: T) : Step<T>

        data class Failed(val failure: BridgeResult.Failure) : Step<Nothing>
    }

    private data class PowChallenge(
        val algorithm: String,
        val challenge: String,
        val salt: String,
        val expireAt: Long,
        val difficulty: Long,
        val signature: String,
        val targetPath: String,
    )

    private suspend fun createChatSession(
        execution: BridgeExecution,
        root: HttpUrl,
        session: BridgeSession,
        token: String,
    ): Step<String> {
        val body = buildJsonObject { put("agent", "chat") }.toString()
        val data =
            when (val result = postEnvelope(execution, root, session, token, "/api/v0/chat_session/create", body)) {
                is Step.Ok -> result.value
                is Step.Failed -> return result
            }
        val id =
            data.stringField("id")
                ?: (data["chat_session"] as? JsonObject)?.stringField("id")
        return if (id.isNullOrBlank() || id.length > MAX_ID_CHARS) {
            Step.Failed(
                BridgeResult.Failure(
                    BridgeFailureKind.UNKNOWN,
                    "DeepSeek session response did not contain a usable id",
                ),
            )
        } else {
            Step.Ok(id)
        }
    }

    @Suppress("CyclomaticComplexMethod") // flat-or-nested challenge fields, each validated in place
    private suspend fun fetchPowChallenge(
        execution: BridgeExecution,
        root: HttpUrl,
        session: BridgeSession,
        token: String,
    ): Step<PowChallenge> {
        val body = buildJsonObject { put("target_path", COMPLETION_PATH) }.toString()
        val data =
            when (val result = postEnvelope(execution, root, session, token, "/api/v0/chat/create_pow_challenge", body)) {
                is Step.Ok -> result.value
                is Step.Failed -> return result
            }
        // The challenge fields arrive either flat or nested under "challenge".
        val nested = data["challenge"] as? JsonObject
        val fields = nested ?: data
        val challenge =
            PowChallenge(
                algorithm = fields.stringField("algorithm") ?: data.stringField("algorithm") ?: "DeepSeekHashV1",
                challenge = fields.stringField("challenge") ?: data.stringField("challenge").orEmpty(),
                salt = fields.stringField("salt") ?: data.stringField("salt").orEmpty(),
                expireAt = fields.longField("expire_at") ?: data.longField("expire_at") ?: 0L,
                difficulty = fields.longField("difficulty") ?: data.longField("difficulty") ?: 0L,
                signature = fields.stringField("signature") ?: data.stringField("signature").orEmpty(),
                targetPath = fields.stringField("target_path") ?: data.stringField("target_path") ?: COMPLETION_PATH,
            )
        return when {
            challenge.algorithm != "DeepSeekHashV1" ->
                Step.Failed(
                    BridgeResult.Failure(
                        BridgeFailureKind.UNKNOWN,
                        scrubBridgeMessage(
                            "DeepSeek asked for unsupported proof-of-work algorithm " +
                                scrubbedBridgeSnippet(challenge.algorithm, session),
                            session,
                        ),
                    ),
                )
            challenge.challenge.isBlank() || challenge.salt.isBlank() ||
                challenge.salt.length > DeepSeekPow.MAX_SALT_CHARS ||
                challenge.signature.length > MAX_SIGNATURE_CHARS ||
                challenge.targetPath != COMPLETION_PATH || challenge.difficulty <= 0 ->
                Step.Failed(
                    BridgeResult.Failure(
                        BridgeFailureKind.UNKNOWN,
                        "DeepSeek proof-of-work challenge was incomplete or out of bounds",
                    ),
                )
            challenge.difficulty > DeepSeekPow.MAX_DIFFICULTY ->
                Step.Failed(
                    BridgeResult.Failure(
                        BridgeFailureKind.UNKNOWN,
                        "DeepSeek proof-of-work difficulty ${challenge.difficulty} exceeds " +
                            "the cap of ${DeepSeekPow.MAX_DIFFICULTY}; refusing to solve it",
                    ),
                )
            else -> Step.Ok(challenge)
        }
    }

    private fun powResponseHeader(
        challenge: PowChallenge,
        answer: Long,
    ): String {
        val payload =
            buildJsonObject {
                put("algorithm", challenge.algorithm)
                put("challenge", challenge.challenge)
                put("salt", challenge.salt)
                put("answer", answer)
                put("signature", challenge.signature)
                put("target_path", challenge.targetPath)
            }.toString()
        return Base64.getEncoder().encodeToString(payload.toByteArray(Charsets.UTF_8))
    }

    private suspend fun streamCompletion(
        execution: BridgeExecution,
        root: HttpUrl,
        session: BridgeSession,
        token: String,
        chatSessionId: String,
        prompt: String,
        powHeader: String,
    ): BridgeResult {
        val body = completionBody(chatSessionId, prompt)
        val request =
            requestBuilder(session, root, token, COMPLETION_PATH)
                .header("x-ds-pow-response", powHeader)
                .header("Accept", "text/event-stream")
                .post(body.toRequestBody(bridgeJsonMediaType))
                .build()
        return executeBridgeCall(execution, client.newCall(request)) { response ->
            val wafAction = response.header("x-amzn-waf-action")
            val responseBody = response.body
            when {
                !response.isSuccessful || wafAction != null ->
                    bridgeHttpFailure(
                        PROVIDER,
                        response.code,
                        readBridgeBodyCapped(responseBody),
                        session,
                        wafAction,
                    )
                responseBody == null ->
                    BridgeResult.Failure(
                        BridgeFailureKind.UNKNOWN,
                        "DeepSeek completion returned no body",
                        response.code,
                    )
                // A JSON body here is an envelope error (e.g.
                // CHALLENGE_REQUIRED with HTTP 200), never a stream.
                response.header("Content-Type")?.contains("application/json") == true -> {
                    val errorBody = readBridgeBodyCapped(responseBody)
                    envelopeFailure(errorBody, response.code, session)
                        ?: bridgeHttpFailure(PROVIDER, response.code, errorBody, session)
                }
                else -> readStreamReply(responseBody, response.code, session)
            }
        }
    }

    private fun completionBody(
        chatSessionId: String,
        prompt: String,
    ): String =
        buildJsonObject {
            put("chat_session_id", chatSessionId)
            put("parent_message_id", JsonNull)
            put("model_type", "default")
            put("prompt", prompt)
            put("ref_file_ids", buildJsonArray {})
            put("thinking_enabled", thinkingEnabled)
            put("search_enabled", searchEnabled)
            put("action", JsonNull)
            put("preempt", false)
        }.toString()

    private fun readStreamReply(
        responseBody: ResponseBody,
        httpStatus: Int,
        session: BridgeSession,
    ): BridgeResult {
        val accumulator = DeepSeekStreamAccumulator()
        var streamError: BridgeStreamError? = null
        readBridgeSse(responseBody.source()) { event, data ->
            streamError = accumulator.onEvent(event, data)
            if (accumulator.replyLength > MAX_BRIDGE_REPLY_CHARS) {
                throw BridgeLimitExceeded("reply exceeded $MAX_BRIDGE_REPLY_CHARS characters")
            }
            streamError == null && event != "close"
        }
        val text = accumulator.replyText.trim()
        return when {
            streamError != null ->
                BridgeResult.Failure(
                    kind = classifyBridgeFailure(httpStatus, streamError!!.code),
                    message =
                        scrubBridgeMessage(
                            "DeepSeek stream failed: ${scrubbedBridgeSnippet(streamError!!.message, session)}",
                            session,
                        ),
                    httpStatus = httpStatus,
                )
            text.isEmpty() ->
                BridgeResult.Failure(
                    BridgeFailureKind.UNKNOWN,
                    "DeepSeek returned an empty reply; nothing was imported",
                    httpStatus,
                )
            else ->
                BridgeResult.Reply(
                    ExternalBoundary.sanitizeReply(scrubBridgeMessage(text, session)),
                )
        }
    }

    /** POSTs JSON and unwraps the `{code,msg,data:{biz_code,biz_data}}` envelope. */
    private suspend fun postEnvelope(
        execution: BridgeExecution,
        root: HttpUrl,
        session: BridgeSession,
        token: String,
        path: String,
        body: String,
    ): Step<JsonObject> {
        val request =
            requestBuilder(session, root, token, path)
                .post(body.toRequestBody(bridgeJsonMediaType))
                .build()
        return executeBridgeCall(execution, client.newCall(request)) { response ->
            val responseBody = readBridgeBodyCapped(response.body)
            val wafAction = response.header("x-amzn-waf-action")
            when {
                !response.isSuccessful || wafAction != null ->
                    Step.Failed(
                        bridgeHttpFailure(PROVIDER, response.code, responseBody, session, wafAction),
                    )
                else -> {
                    val failure = envelopeFailure(responseBody, response.code, session)
                    val data = if (failure == null) unwrapEnvelope(responseBody) else null
                    when {
                        failure != null -> Step.Failed(failure)
                        data == null ->
                            Step.Failed(
                                BridgeResult.Failure(
                                    BridgeFailureKind.UNKNOWN,
                                    scrubBridgeMessage(
                                        "DeepSeek returned an unreadable response: " +
                                            scrubbedBridgeSnippet(responseBody, session),
                                        session,
                                    ),
                                    response.code,
                                ),
                            )
                        else -> Step.Ok(data)
                    }
                }
            }
        }
    }

    /** The failure an envelope body describes, or null when it is a success. */
    private fun envelopeFailure(
        body: String,
        httpStatus: Int,
        session: BridgeSession,
    ): BridgeResult.Failure? {
        val rootObject = parseBridgeJsonObject(body) ?: return null
        val code = rootObject.intField("code") ?: 0
        if (code != 0) {
            val msg = rootObject.stringField("msg")?.takeIf { it.isNotBlank() } ?: body
            return BridgeResult.Failure(
                kind = classifyBridgeFailure(httpStatus, msg),
                message =
                    scrubBridgeMessage(
                        "DeepSeek bridge failed (code $code): ${scrubbedBridgeSnippet(msg, session)}",
                        session,
                    ),
                httpStatus = httpStatus,
            )
        }
        val data = rootObject["data"] as? JsonObject
        val bizCode = data?.intField("biz_code") ?: 0
        if (bizCode != 0) {
            val bizMsg = data?.stringField("biz_msg")?.takeIf { it.isNotBlank() } ?: body
            return BridgeResult.Failure(
                kind = classifyBridgeFailure(httpStatus, bizMsg),
                message =
                    scrubBridgeMessage(
                        "DeepSeek bridge failed (biz_code $bizCode): " +
                            scrubbedBridgeSnippet(bizMsg, session),
                        session,
                    ),
                httpStatus = httpStatus,
            )
        }
        return null
    }

    private fun unwrapEnvelope(body: String): JsonObject? {
        val rootObject = parseBridgeJsonObject(body) ?: return null
        val data = rootObject["data"] as? JsonObject ?: return rootObject
        return (data["biz_data"] as? JsonObject) ?: data
    }

    private fun requestBuilder(
        session: BridgeSession,
        root: HttpUrl,
        token: String,
        path: String,
    ): Request.Builder {
        val urlBuilder = root.newBuilder()
        path.trim('/').split('/').forEach { urlBuilder.addPathSegment(it) }
        val builder =
            Request.Builder()
                .url(urlBuilder.build())
                .header("Authorization", "Bearer $token")
                .header("Accept", "*/*")
                .header("x-client-version", CLIENT_VERSION)
                .header("x-client-platform", "web")
                .header("x-client-bundle-id", "com.deepseek.chat")
                .header("Origin", "https://chat.deepseek.com")
                .header("Referer", "https://chat.deepseek.com/")
        session.cookies?.takeIf { it.isNotBlank() }?.let { builder.header("Cookie", it) }
        return builder
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://chat.deepseek.com"
        private const val PROVIDER = "DeepSeek"
        private const val COMPLETION_PATH = "/api/v0/chat/completion"
        private const val CLIENT_VERSION = "2.8.0"
        private const val POW_SOLVE_TIMEOUT_MILLIS = 30 * 1000L
        private const val MAX_ID_CHARS = 128
        private const val MAX_SIGNATURE_CHARS = 4_096
    }
}
