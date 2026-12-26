package com.yugahashimoto.andcode.feature.room.bridge

import com.yugahashimoto.andcode.core.security.SecretRedaction
import com.yugahashimoto.andcode.feature.room.ExternalBoundary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import okio.BufferedSource
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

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
 * fails explicitly as HUMAN_CHALLENGE so the owner can refresh the
 * sign-in in a WebView; it never fakes a reply or rotates accounts.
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

internal fun defaultBridgeHttpClient(): OkHttpClient =
    OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.MINUTES)
        .build()

/**
 * Removes secrets from a message before it is shown: first the
 * session's own token/cookies literally, then any credential-shaped
 * text via [SecretRedaction.redact] (which also catches the
 * percent-encoded form of the session secrets).
 */
internal fun scrubBridgeMessage(
    message: String,
    session: BridgeSession,
): String {
    var scrubbed = message
    session.token?.takeIf { it.isNotBlank() }?.let { scrubbed = scrubbed.replace(it, "[redacted]") }
    session.cookies?.takeIf { it.isNotBlank() }?.let { scrubbed = scrubbed.replace(it, "[redacted]") }
    return SecretRedaction.redact(
        scrubbed,
        knownSecrets = listOfNotNull(session.token, session.cookies),
    )
}

internal fun bridgeSnippet(body: String): String {
    val trimmed = body.trim()
    return if (trimmed.length <= 300) trimmed else trimmed.take(300) + "…"
}

/**
 * Classifies an upstream HTTP failure. Keyword checks run before bare
 * status checks because both providers report captcha, expiry, and
 * throttling inside 200/403 envelopes as often as with honest statuses.
 */
internal fun classifyBridgeFailure(
    httpStatus: Int,
    body: String,
    wafAction: String? = null,
): BridgeFailureKind {
    val text = body.lowercase()
    val waf = wafAction?.lowercase().orEmpty()
    return when {
        "challenge" in waf || "captcha" in waf -> BridgeFailureKind.HUMAN_CHALLENGE
        // AWS WAF answers an expired aws-waf-token with 202 + challenge.
        httpStatus == 202 -> BridgeFailureKind.HUMAN_CHALLENGE
        listOf(
            "captcha",
            "hcaptcha",
            "turnstile",
            "challenge_required",
            "human verification",
            "verify you are human",
            "bx-ua",
            "baxia",
            "滑块验证",
            "人机验证",
        ).any { it in text } -> BridgeFailureKind.HUMAN_CHALLENGE
        httpStatus == 401 -> BridgeFailureKind.SESSION_EXPIRED
        listOf(
            "unauthorized",
            "token expired",
            "invalid token",
            "session expired",
            "please log in",
            "login required",
            "not logged in",
            "未登录",
            "登录过期",
        ).any { it in text } -> BridgeFailureKind.SESSION_EXPIRED
        httpStatus == 429 -> BridgeFailureKind.RATE_LIMITED
        listOf(
            "rate limit",
            "too many requests",
            "too frequent",
            "请求过于频繁",
            "访问过于频繁",
        ).any { it in text } -> BridgeFailureKind.RATE_LIMITED
        listOf(
            "banned",
            "suspended",
            "abnormal usage",
            "account blocked",
            "账号异常",
            "已被封禁",
            "环境异常",
        ).any { it in text } -> BridgeFailureKind.BLOCKED
        // An HTML page where JSON/SSE was expected is a WAF interstitial.
        (httpStatus == 403 || httpStatus == 503) && text.trimStart().startsWith("<") ->
            BridgeFailureKind.HUMAN_CHALLENGE
        httpStatus == 403 -> BridgeFailureKind.BLOCKED
        // A bare 5xx is the provider (or its edge) failing to serve the
        // request at all, like a dropped connection: retry later, do
        // not ask for a fresh sign-in. Keyword/WAF cases above win.
        httpStatus in 500..599 -> BridgeFailureKind.NETWORK
        else -> BridgeFailureKind.UNKNOWN
    }
}

internal fun bridgeHttpFailure(
    provider: String,
    httpStatus: Int,
    body: String,
    session: BridgeSession,
    wafAction: String? = null,
): BridgeResult.Failure {
    val detail = bridgeSnippet(body).ifBlank { "no error detail returned" }
    return BridgeResult.Failure(
        kind = classifyBridgeFailure(httpStatus, body, wafAction),
        message = scrubBridgeMessage("$provider bridge failed (HTTP $httpStatus): $detail", session),
        httpStatus = httpStatus,
    )
}

internal fun bridgeNetworkFailure(
    provider: String,
    error: IOException,
    session: BridgeSession,
): BridgeResult.Failure =
    BridgeResult.Failure(
        kind = BridgeFailureKind.NETWORK,
        message =
            scrubBridgeMessage(
                "$provider bridge request could not be completed: ${error.message ?: error.javaClass.simpleName}",
                session,
            ),
    )

/**
 * Malformed input/configuration (bad base URL, illegal header value
 * from a corrupted saved session, ...) as a classified failure
 * instead of an [IllegalArgumentException] escaping [ChatBridge.send].
 * UNKNOWN because no provider verdict exists; the scrubbed detail
 * says what to fix.
 */
internal fun bridgeInvalidInputFailure(
    provider: String,
    error: IllegalArgumentException,
    session: BridgeSession,
): BridgeResult.Failure =
    BridgeResult.Failure(
        kind = BridgeFailureKind.UNKNOWN,
        message =
            scrubBridgeMessage(
                "$provider bridge received invalid input or configuration: " +
                    (error.message ?: error.javaClass.simpleName),
                session,
            ),
    )

/**
 * Reads a `text/event-stream` line by line, invoking [onEvent] with each
 * (event, data) pair; returning false stops reading. `[DONE]` also stops.
 */
@Suppress("NestedBlockDepth") // SSE line grammar in one reader, shared by both bridges
internal fun readBridgeSse(
    source: BufferedSource,
    onEvent: (event: String, data: String) -> Boolean,
) {
    var event = ""
    val data = StringBuilder()

    fun flush(): Boolean {
        if (event.isEmpty() && data.isEmpty()) return true
        val payload = data.toString()
        val name = event
        event = ""
        data.setLength(0)
        if (payload.trim() == "[DONE]") return false
        return onEvent(name, payload)
    }

    while (true) {
        val line = source.readUtf8Line() ?: break
        when {
            line.isEmpty() -> if (!flush()) return
            line.startsWith(":") -> Unit // SSE comment / keep-alive.
            else -> {
                val colon = line.indexOf(':')
                if (colon >= 0) {
                    val field = line.substring(0, colon)
                    var value = line.substring(colon + 1)
                    if (value.startsWith(" ")) value = value.substring(1)
                    when (field) {
                        "event" -> event = value
                        "data" -> {
                            if (data.isNotEmpty()) data.append('\n')
                            data.append(value)
                        }
                    }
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

    /** Returns an upstream error message, or null when the event was fine. */
    fun onEvent(data: String): String? {
        val chunk = parseBridgeJsonObject(data) ?: return null
        val error = chunk["error"] as? JsonObject
        if (error != null && error.isNotEmpty()) {
            val code = error.stringField("code")
            val details = error.stringField("details") ?: error.stringField("message")
            return listOfNotNull(code, details).joinToString(": ")
                .ifBlank { "upstream stream error" }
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

class QwenBridge(
    private val httpClient: OkHttpClient = defaultBridgeHttpClient(),
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val model: String = DEFAULT_MODEL,
    private val feVersion: String = DEFAULT_FE_VERSION,
) : ChatBridge {
    private val root = baseUrl.trimEnd('/')

    override suspend fun send(
        session: BridgeSession,
        prompt: String,
    ): BridgeResult {
        if (session.token.isNullOrBlank() && session.cookies.isNullOrBlank()) {
            return BridgeResult.Failure(
                BridgeFailureKind.SESSION_EXPIRED,
                "no Qwen session token or cookies are saved for this member; " +
                    "sign in again in the member setup",
            )
        }
        val safePrompt =
            SecretRedaction.redact(
                prompt,
                knownSecrets = listOfNotNull(session.token, session.cookies),
            )
        return try {
            withContext(Dispatchers.IO) { sendBlocking(session, safePrompt) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: IOException) {
            bridgeNetworkFailure(PROVIDER, error, session)
        } catch (error: IllegalArgumentException) {
            bridgeInvalidInputFailure(PROVIDER, error, session)
        }
    }

    private fun sendBlocking(
        session: BridgeSession,
        prompt: String,
    ): BridgeResult {
        val chatId =
            when (val created = createChat(session)) {
                is Step.Ok -> created.value
                is Step.Failed -> return created.failure
            }
        return streamCompletion(session, chatId, prompt)
    }

    private sealed interface Step<out T> {
        data class Ok<T>(val value: T) : Step<T>

        data class Failed(val failure: BridgeResult.Failure) : Step<Nothing>
    }

    private fun createChat(session: BridgeSession): Step<String> {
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
            requestBuilder(session, "/api/v2/chats/new")
                .post(body.toRequestBody(bridgeJsonMediaType))
                .build()
        httpClient.newCall(request).execute().use { response ->
            val responseBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                return Step.Failed(bridgeHttpFailure(PROVIDER, response.code, responseBody, session))
            }
            if (responseBody.trimStart().startsWith("<")) {
                return Step.Failed(wafFailure(response.code, session))
            }
            val rootObject = parseBridgeJsonObject(responseBody)
            val data = rootObject?.get("data") as? JsonObject
            val id = data?.stringField("id")
            if (id.isNullOrBlank()) {
                return Step.Failed(envelopeFailure(responseBody, response.code, session))
            }
            return Step.Ok(id)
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

    private fun streamCompletion(
        session: BridgeSession,
        chatId: String,
        prompt: String,
    ): BridgeResult {
        val request =
            requestBuilder(session, "/api/v2/chat/completions?chat_id=$chatId")
                .header("Accept", "text/event-stream")
                .post(completionBody(chatId, prompt).toRequestBody(bridgeJsonMediaType))
                .build()
        return httpClient.newCall(request).execute().use { response ->
            val responseBody = response.body
            when {
                !response.isSuccessful ->
                    bridgeHttpFailure(
                        PROVIDER,
                        response.code,
                        responseBody?.string().orEmpty(),
                        session,
                    )
                responseBody == null ->
                    BridgeResult.Failure(
                        BridgeFailureKind.UNKNOWN,
                        "Qwen completion returned no body",
                        response.code,
                    )
                response.header("Content-Type")?.contains("text/html") == true -> {
                    responseBody.string()
                    wafFailure(response.code, session)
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
        var streamError: String? = null
        var sawEvent = false
        readBridgeSse(responseBody.source()) { _, data ->
            sawEvent = true
            streamError = accumulator.onEvent(data)
            streamError == null
        }
        val text = accumulator.replyText.trim()
        return when {
            streamError != null ->
                BridgeResult.Failure(
                    kind = classifyBridgeFailure(httpStatus, streamError!!),
                    message = scrubBridgeMessage("Qwen stream failed: $streamError", session),
                    httpStatus = httpStatus,
                )
            text.isNotEmpty() -> BridgeResult.Reply(ExternalBoundary.sanitizeReply(text))
            // A 200 with no SSE at all is the WAF's silent refusal
            // (stale SPA version / missing bx-ua), not an empty answer.
            !sawEvent -> wafFailure(httpStatus, session)
            else ->
                BridgeResult.Failure(
                    BridgeFailureKind.UNKNOWN,
                    "Qwen returned an empty reply; nothing was imported",
                    httpStatus,
                )
        }
    }

    private fun wafFailure(
        httpStatus: Int,
        session: BridgeSession,
    ): BridgeResult.Failure =
        BridgeResult.Failure(
            kind = BridgeFailureKind.HUMAN_CHALLENGE,
            message =
                scrubBridgeMessage(
                    "Qwen's WAF refused the plain-HTTP bridge (HTTP $httpStatus); " +
                        "refresh this member's sign-in in the WebView so fresh cookies are captured",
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
                .ifBlank { bridgeSnippet(body) }
                .ifBlank { "chat creation returned no chat id" }
        return BridgeResult.Failure(
            kind = classifyBridgeFailure(httpStatus, detail),
            message = scrubBridgeMessage("Qwen bridge failed (HTTP $httpStatus): $detail", session),
            httpStatus = httpStatus,
        )
    }

    private fun requestBuilder(
        session: BridgeSession,
        path: String,
    ): Request.Builder {
        val builder =
            Request.Builder()
                .url(root + path)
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
    }
}
