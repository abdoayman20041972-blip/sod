package com.yugahashimoto.andcode.feature.room

import android.content.Context
import com.yugahashimoto.andcode.core.security.SecretRedaction
import com.yugahashimoto.andcode.data.security.EncryptedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/*
 * Phase 11 GLM official free API key member: the one owner-approved API-key
 * exception, an explicit choice separate from the GLM web member. The key
 * is the owner's own free key from Z.ai, entered by hand in the member
 * wizard and captured by the coordinator into the encrypted account
 * vault under the member's own id (glm / API_KEY identity), so members
 * sharing a profile each hold their own key. Keys saved before the
 * vault, keyed by account profile id in [GlmApiKeyStore], remain a
 * read-only fallback so existing members keep working; nothing writes
 * there anymore. The key is never written to code, the room database,
 * audit details, or logs, and every failure message passes through
 * [SecretRedaction] before it can reach the room.
 *
 * The member has NO tools, exactly like a web member: one chat completion
 * in, untrusted member text out. A missing key, an HTTP error, or an
 * unreadable response fails the turn loudly; nothing falls back to the web
 * or manual member silently.
 */

/** Pure request/response shaping for the GLM chat-completions call. */
object GlmApiProtocol {
    /** Z.ai's official OpenAI-compatible endpoint. */
    const val ENDPOINT = "https://api.z.ai/api/paas/v4/chat/completions"

    /** The free-tier GLM model this member asks for by name. */
    const val MODEL = "glm-4.5-flash"

    private val json = Json { ignoreUnknownKeys = true }

    /** Request body: the secret-redacted room packet as the single user turn. */
    fun requestBody(packet: String): String =
        buildJsonObject {
            put("model", MODEL)
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("content", packet)
                        },
                    )
                },
            )
            put("stream", false)
        }.toString()

    /**
     * The assistant text of a chat-completions response, or null when the
     * body is not that shape or the reply is blank. Null is a loud failure
     * for the caller, never an empty reply.
     */
    fun replyText(responseBody: String): String? {
        val root = runCatching { json.parseToJsonElement(responseBody).jsonObject }.getOrNull()
        val choices = root?.get("choices") as? JsonArray
        val first = choices?.firstOrNull() as? JsonObject
        val message = first?.get("message") as? JsonObject
        val content = (message?.get("content") as? JsonPrimitive)?.contentOrNull
        return content?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** The service's own error message when present, else a status summary. */
    fun errorMessage(
        statusCode: Int,
        responseBody: String,
    ): String {
        val root = runCatching { json.parseToJsonElement(responseBody).jsonObject }.getOrNull()
        val error = root?.get("error") as? JsonObject
        val message = (error?.get("message") as? JsonPrimitive)?.contentOrNull
        val detail = message?.takeIf { it.isNotBlank() } ?: "no error detail returned"
        return SecretRedaction.redact("GLM API request failed (HTTP $statusCode): $detail")
    }
}

/** Outcome of one GLM API turn; [Failed] always carries a loud reason. */
sealed interface GlmApiOutcome {
    data class Reply(val text: String) : GlmApiOutcome

    data class Failed(val reason: String) : GlmApiOutcome
}

/**
 * Runs one GLM API turn over OkHttp. [apiKey] is read from encrypted
 * storage by the caller at turn time and held only for this call.
 */
class GlmApiClient(
    private val httpClient: OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.MINUTES)
            .build(),
    private val endpoint: String = GlmApiProtocol.ENDPOINT,
) {
    suspend fun runTurn(
        apiKey: String?,
        packet: String,
    ): GlmApiOutcome {
        if (apiKey.isNullOrBlank()) {
            return GlmApiOutcome.Failed(
                "no GLM API key is saved for this member; add the official free key " +
                    "in the member setup, or use the GLM web/manual member instead",
            )
        }
        val request =
            Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer $apiKey")
                .post(GlmApiProtocol.requestBody(packet).toRequestBody(JSON_MEDIA_TYPE))
                .build()
        return withContext(Dispatchers.IO) {
            runCatching {
                httpClient.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        GlmApiOutcome.Failed(GlmApiProtocol.errorMessage(response.code, body))
                    } else {
                        GlmApiProtocol.replyText(body)
                            ?.let { GlmApiOutcome.Reply(it) }
                            ?: GlmApiOutcome.Failed(
                                "GLM API returned an unreadable or empty reply; nothing was imported",
                            )
                    }
                }
            }.getOrElse { error ->
                GlmApiOutcome.Failed(
                    SecretRedaction.redact(
                        "GLM API request could not be completed: ${error.message ?: error.javaClass.simpleName}",
                    ),
                )
            }
        }
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

/**
 * Legacy GLM free API keys, one per account profile, in the app's
 * encrypted preferences — read-only since the vault wiring: new keys are
 * captured per member into the account vault, and this store only
 * answers for members enrolled before that, so they keep working
 * without re-entering their key. There is deliberately no save door
 * here anymore. Keys are read only at turn time and never logged or
 * audited. Known limit: a legacy key is not wiped when its member is
 * deleted (the vault entry is), and no door removes it yet; it stays
 * readable as the fallback of a future member reusing the same profile
 * that has no vault key of its own.
 */
class GlmApiKeyStore(context: Context) {
    private val preferences = EncryptedPreferences.open(context, PREFS_NAME)

    fun keyFor(profileId: String): String? = preferences.getString(profileId, null)?.takeIf { it.isNotBlank() }

    private companion object {
        const val PREFS_NAME = "sod_glm_api_keys"
    }
}
