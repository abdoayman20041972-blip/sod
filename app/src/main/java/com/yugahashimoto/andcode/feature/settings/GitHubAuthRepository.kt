package com.yugahashimoto.andcode.feature.settings

import com.yugahashimoto.andcode.data.connection.SecureSettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.UnknownHostException

/** Attempts before [retryOnUnknownHost] gives up and lets the [UnknownHostException] through. */
private const val DNS_RETRY_ATTEMPTS = 3
private const val DNS_RETRY_DELAY_MS = 800L

/**
 * The OAuth scopes Sōd requests when connecting GitHub.
 *
 * Kept to what the app and its agents actually use:
 * - `read:user`: identify the connected account (`GET /user`).
 * - `read:org`: organization membership visibility for organization repositories.
 * - `repo`: private/public repository access for clone, push, pull requests, and issues.
 * - `workflow`: pushing or modifying GitHub Actions workflow files under `.github/workflows/`.
 *   Kept by the project owner's decision so agents can edit automation files from inside the
 *   app. This is a powerful scope: workflow files define code GitHub runs on its own runners,
 *   so a token holder can make GitHub execute code, potentially with repository secrets.
 *
 * Deliberately not requested: `gist` (creating or managing gists) and `notifications`
 * (reading/marking notifications). No app feature calls those APIs.
 */
internal const val GITHUB_OAUTH_SCOPES = "read:user read:org repo workflow"

/**
 * Which client ID the device flow uses: one the owner entered in Settings
 * (from their own registered Sōd OAuth App) wins over the build-time
 * `GITHUB_CLIENT_ID`. A client ID is a public identifier, not a secret —
 * device flow needs no client secret, and none is ever accepted, stored, or
 * shipped. Blank from both sources means GitHub sign-in is not configured
 * and the UI must say so honestly instead of offering a dead button.
 */
internal fun resolveGitHubClientId(
    userEntered: String?,
    buildConfig: String,
): String = userEntered?.trim()?.takeIf { it.isNotEmpty() } ?: buildConfig.trim()

/**
 * Honest wording for a GitHub OAuth error response. GitHub's own
 * `error_description` is safe to show (it never echoes credentials); the
 * mapped cases name the fix the owner actually has to make.
 */
internal fun gitHubOAuthErrorMessage(
    error: String?,
    description: String?,
    httpCode: Int,
): String =
    when (error) {
        "device_flow_disabled" ->
            "Device flow is not enabled for this OAuth App. Enable it in the app's " +
                "settings on GitHub (Settings → Developer settings → OAuth Apps), then retry."
        "incorrect_client_credentials" ->
            "GitHub rejected the client ID. Check the client ID saved in Settings " +
                "against the OAuth App registered for Sōd."
        "access_denied" -> "GitHub authorization was denied"
        "expired_token" -> "GitHub authorization expired"
        else ->
            description?.takeIf { it.isNotBlank() }
                ?: "GitHub request failed: $httpCode"
    }

/**
 * Retries [block] when it fails with [UnknownHostException] - a transient DNS resolution blip.
 *
 * Confirmed on a real device: connecting GitHub failed with "Unable to resolve host github.com:
 * No address associated with hostname" on the first attempt, then succeeded moments later with no
 * other change - a DNS lookup that failed once but would have worked if retried. Without this, a
 * user had to notice the failure and tap "Connect" again themselves; this absorbs that blip
 * automatically instead. Retrying is only safe for this specific exception: an HTTP error (checked
 * separately via `response.isSuccessful`) or any other failure is a real problem and must not be
 * retried.
 */
internal suspend fun <T> retryOnUnknownHost(
    attempts: Int = DNS_RETRY_ATTEMPTS,
    delayMillis: Long = DNS_RETRY_DELAY_MS,
    block: () -> T,
): T {
    repeat(attempts - 1) {
        try {
            return block()
        } catch (_: UnknownHostException) {
            delay(delayMillis)
        }
    }
    return block()
}

@Serializable
data class GitHubDeviceCode(
    @SerialName("device_code") val deviceCode: String,
    @SerialName("user_code") val userCode: String,
    @SerialName("verification_uri") val verificationUri: String,
    @SerialName("verification_uri_complete") val verificationUriComplete: String? = null,
    @SerialName("interval") val intervalSeconds: Long = 5L,
    @SerialName("expires_in") val expiresInSeconds: Long = 900L,
)

@Serializable
data class GitHubAccount(val login: String, val name: String? = null)

@Serializable
data class GitHubRepo(
    val name: String,
    @SerialName("full_name") val fullName: String,
    @SerialName("clone_url") val cloneUrl: String,
    @SerialName("private") val isPrivate: Boolean = false,
    @SerialName("updated_at") val updatedAt: String? = null,
)

class GitHubAuthRepository(
    private val settings: SecureSettingsRepository,
    private val client: OkHttpClient = OkHttpClient(),
    private val json: Json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        },
    /**
     * Resolved at call time so a client ID the owner just saved in Settings
     * works without restarting the app. See [resolveGitHubClientId].
     */
    private val clientIdProvider: () -> String,
) {
    private val clientId: String get() = clientIdProvider().trim()
    val isConfigured: Boolean get() = clientId.isNotBlank()
    val token: String? get() = settings.githubToken
    val accountLogin: String? get() = settings.githubLogin

    suspend fun requestDeviceCode(): GitHubDeviceCode =
        withContext(Dispatchers.IO) {
            require(isConfigured) { "GitHub client ID is not configured" }
            val body =
                FormBody.Builder().add(
                    "client_id",
                    clientId,
                ).add("scope", GITHUB_OAUTH_SCOPES).build()
            executeJson("https://github.com/login/device/code", body)
        }

    suspend fun pollToken(
        deviceCode: String,
        intervalSeconds: Long,
        expiresInSeconds: Long,
    ): String =
        withContext(Dispatchers.IO) {
            require(isConfigured) { "GitHub client ID is not configured" }
            val body =
                FormBody.Builder()
                    .add("client_id", clientId)
                    .add("device_code", deviceCode)
                    .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                    .build()
            var delaySeconds = intervalSeconds.coerceAtLeast(1L)
            val deadline = System.currentTimeMillis() + expiresInSeconds.coerceAtLeast(1L) * 1000L
            while (System.currentTimeMillis() < deadline) {
                val request =
                    Request.Builder().url(
                        "https://github.com/login/oauth/access_token",
                    ).post(body).header("Accept", "application/json").build()
                val responseBody =
                    retryOnUnknownHost { client.newCall(request).execute() }.use { response ->
                        check(response.isSuccessful) { "GitHub request failed: ${response.code}" }
                        response.body?.string().orEmpty()
                    }
                val responseJson = json.parseToJsonElement(responseBody).jsonObject
                val accessToken = responseJson["access_token"]?.jsonPrimitive?.content
                if (!accessToken.isNullOrBlank()) {
                    return@withContext accessToken
                }
                when (responseJson["error"]?.jsonPrimitive?.content) {
                    null, "authorization_pending" -> Unit
                    "slow_down" -> delaySeconds += 5L
                    else ->
                        error(
                            gitHubOAuthErrorMessage(
                                responseJson["error"]?.jsonPrimitive?.content,
                                responseJson["error_description"]?.jsonPrimitive?.content,
                                200,
                            ),
                        )
                }
                delaySeconds =
                    (responseJson["interval"]?.jsonPrimitive?.content?.toLongOrNull() ?: delaySeconds)
                        .coerceAtLeast(1L)
                delay(delaySeconds * 1000L)
            }
            error("GitHub authorization timed out")
        }

    suspend fun refreshAccount(accessToken: String? = token): GitHubAccount? =
        withContext(Dispatchers.IO) {
            accessToken ?: return@withContext null
            val request =
                Request.Builder()
                    .url("https://api.github.com/user")
                    .header("Authorization", "Bearer $accessToken")
                    .header("Accept", "application/vnd.github+json")
                    .build()
            retryOnUnknownHost { client.newCall(request).execute() }.use { response ->
                if (!response.isSuccessful) return@withContext null
                val account = json.decodeFromString<GitHubAccount>(response.body?.string().orEmpty())
                settings.githubLogin = account.login
                account
            }
        }

    suspend fun listRepos(): List<GitHubRepo> =
        withContext(Dispatchers.IO) {
            val accessToken = token ?: return@withContext emptyList()
            val request =
                Request.Builder()
                    .url("https://api.github.com/user/repos?sort=updated&per_page=100&affiliation=owner,collaborator,organization_member")
                    .header("Authorization", "Bearer $accessToken")
                    .header("Accept", "application/vnd.github+json")
                    .build()
            retryOnUnknownHost { client.newCall(request).execute() }.use { response ->
                if (!response.isSuccessful) return@withContext emptyList()
                json.decodeFromString<List<GitHubRepo>>(response.body?.string().orEmpty())
            }
        }

    /**
     * Connects with a personal access token the owner created on GitHub and
     * pasted here — the path that works with no OAuth App registered at all.
     * The token is verified against `GET /user` first and saved only when
     * GitHub accepts it; an invalid or revoked token changes nothing. For the
     * same access as device flow, a classic token needs the
     * [GITHUB_OAUTH_SCOPES] scopes.
     */
    suspend fun connectWithToken(value: String): GitHubAccount {
        val normalized = value.trim()
        require(normalized.isNotEmpty()) { "Paste a GitHub token first" }
        val account =
            refreshAccount(normalized)
                ?: error(
                    "GitHub did not accept that token. Check it was copied whole, " +
                        "has not expired or been revoked, and try again.",
                )
        saveToken(normalized)
        return account
    }

    fun saveToken(value: String) {
        val normalized = value.trim().takeIf { it.isNotEmpty() }
        if (normalized != settings.githubToken) invalidateStarVerification()
        settings.githubToken = normalized
    }

    fun disconnect() {
        settings.githubToken = null
        settings.githubLogin = null
        invalidateStarVerification()
    }

    private fun invalidateStarVerification() {
        settings.githubStarredCache = null
        settings.githubStarStatusCheckedAt = 0L
    }

    private suspend inline fun <reified T> executeJson(
        url: String,
        body: FormBody,
    ): T {
        val request = Request.Builder().url(url).post(body).header("Accept", "application/json").build()
        retryOnUnknownHost { client.newCall(request).execute() }.use { response ->
            val responseBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val errorJson =
                    runCatching { json.parseToJsonElement(responseBody).jsonObject }.getOrNull()
                error(
                    gitHubOAuthErrorMessage(
                        errorJson?.get("error")?.jsonPrimitive?.content,
                        errorJson?.get("error_description")?.jsonPrimitive?.content,
                        response.code,
                    ),
                )
            }
            return json.decodeFromString<T>(responseBody)
        }
    }
}
