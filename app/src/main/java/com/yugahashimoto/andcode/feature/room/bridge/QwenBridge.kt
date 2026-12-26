package com.yugahashimoto.andcode.feature.room.bridge

import com.yugahashimoto.andcode.core.security.SecretRedaction
import com.yugahashimoto.andcode.feature.room.ExternalBoundary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSource
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/*
 * Pure-HTTP client for one free Qwen chat account, following the v2
 * web recipe working MIT-licensed projects use (AnonymoDGH/Qwen-Reverse
 * and encryptarun/qwen-api, both MIT; reimplemented here, no code
 * copied): create a chat, then stream the completion with the
 * version-2.1 payload. The owner signs in himself once in a WebView;
 * only the captured access token and cookies reach this layer.
 *
 * Honest limit: Alibaba's baxia WAF now gates chat.qwen.ai behind a
 * per-request signed `bx-ua` header and fresh WAF cookies, which a
 * plain HTTP client cannot mint. When the WAF refuses, this bridge
 * fails explicitly: HUMAN_CHALLENGE only when a WAF header or a
 * structured provider code confirms it, UNKNOWN when the refusal is
 * ambiguous (bare HTML/empty 200), so a healthy session is never
 * thrown away on a guess. It never fakes a reply or rotates accounts.
 *
 * Same boundary contract as DeepSeekBridge (see ChatBridge): the
 * prompt is secret-redacted before sending, the reply is sanitized
 * before returning, failure messages are scrubbed, and malformed
 * input is a classified failure, never a thrown exception.
 *
 * Shared bridge plumbing for both free-chat bridges (failure
 * classification, secret scrubbing, SSE reading, JSON field access),
 * defined once here so DeepSeekBridge.kt stays within the project's
 * per-file function budget. Same package; extract to its own file if
 * a third bridge lands.
 */

// Hard caps for every bridge exchange (blocker: unbounded bodies, SSE,
// and proof-of-work are a denial-of-service against the owner's phone).
internal const val MAX_BRIDGE_BODY_BYTES = 256 * 1024
internal const val MAX_BRIDGE_SSE_CHARS = 4_000_000
internal const val MAX_BRIDGE_SSE_LINE_BYTES = 1024 * 1024
internal const val MAX_BRIDGE_REPLY_CHARS = 200_000
internal const val MAX_BRIDGE_PROMPT_CHARS = 200_000
internal const val MAX_BRIDGE_TOKEN_CHARS = 8_192
internal const val MAX_BRIDGE_COOKIE_CHARS = 16_384
internal const val BRIDGE_CALL_TIMEOUT_MILLIS = 10 * 60 * 1000L
internal const val BRIDGE_OVERALL_TIMEOUT_MILLIS = 12 * 60 * 1000L
private const val BRIDGE_READ_TIMEOUT_MILLIS = 5 * 60 * 1000
private const val BRIDGE_CONNECT_TIMEOUT_MILLIS = 30 * 1000
private const val BRIDGE_WRITE_TIMEOUT_MILLIS = 30 * 1000
private const val MIN_LITERAL_SECRET_CHARS = 4
private const val BRIDGE_SNIPPET_CHARS = 300

/** A bridge size/time cap was exceeded; classified UNKNOWN, nothing imported. */
internal class BridgeLimitExceeded(message: String) : Exception(message)

/**
 * A structured upstream stream error: [code] is the provider's own code
 * field (the only part classification may look at), [message] is display
 * text that is scrubbed and truncated before it is shown.
 */
internal data class BridgeStreamError(
    val code: String?,
    val message: String,
)

/** One send's cancellation context, overall deadline, and per-call timeout. */
internal data class BridgeExecution(
    val context: CoroutineContext,
    val deadlineMillis: Long,
    val callTimeoutMillis: Long,
)

internal fun defaultBridgeHttpClient(): OkHttpClient =
    OkHttpClient.Builder()
        .connectTimeout(BRIDGE_CONNECT_TIMEOUT_MILLIS.toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(BRIDGE_READ_TIMEOUT_MILLIS.toLong(), TimeUnit.MILLISECONDS)
        .writeTimeout(BRIDGE_WRITE_TIMEOUT_MILLIS.toLong(), TimeUnit.MILLISECONDS)
        .callTimeout(BRIDGE_CALL_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        // Redirects are never followed: OkHttp would resend the manually
        // set Cookie/Authorization headers to the redirect target, even
        // on another host. A 3xx is a classified failure instead.
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

/**
 * Derives the client a bridge actually uses from the injected one,
 * enforcing no-redirects and timeout ceilings no matter what the caller
 * configured. Shorter injected timeouts are respected.
 */
internal fun bridgeHttpClient(client: OkHttpClient): OkHttpClient {
    val builder =
        client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
    if (client.callTimeoutMillis == 0 || client.callTimeoutMillis > BRIDGE_CALL_TIMEOUT_MILLIS) {
        builder.callTimeout(BRIDGE_CALL_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
    }
    if (client.readTimeoutMillis == 0 || client.readTimeoutMillis > BRIDGE_READ_TIMEOUT_MILLIS) {
        builder.readTimeout(BRIDGE_READ_TIMEOUT_MILLIS.toLong(), TimeUnit.MILLISECONDS)
    }
    if (client.connectTimeoutMillis == 0 || client.connectTimeoutMillis > BRIDGE_CONNECT_TIMEOUT_MILLIS) {
        builder.connectTimeout(BRIDGE_CONNECT_TIMEOUT_MILLIS.toLong(), TimeUnit.MILLISECONDS)
    }
    if (client.writeTimeoutMillis == 0 || client.writeTimeoutMillis > BRIDGE_WRITE_TIMEOUT_MILLIS) {
        builder.writeTimeout(BRIDGE_WRITE_TIMEOUT_MILLIS.toLong(), TimeUnit.MILLISECONDS)
    }
    return builder.build()
}

/**
 * The pinned provider origin, or null when [baseUrl] is anything else.
 * Credentials are only ever sent to `https://<provider host>` on port
 * 443 with no userinfo, query, fragment, or path prefix. The single
 * exception is [allowLoopbackHttpForTests], reachable only through the
 * bridges' internal test constructors, and even then only loopback
 * http is allowed, so a misused seam cannot exfiltrate to a real host.
 */
@Suppress("ReturnCount") // Strict parse: each bad shape is rejected on its own.
internal fun validatedBridgeBaseUrl(
    baseUrl: String,
    provider: BridgeProvider,
    allowLoopbackHttpForTests: Boolean,
): HttpUrl? {
    val url = baseUrl.trim().toHttpUrlOrNull() ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
    if (url.query != null || url.fragment != null) return null
    if (url.encodedPath != "/" && url.encodedPath.isNotEmpty()) return null
    val loopback = url.host == "127.0.0.1" || url.host == "localhost" || url.host == "::1"
    return when {
        url.scheme == "https" && url.host == provider.host && url.port == 443 -> url
        allowLoopbackHttpForTests && url.scheme == "http" && loopback -> url
        else -> null
    }
}

/**
 * Every literal form of the session's secrets: the token as stored and
 * as trimmed for sending, the whole cookie header, each `name=value`
 * pair, and each individual cookie value (quoted or not). Values
 * shorter than [MIN_LITERAL_SECRET_CHARS] are not distinctive enough to
 * scrub literally without mangling ordinary text.
 */
private fun bridgeKnownSecrets(session: BridgeSession): List<String> {
    val secrets = mutableListOf<String>()
    session.token?.let { token ->
        secrets += token
        secrets += token.trim()
    }
    session.cookies?.let { cookies ->
        secrets += cookies
        val pairs =
            cookies.split(';')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        secrets += pairs
        val values =
            pairs.map { it.substringAfter('=', "").trim() }
                .filter { it.isNotEmpty() }
        secrets += values
        secrets += values.map { it.trim('"') }
    }
    return secrets
        .filter { it.length >= MIN_LITERAL_SECRET_CHARS }
        .distinct()
        .sortedByDescending { it.length }
}

/**
 * Removes secrets from a message before it is shown or sent: first the
 * session's own token/cookie values literally, then any
 * credential-shaped text via [SecretRedaction.redact] (which also
 * catches the percent-encoded form of the session secrets).
 */
internal fun scrubBridgeMessage(
    message: String,
    session: BridgeSession,
): String {
    val secrets = bridgeKnownSecrets(session)
    var scrubbed = message
    for (secret in secrets) {
        scrubbed = scrubbed.replace(secret, "[redacted]")
    }
    return SecretRedaction.redact(scrubbed, knownSecrets = secrets)
}

/**
 * A bounded display snippet that is scrubbed before truncation (so a
 * secret crossing the cut cannot leak its first half) and again after.
 */
internal fun scrubbedBridgeSnippet(
    body: String,
    session: BridgeSession,
): String {
    val scrubbed = scrubBridgeMessage(body.trim(), session)
    val snippet =
        if (scrubbed.length <= BRIDGE_SNIPPET_CHARS) {
            scrubbed
        } else {
            scrubbed.take(BRIDGE_SNIPPET_CHARS) + "…"
        }
    return scrubBridgeMessage(snippet, session)
}

// Structured provider codes, matched exactly after normalization
// (lowercase, alphanumerics only). Free text is never scanned: a reply
// or stream detail containing "log in", "captcha", or "banned" must not
// reclassify a healthy session.
private val CHALLENGE_CODES =
    setOf(
        "challengerequired",
        "captcha",
        "captcharequired",
        "hcaptcha",
        "turnstile",
        "humanverification",
        "wafchallenge",
        "bxua",
    )
private val SESSION_CODES =
    setOf(
        "unauthorized",
        "tokenexpired",
        "invalidtoken",
        "sessionexpired",
        "loginrequired",
        "notloggedin",
        "invalidsession",
        "authenticationrequired",
    )
private val RATE_CODES =
    setOf(
        "ratelimited",
        "ratelimit",
        "toomanyrequests",
        "requesttoofrequent",
        "toofrequent",
    )
private val BLOCKED_CODES =
    setOf(
        "banned",
        "accountbanned",
        "accountblocked",
        "suspended",
        "accountsuspended",
        "blocked",
        "userbanned",
    )

/**
 * Classifies an upstream failure from the HTTP status and the
 * provider's structured code together, never from body keywords.
 * A bare 401/429 keeps its unambiguous HTTP meaning; a bare 403, a
 * bare 202, an HTML/empty 200, and any status/code disagreement are
 * ambiguous and stay UNKNOWN. An explicit WAF action header is a
 * provider signal and wins over a generic status. Redirects are
 * refused outright and stay UNKNOWN.
 */
internal fun classifyBridgeFailure(
    httpStatus: Int,
    providerCode: String? = null,
    wafAction: String? = null,
): BridgeFailureKind {
    if (httpStatus in 300..399) return BridgeFailureKind.UNKNOWN
    val waf = wafAction?.lowercase().orEmpty()
    when {
        "challenge" in waf || "captcha" in waf -> return BridgeFailureKind.HUMAN_CHALLENGE
        waf == "block" -> return BridgeFailureKind.BLOCKED
    }
    val code = providerCode?.lowercase()?.filter { it.isLetterOrDigit() }
    val codeKind =
        when (code) {
            in CHALLENGE_CODES -> BridgeFailureKind.HUMAN_CHALLENGE
            in SESSION_CODES -> BridgeFailureKind.SESSION_EXPIRED
            in RATE_CODES -> BridgeFailureKind.RATE_LIMITED
            in BLOCKED_CODES -> BridgeFailureKind.BLOCKED
            else -> null
        }
    val statusKind =
        when {
            httpStatus == 401 -> BridgeFailureKind.SESSION_EXPIRED
            httpStatus == 429 -> BridgeFailureKind.RATE_LIMITED
            httpStatus in 500..599 -> BridgeFailureKind.NETWORK
            else -> null
        }
    val signals = listOfNotNull(codeKind, statusKind).distinct()
    return if (signals.size == 1) signals.single() else BridgeFailureKind.UNKNOWN
}

/**
 * The provider code from a structured error envelope, if one is
 * present and recognized: `code` fields, or a `msg`/`biz_msg` field
 * whose whole value is a known code token (e.g. `CHALLENGE_REQUIRED`).
 * Free-text detail fields are deliberately not consulted.
 */
private fun extractBridgeProviderCode(body: String): String? {
    val root = parseBridgeJsonObject(body) ?: return null
    val data = root["data"] as? JsonObject
    val error = root["error"] as? JsonObject
    val known = CHALLENGE_CODES + SESSION_CODES + RATE_CODES + BLOCKED_CODES
    val candidates =
        listOf(
            root.stringField("code"),
            data?.stringField("code"),
            error?.stringField("code"),
            root.stringField("msg"),
            data?.stringField("biz_msg"),
        )
    return candidates.firstOrNull { candidate ->
        candidate != null &&
            candidate.lowercase().filter { it.isLetterOrDigit() } in known
    }
}

internal fun bridgeHttpFailure(
    provider: String,
    httpStatus: Int,
    body: String,
    session: BridgeSession,
    wafAction: String? = null,
): BridgeResult.Failure {
    val detail =
        when {
            httpStatus in 300..399 ->
                "redirect response was not followed; " +
                    "credentials are never forwarded to another host"
            body.isBlank() -> "no error detail returned"
            else -> scrubbedBridgeSnippet(body, session)
        }
    return BridgeResult.Failure(
        kind = classifyBridgeFailure(httpStatus, extractBridgeProviderCode(body), wafAction),
        message = scrubBridgeMessage("$provider bridge failed (HTTP $httpStatus): $detail", session),
        httpStatus = httpStatus,
    )
}

/**
 * A failure described by an exception (network, malformed input, cap
 * exceeded) as a classified [BridgeResult.Failure] instead of a throw.
 * [detail] must already be scrubbed/bounded by the caller; the whole
 * message is scrubbed again here.
 */
internal fun bridgeExceptionFailure(
    provider: String,
    kind: BridgeFailureKind,
    detail: String,
    session: BridgeSession,
): BridgeResult.Failure =
    BridgeResult.Failure(
        kind = kind,
        message = scrubBridgeMessage("$provider bridge $detail", session),
    )

/**
 * Reads a non-stream response body with a hard byte cap. Exceeding it
 * is a [BridgeLimitExceeded], never a silently truncated parse.
 */
internal fun readBridgeBodyCapped(body: ResponseBody?): String {
    if (body == null) return ""
    val source = body.source()
    source.request(MAX_BRIDGE_BODY_BYTES + 1L)
    if (source.buffer.size > MAX_BRIDGE_BODY_BYTES) {
        throw BridgeLimitExceeded("response body exceeded $MAX_BRIDGE_BODY_BYTES bytes")
    }
    return source.readUtf8()
}

/**
 * Runs [call] and [block] (which reads the response body) bounded by
 * the overall deadline and the per-call timeout. Cancelling the
 * coroutine cancels the call itself via [suspendCancellableCoroutine],
 * so a cancelled turn closes the socket instead of waiting out the
 * read timeout; cancellation surfaces as [CancellationException],
 * never as a NETWORK failure. The body read runs on OkHttp's
 * dispatcher thread and is bounded by the size caps, the call
 * timeout, and the same cancellation.
 */
internal suspend fun <T> executeBridgeCall(
    execution: BridgeExecution,
    call: Call,
    block: (Response) -> T,
): T {
    execution.context.ensureActive()
    val remaining = execution.deadlineMillis - System.currentTimeMillis()
    if (remaining <= 0) {
        throw BridgeLimitExceeded("overall bridge deadline exceeded before the request was sent")
    }
    val callTimeout =
        minOf(
            remaining,
            execution.callTimeoutMillis.takeIf { it > 0 } ?: BRIDGE_CALL_TIMEOUT_MILLIS,
            BRIDGE_CALL_TIMEOUT_MILLIS,
        )
    call.timeout().timeout(callTimeout, TimeUnit.MILLISECONDS)
    return suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onResponse(
                    call: Call,
                    response: Response,
                ) {
                    try {
                        val result = response.use(block)
                        if (continuation.isActive) continuation.resume(result)
                    } catch (error: Throwable) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
                }

                override fun onFailure(
                    call: Call,
                    e: IOException,
                ) {
                    // A call cancelled above fails with "Canceled"; the
                    // caller already has its cancellation.
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
            },
        )
    }
}

/**
 * Reads a `text/event-stream` line by line, invoking [onEvent] with each
 * (event, data) pair; returning false stops reading. `[DONE]` also
 * stops. Total size and single-line size are hard-capped
 * ([MAX_BRIDGE_SSE_CHARS] / [MAX_BRIDGE_SSE_LINE_BYTES]); exceeding
 * either is a [BridgeLimitExceeded], never an unbounded accumulation.
 */
@Suppress("NestedBlockDepth") // SSE line grammar in one reader, shared by both bridges
internal fun readBridgeSse(
    source: BufferedSource,
    onEvent: (event: String, data: String) -> Boolean,
) {
    var event = ""
    var totalChars = 0L
    val data = StringBuilder()

    fun flush(): Boolean {
        if (event.isEmpty() && data.isEmpty()) return true
        val payload = data.toString().removePrefix("\n")
        val name = event
        event = ""
        data.setLength(0)
        if (payload.trim() == "[DONE]") return false
        return onEvent(name, payload)
    }

    while (true) {
        // One capped line: search for the newline only within the line
        // cap, so a peer that never sends one cannot grow the buffer.
        val newline = source.indexOf('\n'.code.toByte(), 0, MAX_BRIDGE_SSE_LINE_BYTES + 1L)
        val line =
            when {
                newline >= 0 -> {
                    val text = source.readUtf8(newline)
                    source.skip(1)
                    text.removeSuffix("\r")
                }
                source.buffer.size > MAX_BRIDGE_SSE_LINE_BYTES ->
                    throw BridgeLimitExceeded(
                        "stream line exceeded $MAX_BRIDGE_SSE_LINE_BYTES bytes",
                    )
                source.buffer.size == 0L -> null // Clean EOF.
                else -> source.readUtf8().removeSuffix("\r") // Final partial line.
            } ?: break
        totalChars += line.length + 1L
        if (totalChars > MAX_BRIDGE_SSE_CHARS) {
            throw BridgeLimitExceeded("stream exceeded $MAX_BRIDGE_SSE_CHARS characters")
        }
        when {
            line.isEmpty() -> if (!flush()) return
            // Comment/keep-alive lines (":...") parse to an empty field
            // name below and are ignored by the field dispatch.
            else -> {
                val field = line.substringBefore(':')
                val value = line.substringAfter(':', "").removePrefix(" ")
                when (field) {
                    "event" -> event = value
                    "data" -> data.append('\n').append(value)
                }
            }
        }
    }
    flush()
}

internal fun parseBridgeJsonObject(body: String): JsonObject? =
    runCatching { bridgeJson.parseToJsonElement(body) as? JsonObject }.getOrNull()

internal fun JsonObject.stringField(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.longField(name: String): Long? {
    val primitive = this[name] as? JsonPrimitive ?: return null
    return primitive.longOrNull ?: primitive.contentOrNull?.toLongOrNull()
}

internal fun JsonObject.intField(name: String): Int? {
    val primitive = this[name] as? JsonPrimitive ?: return null
    return primitive.intOrNull ?: primitive.contentOrNull?.toIntOrNull()
}

/**
 * Accumulates the visible reply from Qwen's phase SSE dialect:
 * `choices[0].delta` carries `phase` (`answer` kept, `think` /
 * `thinking_summary` reasoning dropped) plus incremental `content`.
 */
internal class QwenStreamAccumulator {
    private val reply = StringBuilder()

    val replyText: String get() = reply.toString()

    val replyLength: Int get() = reply.length

    /** Returns a structured upstream error, or null when the event was fine. */
    fun onEvent(data: String): BridgeStreamError? {
        val chunk = parseBridgeJsonObject(data) ?: return null
        val error = chunk["error"] as? JsonObject
        if (error != null && error.isNotEmpty()) {
            val code = error.stringField("code")
            val details = error.stringField("details") ?: error.stringField("message")
            val message =
                listOfNotNull(code, details).joinToString(": ")
                    .ifBlank { "upstream stream error" }
            return BridgeStreamError(code = code, message = message)
        }
        val choices = chunk["choices"] as? JsonArray
        val delta = (choices?.firstOrNull() as? JsonObject)?.get("delta") as? JsonObject
        if (delta != null) {
            val phase = delta.stringField("phase")
            val content = delta.stringField("content")
            if (!content.isNullOrEmpty() && (phase == null || phase == "answer")) {
                reply.append(content)
            }
        }
        return null
    }
}

/**
 * One Qwen member's bridge, bound at construction to [expectedMemberId]:
 * a session tagged for another member or provider is refused before
 * anything is sent. [baseUrl] must be the pinned provider origin
 * (see [validatedBridgeBaseUrl]); the internal constructor is the
 * loopback-only test seam.
 */
class QwenBridge(
    private val expectedMemberId: String,
    httpClient: OkHttpClient = defaultBridgeHttpClient(),
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val model: String = DEFAULT_MODEL,
    private val feVersion: String = DEFAULT_FE_VERSION,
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
        bridgeSessionProblem(session, BridgeProvider.QWEN, expectedMemberId)?.let { return it }
        val root =
            validatedBridgeBaseUrl(baseUrl, BridgeProvider.QWEN, allowLoopbackHttpForTests)
                ?: return BridgeResult.Failure(
                    BridgeFailureKind.UNKNOWN,
                    "Qwen bridge base URL is not the pinned https provider origin; nothing was sent",
                )
        if (session.token.isNullOrBlank() && session.cookies.isNullOrBlank()) {
            return BridgeResult.Failure(
                BridgeFailureKind.SESSION_EXPIRED,
                "no Qwen session token or cookies are saved for this member; " +
                    "sign in again in the member setup",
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
            withContext(Dispatchers.IO) { sendBlocking(execution, root, session, safePrompt) }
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
        prompt: String,
    ): BridgeResult {
        val chatId =
            when (val created = createChat(execution, root, session)) {
                is Step.Ok -> created.value
                is Step.Failed -> return created.failure
            }
        return streamCompletion(execution, root, session, chatId, prompt)
    }

    private sealed interface Step<out T> {
        data class Ok<T>(val value: T) : Step<T>

        data class Failed(val failure: BridgeResult.Failure) : Step<Nothing>
    }

    private suspend fun createChat(
        execution: BridgeExecution,
        root: HttpUrl,
        session: BridgeSession,
    ): Step<String> {
        val body =
            buildJsonObject {
                put("chatId", "")
                put("models", buildJsonArray { add(JsonPrimitive(model)) })
                put("project_id", "")
                put("timestamp", System.currentTimeMillis() / 1000)
                put("chat_type", "t2t")
                put("chat_mode", "normal")
            }.toString()
        val request =
            requestBuilder(session, root, "/api/v2/chats/new")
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
                responseBody.trimStart().startsWith("<") ->
                    Step.Failed(unreadableFailure(response.code, session, "chat creation returned HTML instead of JSON"))
                else -> {
                    val rootObject = parseBridgeJsonObject(responseBody)
                    val data = rootObject?.get("data") as? JsonObject
                    val id = data?.stringField("id")
                    if (id.isNullOrBlank() || !CHAT_ID_PATTERN.matches(id)) {
                        Step.Failed(envelopeFailure(responseBody, response.code, session))
                    } else {
                        Step.Ok(id)
                    }
                }
            }
        }
    }

    private fun completionBody(
        chatId: String,
        prompt: String,
    ): String {
        val nowSeconds = System.currentTimeMillis() / 1000
        return buildJsonObject {
            put("stream", true)
            put("version", "2.1")
            put("incremental_output", true)
            put("chatId", chatId)
            put("parentId", "")
            put("chat_id", chatId)
            put("chat_mode", "normal")
            put("model", model)
            put("parent_id", JsonNull)
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("id", JsonNull)
                            put("fid", UUID.randomUUID().toString())
                            put("parentId", JsonNull)
                            put(
                                "childrenIds",
                                buildJsonArray { add(JsonPrimitive(UUID.randomUUID().toString())) },
                            )
                            put("role", "user")
                            put("content", prompt)
                            put("user_action", "chat")
                            put("files", buildJsonArray {})
                            put("timestamp", nowSeconds)
                            put("models", buildJsonArray { add(JsonPrimitive(model)) })
                            put("model", "")
                            put("chat_type", "t2t")
                            put(
                                "feature_config",
                                buildJsonObject {
                                    put("thinking_enabled", false)
                                    put("output_schema", "phase")
                                    put("thinking_format", "summary")
                                },
                            )
                            put(
                                "extra",
                                buildJsonObject {
                                    put("meta", buildJsonObject { put("subChatType", "t2t") })
                                },
                            )
                            put("sub_chat_type", "t2t")
                            put("parent_id", JsonNull)
                        },
                    )
                },
            )
            put("timestamp", nowSeconds)
        }.toString()
    }

    private suspend fun streamCompletion(
        execution: BridgeExecution,
        root: HttpUrl,
        session: BridgeSession,
        chatId: String,
        prompt: String,
    ): BridgeResult {
        val request =
            requestBuilder(session, root, "/api/v2/chat/completions", "chat_id" to chatId)
                .header("Accept", "text/event-stream")
                .post(completionBody(chatId, prompt).toRequestBody(bridgeJsonMediaType))
                .build()
        return executeBridgeCall(execution, client.newCall(request)) { response ->
            val responseBody = response.body
            val wafAction = response.header("x-amzn-waf-action")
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
                        "Qwen completion returned no body",
                        response.code,
                    )
                response.header("Content-Type")?.contains("text/html") == true -> {
                    readBridgeBodyCapped(responseBody)
                    unreadableFailure(response.code, session, "completion returned HTML instead of a stream")
                }
                else -> readCompletionStream(session, response.code, responseBody)
            }
        }
    }

    private fun readCompletionStream(
        session: BridgeSession,
        httpStatus: Int,
        responseBody: ResponseBody,
    ): BridgeResult {
        val accumulator = QwenStreamAccumulator()
        var streamError: BridgeStreamError? = null
        var sawEvent = false
        readBridgeSse(responseBody.source()) { _, data ->
            sawEvent = true
            streamError = accumulator.onEvent(data)
            if (accumulator.replyLength > MAX_BRIDGE_REPLY_CHARS) {
                throw BridgeLimitExceeded("reply exceeded $MAX_BRIDGE_REPLY_CHARS characters")
            }
            streamError == null
        }
        val text = accumulator.replyText.trim()
        return when {
            streamError != null ->
                BridgeResult.Failure(
                    kind = classifyBridgeFailure(httpStatus, streamError!!.code),
                    message =
                        scrubBridgeMessage(
                            "Qwen stream failed: ${scrubbedBridgeSnippet(streamError!!.message, session)}",
                            session,
                        ),
                    httpStatus = httpStatus,
                )
            text.isNotEmpty() ->
                BridgeResult.Reply(
                    ExternalBoundary.sanitizeReply(scrubBridgeMessage(text, session)),
                )
            // A 200 with no SSE at all may be the WAF's silent refusal,
            // but no provider code confirms it: UNKNOWN, not a guessed
            // challenge that would discard a possibly healthy session.
            !sawEvent -> unreadableFailure(httpStatus, session, "completion returned an empty stream")
            else ->
                BridgeResult.Failure(
                    BridgeFailureKind.UNKNOWN,
                    "Qwen returned an empty reply; nothing was imported",
                    httpStatus,
                )
        }
    }

    /**
     * An unreadable/empty success response. Possibly a WAF refusal, but
     * unconfirmed by any provider code or WAF header, so UNKNOWN.
     */
    private fun unreadableFailure(
        httpStatus: Int,
        session: BridgeSession,
        what: String,
    ): BridgeResult.Failure =
        BridgeResult.Failure(
            kind = BridgeFailureKind.UNKNOWN,
            message =
                scrubBridgeMessage(
                    "Qwen $what (HTTP $httpStatus); no provider code confirmed a WAF " +
                        "challenge or an expired session, so this is unclassified — " +
                        "refreshing this member's sign-in in the WebView may help",
                    session,
                ),
            httpStatus = httpStatus,
        )

    /** Failure described by a `{success:false,data:{code,details}}` envelope. */
    private fun envelopeFailure(
        body: String,
        httpStatus: Int,
        session: BridgeSession,
    ): BridgeResult.Failure {
        val rootObject = parseBridgeJsonObject(body)
        val data = rootObject?.get("data") as? JsonObject
        val code = data?.stringField("code")
        val details = data?.stringField("details")
        val detail =
            listOfNotNull(code, details).joinToString(": ")
                .ifBlank { scrubbedBridgeSnippet(body, session) }
                .ifBlank { "chat creation returned no chat id" }
        return BridgeResult.Failure(
            kind = classifyBridgeFailure(httpStatus, code),
            message =
                scrubBridgeMessage(
                    "Qwen bridge failed (HTTP $httpStatus): ${scrubbedBridgeSnippet(detail, session)}",
                    session,
                ),
            httpStatus = httpStatus,
        )
    }

    private fun requestBuilder(
        session: BridgeSession,
        root: HttpUrl,
        path: String,
        query: Pair<String, String>? = null,
    ): Request.Builder {
        val urlBuilder = root.newBuilder()
        path.trim('/').split('/').forEach { urlBuilder.addPathSegment(it) }
        query?.let { urlBuilder.addQueryParameter(it.first, it.second) }
        val builder =
            Request.Builder()
                .url(urlBuilder.build())
                .header("Accept", "*/*")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Origin", "https://chat.qwen.ai")
                .header("Referer", "https://chat.qwen.ai/")
                .header("X-Requested-With", "XMLHttpRequest")
                .header("source", "web")
                .header("version", feVersion)
                .header("x-request-id", UUID.randomUUID().toString())
                .header("timezone", timezoneHeader())
        session.token?.takeIf { it.isNotBlank() }?.let {
            builder.header("Authorization", "Bearer ${it.trim()}")
        }
        session.cookies?.takeIf { it.isNotBlank() }?.let { builder.header("Cookie", it) }
        return builder
    }

    /** Mirrors the web client's `timezone` header, e.g. `Sat Dec 26 2026 04:47:37 GMT+0200`. */
    private fun timezoneHeader(): String = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT'Z", Locale.US).format(Date())

    companion object {
        const val DEFAULT_BASE_URL = "https://chat.qwen.ai"
        const val DEFAULT_MODEL = "qwen3.7-plus"
        const val DEFAULT_FE_VERSION = "0.3.26"
        private const val PROVIDER = "Qwen"
        private val CHAT_ID_PATTERN = Regex("[A-Za-z0-9._-]{1,128}")
    }
}
