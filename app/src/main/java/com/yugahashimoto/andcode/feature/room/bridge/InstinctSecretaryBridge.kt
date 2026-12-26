@file:Suppress("TooManyFunctions") // Config, collector, classifier, and client share one bridge contract.

package com.yugahashimoto.andcode.feature.room.bridge

import com.yugahashimoto.andcode.core.security.SecretRedaction
import com.yugahashimoto.andcode.feature.room.ExternalBoundary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/*
 * Instinct via a Telegram Secretary/Business bridge (Bot API over HTTPS).
 *
 * Design, from the 2026-12-26 linking-methods review: the dedicated Telegram
 * account that is linked to Instinct connects a Sōd-owned bot in Telegram's
 * Secretary/Business settings. This client then sends to the Instinct bot
 * chat *as that account* (`business_connection_id` on sendMessage) and reads
 * the Instinct bot's replies from the same chat via `business_message`
 * updates (getUpdates long polling). No PRoot, no MTProto session, no
 * api_id/hash. One bot token + one business_connection_id per dedicated
 * account, so several Instinct accounts can sit in one room as separate
 * members, each with its own bridge instance.
 *
 * NOT VERIFIED LIVE. No dedicated account was available while writing this.
 * Before relying on it, a half-day spike on a dedicated account must confirm:
 *  1. Secretary mode accepts a chat whose peer is a *bot* (the Instinct bot)
 *     at all: does the connection deliver `business_message` updates for that
 *     chat, and does sendMessage with `business_connection_id` deliver there?
 *     Published Secretary bridges only demonstrate human peers.
 *  2. Whether the 24-hour reply window applies to a bot peer, and what exact
 *     Bot API error description Telegram returns when it has lapsed (the
 *     classifier below matches on keywords until the real text is known).
 *  3. Whether Instinct answers a secretary-sent message the same way it
 *     answers a hand-typed one, and whether its replies arrive as several
 *     messages / edits (the collector handles both).
 *  4. Whether `getBusinessConnection` reports `can_reply` for this setup.
 * If the spike fails, [InstinctTelethonScript] is the proven fallback.
 *
 * Boundaries, same as every external member: the packet is secret-redacted
 * before sending, the reply is sanitized/bounded before the room sees it,
 * and a failure is reported honestly — a reply is never invented. The bot
 * token is a credential: it is never logged, never put in a failure message,
 * and [InstinctSecretaryConfig.toString] never prints it. The caller stores
 * the config in the vault (encrypted, per member) and persists
 * [InstinctSecretaryBridge.lastInboundAtMs] via the change callback so the
 * 24-hour window survives restarts.
 *
 * One consumer rule: getUpdates must be the only update channel for this bot
 * token (no webhook, no second poller), or Telegram answers 409 Conflict.
 * The token should belong to a bot created only for Sōd. The same rule is
 * enforced between members by [InstinctTokenRegistry]: two members sharing
 * one bot token (or one business connection) would race on getUpdates and
 * swallow each other's replies, so the second claim is refused explicitly
 * before anything is sent.
 *
 * Peer identity gate: a non-zero chat id is never enough to send the room
 * packet. Before the first send, the bridge resolves the peer with getChat
 * and requires a private chat whose id matches [InstinctSecretaryConfig.peerChatId]
 * and whose username matches the expected Instinct bot username (Bot API
 * Chat objects carry no `is_bot`; the username match plus Telegram's
 * bot-username suffix rule is the identity check, and replies additionally
 * require `from.is_bot` with `from.id == peerChatId` in the collector).
 * The resolved identity is surfaced for the owner to confirm
 * ([InstinctSecretaryBridge.verifyPeerIdentity] /
 * [InstinctBridgeResult.Failure.peerIdentity] with
 * `needsPeerConfirmation`); no packet is sent until the owner confirms
 * that identity or a previously confirmed identity is supplied at
 * construction and still matches getChat.
 */

/** Why an Instinct bridge exchange failed, in room-actionable terms. */
enum class InstinctBridgeFailure {
    /** Bot token, business connection, or the 24-hour window is no longer valid. */
    SESSION_EXPIRED,

    /** Instinct (or Telegram) is asking a human to prove themselves first. */
    HUMAN_CHALLENGE,

    /** Flood-wait / HTTP 429; retry only after the stated delay. */
    RATE_LIMITED,

    /** The HTTPS call itself failed, or Telegram returned a server error. */
    NETWORK,

    /** The peer or account refuses the conversation (blocked, deactivated, peer invalid). */
    BLOCKED,

    /** Anything else; the message carries the redacted detail. */
    UNKNOWN,
}

/**
 * The resolved Telegram peer identity, as shown to the owner for
 * confirmation before the first send. [username] is without `@`.
 */
data class InstinctPeerIdentity(
    val chatId: Long,
    val username: String,
    val firstName: String?,
    val chatType: String,
) {
    /** Owner-facing one-liner, e.g. `@instinct_telegram_bot (Instinct, chat 777)`. */
    fun display(): String {
        val name = firstName?.takeIf { it.isNotBlank() }
        return if (name == null) "@$username (chat $chatId)" else "@$username ($name, chat $chatId)"
    }
}

/** One bridge exchange: Instinct's actual reply text, or an honest failure. */
sealed interface InstinctBridgeResult {
    data class Reply(val text: String, val messageCount: Int) : InstinctBridgeResult

    data class Failure(
        val kind: InstinctBridgeFailure,
        val message: String,
        /** True when only a manual message from the dedicated account can reopen the window. */
        val needsManualWake: Boolean = false,
        val retryAfterSeconds: Long? = null,
        /** Resolved peer identity awaiting owner confirmation; nothing was sent. */
        val peerIdentity: InstinctPeerIdentity? = null,
        /** True when the owner must confirm [peerIdentity] before any send. */
        val needsPeerConfirmation: Boolean = false,
        /** Chunks already delivered when a multi-chunk send failed partway. */
        val sentChunks: Int? = null,
        /** Total chunks the packet was split into, when [sentChunks] is set. */
        val totalChunks: Int? = null,
    ) : InstinctBridgeResult
}

/**
 * Owner-entered Secretary setup for one dedicated account. Held in the vault,
 * never logged; [toString] redacts the token. [peerChatId] is the numeric
 * chat id of the Instinct bot conversation on that account (for a private
 * chat it equals the Instinct bot's user id).
 */
@Suppress("UseDataClass") // Generated toString/equals would expose the bot token.
class InstinctSecretaryConfig(
    val botToken: String,
    val businessConnectionId: String,
    val peerChatId: Long,
    /**
     * Expected username of the Instinct bot peer, without `@`. getChat must
     * resolve [peerChatId] to exactly this username before any send, so a
     * mistyped chat id cannot deliver the room packet to a stranger.
     */
    val peerUsername: String = DEFAULT_PEER_USERNAME,
) {
    /** Expected peer username normalized for comparison (no `@`, lowercase). */
    val expectedPeerUsername: String get() = peerUsername.trim().removePrefix("@").lowercase()

    /** Why this setup cannot run yet, or null when it can. Guidance, never the token. */
    fun setupError(): String? =
        when {
            !TOKEN_REGEX.matches(botToken.trim()) ->
                "Set the Sōd Secretary bot token (from @BotFather, Secretary Mode enabled) " +
                    "for this Instinct member. Nothing was sent."
            businessConnectionId.isBlank() ->
                "Connect the Sōd bot in the dedicated account's Telegram Secretary/Business " +
                    "settings and save the business connection id on this member. Nothing was sent."
            peerChatId == 0L ->
                "Set the Instinct bot chat id for the dedicated account on this member. Nothing was sent."
            !USERNAME_REGEX.matches(expectedPeerUsername) ->
                "Set the Instinct bot username (e.g. @$DEFAULT_PEER_USERNAME) on this member " +
                    "so the peer identity can be verified before sending. Nothing was sent."
            else -> null
        }

    override fun toString(): String =
        "InstinctSecretaryConfig(botToken=redacted, businessConnectionId=$businessConnectionId, " +
            "peerChatId=$peerChatId, peerUsername=$expectedPeerUsername)"

    companion object {
        const val DEFAULT_PEER_USERNAME = "instinct_telegram_bot"
        private val TOKEN_REGEX = Regex("\\d{5,}:[A-Za-z0-9_-]{20,}")
        private val USERNAME_REGEX = Regex("[a-z0-9_]{5,64}")
    }
}

/**
 * Process-wide claim registry preventing two members from sharing one
 * Secretary bot token or business connection. Two pollers on one token
 * race on getUpdates (409 Conflict, swallowed replies, offset loss), so
 * the second member's claim is refused with an explicit warning before
 * anything is sent. Only SHA-256 fingerprints of tokens are kept, never
 * the tokens themselves. Wiring passes the member id to the bridge;
 * deletion/account-change cleanup releases the claims under both the
 * member id and the profile id ([releaseAll] via [ExternalMemberCleanup])
 * so no claim outlives the member under either identity.
 */
class InstinctTokenRegistry {
    private val tokenOwners = mutableMapOf<String, String>()
    private val connectionOwners = mutableMapOf<String, String>()

    /**
     * Claim [botToken] + [businessConnectionId] for [memberId]. Returns a
     * warning naming the conflicting member when another member already
     * holds either, or null when the claim is this member's (idempotent
     * re-claim by the same member always succeeds).
     */
    @Synchronized
    fun claim(
        memberId: String,
        botToken: String,
        businessConnectionId: String,
    ): String? {
        val fingerprint = fingerprint(botToken)
        val tokenOwner = tokenOwners[fingerprint]
        if (tokenOwner != null && tokenOwner != memberId) {
            return "This Telegram bot token is already used by another Instinct member " +
                "($tokenOwner). Two members cannot share one Secretary bot token: they would " +
                "race on updates and swallow each other's replies. Give each member its own " +
                "Sōd Secretary bot. Nothing was sent."
        }
        val connectionOwner = connectionOwners[businessConnectionId]
        if (connectionOwner != null && connectionOwner != memberId) {
            return "This Telegram business connection is already used by another Instinct " +
                "member ($connectionOwner). Each dedicated account needs its own connection. " +
                "Nothing was sent."
        }
        // Re-claiming with a rotated token/connection drops the old claims.
        tokenOwners.entries.removeIf { it.value == memberId && it.key != fingerprint }
        connectionOwners.entries.removeIf { it.value == memberId && it.key != businessConnectionId }
        tokenOwners[fingerprint] = memberId
        connectionOwners[businessConnectionId] = memberId
        return null
    }

    /** Drop every claim held by [memberId] (member deleted / setup changed). */
    @Synchronized
    fun release(memberId: String) {
        tokenOwners.entries.removeIf { it.value == memberId }
        connectionOwners.entries.removeIf { it.value == memberId }
    }

    /** Drop claims held under any of [ownerIds] (member + profile identity). */
    @Synchronized
    fun releaseAll(ownerIds: Collection<String>) {
        val owners = ownerIds.toSet()
        tokenOwners.entries.removeIf { it.value in owners }
        connectionOwners.entries.removeIf { it.value in owners }
    }

    private fun fingerprint(botToken: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(botToken.trim().toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }

    companion object {
        /** Shared registry for the app process; tests use fresh instances. */
        val shared = InstinctTokenRegistry()
    }
}

/** One `business_message` / `edited_business_message` update, flattened for the collector. */
data class BusinessMessageEvent(
    val messageId: Long,
    val chatId: Long,
    val businessConnectionId: String?,
    val fromId: Long?,
    val fromIsBot: Boolean,
    val senderBusinessBotId: Long?,
    val text: String,
    val edited: Boolean,
    val dateEpochSec: Long,
)

/**
 * Collects Instinct's reply from the peer chat: several messages, edits of
 * already-collected messages, dedupe by message id. Everything else is
 * ignored as reply text — other chats, other business connections, messages
 * the secretary bot itself sent (`sender_business_bot`, which includes our
 * own packet), echoes of the sent packet ids, backlog at or below the sent
 * ids, and hand-typed messages from the account owner. Peer messages still
 * update [lastInboundAtMs], which is what the 24-hour window is measured from.
 */
class InstinctReplyCollector(
    private val peerChatId: Long,
    private val businessConnectionId: String,
    sentMessageIds: Set<Long> = emptySet(),
) {
    private val sentIds = sentMessageIds.toSet()
    private val textsById = linkedMapOf<Long, String>()

    var lastInboundAtMs: Long? = null
        private set

    val messageCount: Int get() = textsById.size

    fun isEmpty(): Boolean = textsById.isEmpty()

    /** Reply text in message order, blank-line separated. */
    fun text(): String = textsById.entries.sortedBy { it.key }.joinToString("\n\n") { it.value }

    /** Record peer activity for the 24-hour window without collecting reply text (backlog drain). */
    fun noteInbound(event: BusinessMessageEvent) {
        if (isPeerMessage(event)) {
            val atMs = event.dateEpochSec * 1_000
            if (atMs > 0 && atMs > (lastInboundAtMs ?: 0)) lastInboundAtMs = atMs
        }
    }

    /** Accept one post-send update. Returns true when reply text was added or changed. */
    fun accept(event: BusinessMessageEvent): Boolean {
        noteInbound(event)
        if (!isReplyCandidate(event)) return false
        textsById[event.messageId] = event.text.trim()
        return true
    }

    /** A peer-bot message with text that belongs to this turn (see [isThisTurn]). */
    private fun isReplyCandidate(event: BusinessMessageEvent): Boolean {
        val isTextReply = event.fromIsBot && event.text.isNotBlank()
        return isPeerMessage(event) && isTextReply && isThisTurn(event)
    }

    /**
     * Already collected (an edit/redelivery of reply text) or newer than every
     * sent chunk; anything older is backlog from before this turn.
     */
    private fun isThisTurn(event: BusinessMessageEvent): Boolean =
        event.messageId in textsById || event.messageId > (sentIds.maxOrNull() ?: 0L)

    /**
     * A message counts as the peer's only when every identity field agrees:
     * this chat, this business connection (exact, never omitted), sent by
     * the peer bot itself (`from.id == peerChatId` in a private chat and
     * `from.is_bot`), not by the secretary bot, and not one of our sent
     * chunks. Anything missing or mismatched is ignored, so another
     * account's updates, the owner's hand-typed messages, or a different
     * bot in the same chat can neither become the reply nor refresh the
     * 24-hour window anchor.
     */
    private fun isPeerMessage(event: BusinessMessageEvent): Boolean =
        event.chatId == peerChatId &&
            event.businessConnectionId == businessConnectionId &&
            event.fromId == peerChatId &&
            event.fromIsBot &&
            event.senderBusinessBotId == null &&
            event.messageId !in sentIds
}

/** Pure failure classification, unit-tested without any network. */
object InstinctBridgeClassifier {
    private val CHALLENGE_PHRASES =
        listOf(
            "captcha",
            "verify you are human",
            "verify that you are human",
            "human verification",
            "complete the verification",
            "prove you are human",
            "are you a robot",
        )

    private val RATE_LIMIT_PHRASES = listOf("too many requests", "flood", "retry after")
    private val INVALID_TOKEN_PHRASES = listOf("unauthorized", "invalid token", "token is invalid")
    private val BUSINESS_GONE_PHRASES = listOf("not found", "invalid", "disconnected", "disabled")
    private val BLOCKED_PHRASES =
        listOf(
            "blocked",
            "deactivated",
            "peer_invalid",
            "chat not found",
            "can't initiate",
            "cannot initiate",
        )
    private val MANUAL_WAKE_PHRASES = listOf("24 hour", "24-hour", "peer_usage", "too long ago")

    /**
     * Classify a Bot API error. Matches on the description text because the
     * exact business-mode error strings are unverified (see file header);
     * unknown shapes stay [InstinctBridgeFailure.UNKNOWN] with the detail kept.
     */
    fun classify(
        httpCode: Int?,
        errorCode: Int?,
        description: String?,
    ): InstinctBridgeFailure {
        val text = description.orEmpty().lowercase()
        val code = errorCode ?: httpCode
        return when {
            isRateLimited(code, text) -> InstinctBridgeFailure.RATE_LIMITED
            hasChallengePhrase(text) -> InstinctBridgeFailure.HUMAN_CHALLENGE
            needsManualWake(description) -> InstinctBridgeFailure.SESSION_EXPIRED
            isInvalidToken(code, text) -> InstinctBridgeFailure.SESSION_EXPIRED
            isBusinessConnectionGone(text) -> InstinctBridgeFailure.SESSION_EXPIRED
            isBlocked(text) -> InstinctBridgeFailure.BLOCKED
            code != null && code >= 500 -> InstinctBridgeFailure.NETWORK
            else -> InstinctBridgeFailure.UNKNOWN
        }
    }

    private fun isRateLimited(
        code: Int?,
        text: String,
    ): Boolean = code == 429 || RATE_LIMIT_PHRASES.any { it in text }

    private fun hasChallengePhrase(text: String): Boolean = CHALLENGE_PHRASES.any { it in text }

    private fun isInvalidToken(
        code: Int?,
        text: String,
    ): Boolean = code == 401 || INVALID_TOKEN_PHRASES.any { it in text }

    private fun isBusinessConnectionGone(text: String): Boolean = "business" in text && BUSINESS_GONE_PHRASES.any { it in text }

    private fun isBlocked(text: String): Boolean = BLOCKED_PHRASES.any { it in text }

    /** True when the error says the 24-hour business reply window has lapsed. */
    fun needsManualWake(description: String?): Boolean {
        val text = description.orEmpty().lowercase()
        return MANUAL_WAKE_PHRASES.any { it in text } || ("window" in text && "expired" in text)
    }

    /**
     * True when a short reply is itself a human-verification demand rather
     * than an answer. Length-capped so a long real answer that merely
     * mentions captchas is still delivered as a reply.
     */
    fun isChallengeText(text: String): Boolean {
        val trimmed = text.trim()
        return trimmed.length in 1..500 && CHALLENGE_PHRASES.any { it in trimmed.lowercase() }
    }
}

/**
 * Secretary/Business bridge client for one dedicated Instinct account.
 *
 * [baseUrl] and [httpClient] are injectable for MockWebServer tests; the
 * read timeout is always raised above the long-poll timeout so a poll is
 * never cut short by the client. [initialLastInboundAtMs] is the vault's
 * persisted 24-hour-window anchor; [onLastInboundChanged] persists updates.
 * Exchanges are serialized on an internal mutex: one Telegram thread per
 * account, so a second send must never interleave with a pending reply.
 */
@Suppress("LongParameterList") // timing knobs stay explicit for tests; grouping hides tuned defaults
class InstinctSecretaryBridge(
    private val config: InstinctSecretaryConfig,
    baseUrl: String = DEFAULT_BASE_URL,
    httpClient: OkHttpClient = OkHttpClient(),
    private val quietWindowMs: Long = DEFAULT_QUIET_WINDOW_MS,
    private val pollTimeoutSec: Int = DEFAULT_POLL_TIMEOUT_SEC,
    private val overallTimeoutMs: Long = DEFAULT_OVERALL_TIMEOUT_MS,
    private val sendSpacingMs: Long = DEFAULT_SEND_SPACING_MS,
    initialLastInboundAtMs: Long? = null,
    private val onLastInboundChanged: (Long) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Member this bridge belongs to, for the duplicate-token claim. Null
     * skips the claim (tests, one-off probes); room wiring must pass it.
     */
    private val memberId: String? = null,
    private val tokenRegistry: InstinctTokenRegistry = InstinctTokenRegistry.shared,
    /**
     * Peer identity the owner already confirmed in a previous session
     * (persisted by wiring). It is still re-checked against getChat before
     * the first send of this instance; a mismatch needs fresh confirmation.
     */
    confirmedPeer: InstinctPeerIdentity? = null,
) {
    private val apiBase = baseUrl.trimEnd('/')
    private val client =
        httpClient.newBuilder()
            .readTimeout(pollTimeoutSec + READ_TIMEOUT_MARGIN_SEC, TimeUnit.SECONDS)
            .build()
    private val mutex = Mutex()
    private var nextOffset: Long? = null
    private var lastSendAtMs: Long = 0

    // Volatile: confirmPeerIdentity is called from the UI thread while the
    // gate runs under the exchange mutex.
    @Volatile
    private var confirmedPeerIdentity: InstinctPeerIdentity? = confirmedPeer

    @Volatile
    private var pendingPeerIdentity: InstinctPeerIdentity? = null

    @Volatile
    private var peerVerifiedThisInstance: Boolean = false

    /** Identity resolved by getChat and awaiting owner confirmation, if any. */
    val peerIdentityAwaitingConfirmation: InstinctPeerIdentity? get() = pendingPeerIdentity

    /** Identity the owner has confirmed for this bridge, if any. */
    val ownerConfirmedPeer: InstinctPeerIdentity? get() = confirmedPeerIdentity

    /** Epoch ms of the last peer message seen in the Instinct chat, if known. */
    var lastInboundAtMs: Long? = initialLastInboundAtMs
        private set

    /** True when the 24-hour window is known to have lapsed and a manual wake is needed. */
    fun needsManualWake(nowMs: Long = clock()): Boolean {
        val last = lastInboundAtMs
        return last != null && nowMs - last > WINDOW_MS
    }

    /**
     * Send [packet] as the dedicated account and await Instinct's reply in
     * the same chat, collecting multiple messages until [quietWindowMs] of
     * silence. A lapsed 24-hour window is reported before anything is sent.
     */
    suspend fun exchange(packet: String): InstinctBridgeResult =
        mutex.withLock {
            try {
                exchangeLocked(packet)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: BridgeApiException) {
                error.toFailure()
            } catch (error: IOException) {
                InstinctBridgeResult.Failure(
                    InstinctBridgeFailure.NETWORK,
                    "Telegram Bot API unreachable (${error.javaClass.simpleName}). Nothing was imported.",
                )
            }
        }

    /**
     * Setup check for the member wizard: bot identity, business connection
     * state (`is_enabled`, `can_reply`), and the resolved peer identity.
     * When the peer is not yet owner-confirmed the result is a Failure with
     * `needsPeerConfirmation` and the identity to display; the wizard shows
     * it and calls [confirmPeerIdentity] on the owner's approval. Reply
     * text is a summary for display, never an Instinct answer.
     */
    suspend fun verifySetup(): InstinctBridgeResult =
        mutex.withLock {
            try {
                verifyLocked()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: BridgeApiException) {
                error.toFailure()
            } catch (error: IOException) {
                InstinctBridgeResult.Failure(
                    InstinctBridgeFailure.NETWORK,
                    "Telegram Bot API unreachable (${error.javaClass.simpleName}).",
                )
            }
        }

    /**
     * Resolve and validate the peer identity via getChat without sending
     * anything, for display to the owner before the first send. When the
     * identity is not yet confirmed the result is a Failure carrying it
     * (`needsPeerConfirmation`, also [peerIdentityAwaitingConfirmation])
     * until [confirmPeerIdentity] is called; an already-confirmed identity
     * returns a summary Reply.
     */
    suspend fun verifyPeerIdentity(): InstinctBridgeResult =
        mutex.withLock {
            try {
                config.setupError()?.let { guidance ->
                    return@withLock InstinctBridgeResult.Failure(
                        InstinctBridgeFailure.SESSION_EXPIRED,
                        guidance,
                    )
                }
                duplicateClaimFailure()?.let { return@withLock it }
                when (val gate = peerGateLocked()) {
                    is PeerGate.Ready ->
                        InstinctBridgeResult.Reply(
                            "Peer verified: ${gate.identity.display()}.",
                            messageCount = 0,
                        )
                    is PeerGate.Blocked -> gate.failure
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: BridgeApiException) {
                error.toFailure()
            } catch (error: IOException) {
                InstinctBridgeResult.Failure(
                    InstinctBridgeFailure.NETWORK,
                    "Telegram Bot API unreachable (${error.javaClass.simpleName}). Nothing was sent.",
                )
            }
        }

    /**
     * Record the owner's confirmation of [identity] (the exact identity
     * shown from [verifyPeerIdentity] or a `needsPeerConfirmation`
     * failure). Returns false when [identity] is not the pending resolved
     * identity, so a stale or edited confirmation cannot unlock sending.
     * Wiring persists the confirmed identity and passes it back as
     * `confirmedPeer` next session.
     */
    @Synchronized
    fun confirmPeerIdentity(identity: InstinctPeerIdentity): Boolean {
        if (pendingPeerIdentity != identity) return false
        confirmedPeerIdentity = identity
        pendingPeerIdentity = null
        peerVerifiedThisInstance = true
        return true
    }

    /** Duplicate-token/connection refusal for this member, or null. */
    private fun duplicateClaimFailure(): InstinctBridgeResult.Failure? {
        val member = memberId ?: return null
        val warning = tokenRegistry.claim(member, config.botToken, config.businessConnectionId)
        return warning?.let {
            InstinctBridgeResult.Failure(InstinctBridgeFailure.SESSION_EXPIRED, it)
        }
    }

    private sealed interface PeerGate {
        data class Ready(val identity: InstinctPeerIdentity) : PeerGate

        data class Blocked(val failure: InstinctBridgeResult.Failure) : PeerGate
    }

    /**
     * Identity gate before any send: getChat must resolve the configured
     * chat id to a private chat with the expected Instinct bot username,
     * and that identity must be owner-confirmed (now or in a previous
     * session, re-checked here). Runs once per bridge instance.
     */
    private suspend fun peerGateLocked(): PeerGate {
        if (peerVerifiedThisInstance) {
            confirmedPeerIdentity?.let { return PeerGate.Ready(it) }
        }
        val identity = fetchPeerIdentity()
        val mismatch = peerMismatch(identity)
        if (mismatch != null) {
            return PeerGate.Blocked(
                InstinctBridgeResult.Failure(
                    InstinctBridgeFailure.BLOCKED,
                    mismatch + " Nothing was sent.",
                    peerIdentity = identity,
                ),
            )
        }
        val confirmed = confirmedPeerIdentity
        return if (confirmed != null && confirmed.chatId == identity.chatId &&
            confirmed.username.equals(identity.username, ignoreCase = true)
        ) {
            confirmedPeerIdentity = identity
            peerVerifiedThisInstance = true
            PeerGate.Ready(identity)
        } else {
            pendingPeerIdentity = identity
            PeerGate.Blocked(
                InstinctBridgeResult.Failure(
                    InstinctBridgeFailure.UNKNOWN,
                    "Confirm the Instinct peer before the first send: ${identity.display()}. " +
                        "The room packet will go to this Telegram bot from the dedicated " +
                        "account. Nothing was sent yet.",
                    peerIdentity = identity,
                    needsPeerConfirmation = true,
                ),
            )
        }
    }

    /** Why [identity] is not the expected Instinct bot peer, or null when it is. */
    private fun peerMismatch(identity: InstinctPeerIdentity): String? =
        when {
            identity.chatId != config.peerChatId ->
                "Telegram resolved chat ${config.peerChatId} to a different chat " +
                    "(${identity.display()}); check the Instinct bot chat id on this member."
            identity.chatType != "private" ->
                "The configured Instinct peer ${identity.display()} is a ${identity.chatType} " +
                    "chat, not a private bot chat."
            !identity.username.equals(config.expectedPeerUsername, ignoreCase = true) ->
                "The configured chat resolves to ${identity.display()}, not the expected " +
                    "Instinct bot @${config.expectedPeerUsername}; check the chat id and " +
                    "username on this member."
            !identity.username.lowercase().endsWith("bot") ->
                "The configured peer ${identity.display()} does not look like a Telegram bot."
            else -> null
        }

    private suspend fun fetchPeerIdentity(): InstinctPeerIdentity {
        val chat =
            apiCall("getChat", buildJsonObject { put("chat_id", config.peerChatId) })
                as? JsonObject ?: JsonObject(emptyMap())
        return InstinctPeerIdentity(
            chatId = chat["id"]?.jsonPrimitive?.longOrNull ?: 0L,
            username = chat["username"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            firstName = chat["first_name"]?.jsonPrimitive?.contentOrNull,
            chatType = chat["type"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
    }

    @Suppress("ReturnCount") // Guard clauses: each refusal has its own reason.
    private suspend fun exchangeLocked(packet: String): InstinctBridgeResult {
        config.setupError()?.let { guidance ->
            return InstinctBridgeResult.Failure(InstinctBridgeFailure.SESSION_EXPIRED, guidance)
        }
        duplicateClaimFailure()?.let { return it }
        when (val gate = peerGateLocked()) {
            is PeerGate.Ready -> Unit
            is PeerGate.Blocked -> return gate.failure
        }
        drainBacklog()?.let { return it }
        if (needsManualWake()) return manualWakeFailure()
        val sentIds = sendPacket(SecretRedaction.redact(packet))
        return awaitReply(sentIds)
    }

    private suspend fun verifyLocked(): InstinctBridgeResult {
        config.setupError()?.let { guidance ->
            return InstinctBridgeResult.Failure(InstinctBridgeFailure.SESSION_EXPIRED, guidance)
        }
        duplicateClaimFailure()?.let { return it }
        val me = apiCall("getMe", buildJsonObject {}) as? JsonObject ?: JsonObject(emptyMap())
        val connection =
            apiCall(
                "getBusinessConnection",
                buildJsonObject { put("business_connection_id", config.businessConnectionId) },
            ) as? JsonObject ?: JsonObject(emptyMap())
        val enabled = connection["is_enabled"]?.jsonPrimitive?.booleanOrNull ?: false
        val canReply = (connection["rights"] as? JsonObject)?.get("can_reply")?.jsonPrimitive?.booleanOrNull
        val username = me["username"]?.jsonPrimitive?.contentOrNull ?: "unknown"
        if (!enabled) {
            return InstinctBridgeResult.Failure(
                InstinctBridgeFailure.SESSION_EXPIRED,
                "The business connection is disabled. Reconnect the Sōd bot in the dedicated " +
                    "account's Telegram Secretary/Business settings.",
            )
        }
        // Identity is part of setup verification: the wizard shows the
        // resolved peer to the owner, who confirms it before any send.
        return when (val gate = peerGateLocked()) {
            is PeerGate.Ready ->
                InstinctBridgeResult.Reply(
                    "Secretary bot @$username connected; business connection enabled" +
                        (canReply?.let { ", can_reply=$it" } ?: "") +
                        ". Peer verified: ${gate.identity.display()}.",
                    messageCount = 0,
                )
            is PeerGate.Blocked -> gate.failure
        }
    }

    /**
     * Confirm and discard queued updates before sending, so a stale reply to
     * an earlier/manual prompt is never mistaken for this turn's answer.
     * Peer messages still refresh the 24-hour anchor. Returns a failure when
     * the connection is reported disabled, else null.
     */
    private suspend fun drainBacklog(): InstinctBridgeResult.Failure? {
        val probe = InstinctReplyCollector(config.peerChatId, config.businessConnectionId)
        var failure: InstinctBridgeResult.Failure? = null
        var batches = 0
        var batchSize = Int.MAX_VALUE
        while (failure == null && batchSize >= UPDATE_BATCH_LIMIT && batches < MAX_DRAIN_BATCHES) {
            val updates = pollUpdates(timeoutSec = 0)
            batchSize = updates.size
            batches++
            for (update in updates) {
                parseBusinessMessage(update)?.let { probe.noteInbound(it) }
                if (isConnectionDisabled(update)) failure = connectionDisabledFailure()
            }
        }
        probe.lastInboundAtMs?.let { noteInbound(it) }
        return failure
    }

    /**
     * Send the packet in ≤[MAX_PROMPT_CHARS] chunks, spaced; returns sent
     * message ids. A failure partway is rethrown with the partial-send
     * counts attached and disclosed in the message: chunks already
     * delivered stay delivered, and the owner must know the packet was
     * partially sent before deciding to retry.
     */
    @Suppress("ThrowsCount") // Each send failure throws its own classified error.
    private suspend fun sendPacket(packet: String): Set<Long> {
        val chunks = chunkPacket(packet)
        val sentIds = linkedSetOf<Long>()
        var sentChunks = 0
        try {
            for (chunk in chunks) {
                val waitMs = sendSpacingMs - (clock() - lastSendAtMs)
                if (lastSendAtMs > 0 && waitMs > 0) delay(waitMs)
                val result =
                    apiCall(
                        "sendMessage",
                        buildJsonObject {
                            put("business_connection_id", config.businessConnectionId)
                            put("chat_id", config.peerChatId)
                            put("text", chunk)
                        },
                    )
                lastSendAtMs = clock()
                sentChunks++
                (result as? JsonObject)?.get("message_id")?.jsonPrimitive?.longOrNull?.let { sentIds += it }
            }
        } catch (error: BridgeApiException) {
            throw error.withPartialSend(sentChunks, chunks.size)
        } catch (error: IOException) {
            if (sentChunks == 0) throw error
            throw BridgeApiException(
                kind = InstinctBridgeFailure.NETWORK,
                detail = "Telegram Bot API unreachable (${error.javaClass.simpleName})",
                needsManualWake = false,
                retryAfterSeconds = null,
            ).withPartialSend(sentChunks, chunks.size)
        }
        return sentIds
    }

    /** Feeds one poll batch to [collector]; returns (text changed, connection disabled). */
    private fun processUpdates(
        updates: List<JsonObject>,
        collector: InstinctReplyCollector,
    ): Pair<Boolean, Boolean> {
        var changed = false
        var disabled = false
        for (update in updates) {
            parseBusinessMessage(update)?.let { if (collector.accept(it)) changed = true }
            if (isConnectionDisabled(update)) disabled = true
        }
        return changed to disabled
    }

    /** Long-poll until the reply goes quiet, the deadline passes, or the connection drops. */
    @Suppress("NestedBlockDepth") // poll loop state machine; splitting it scatters the deadline logic
    private suspend fun awaitReply(sentIds: Set<Long>): InstinctBridgeResult {
        val collector = InstinctReplyCollector(config.peerChatId, config.businessConnectionId, sentIds)
        val deadlineMs = clock() + overallTimeoutMs
        var lastReplyAtMs = 0L
        var result: InstinctBridgeResult? = null
        while (result == null) {
            val now = clock()
            result =
                when {
                    !collector.isEmpty() && now - lastReplyAtMs >= quietWindowMs -> replyResult(collector)
                    now >= deadlineMs -> timeoutResult(collector)
                    else -> null
                }
            if (result == null) {
                val updates =
                    try {
                        pollUpdates(
                            timeoutSec = nextPollTimeoutSec(now, deadlineMs, lastReplyAtMs, collector.isEmpty()),
                        )
                    } catch (error: IOException) {
                        // The packet is already delivered; say so instead of
                        // letting the generic handler imply nothing happened.
                        throw BridgeApiException(
                            kind = InstinctBridgeFailure.NETWORK,
                            detail =
                                "Telegram Bot API unreachable (${error.javaClass.simpleName}) " +
                                    "while awaiting the reply. The packet was already sent; " +
                                    "check the dedicated account's Instinct chat before " +
                                    "retrying so the prompt is not duplicated.",
                            needsManualWake = false,
                            retryAfterSeconds = null,
                        )
                    }
                val (changed, disabled) = processUpdates(updates, collector)
                if (disabled) result = connectionDisabledFailure(packetSent = true)
                if (changed) lastReplyAtMs = clock()
                collector.lastInboundAtMs?.let { noteInbound(it) }
                if (result == null && !changed) {
                    // Poll returned without new text (its bounded wait elapsed,
                    // or an instant empty answer): sleep in slices until the
                    // quiet window or the deadline, whichever ends first, so
                    // neither is overshot and a late message is still picked
                    // up on the next poll instead of hammering getUpdates.
                    val sleepMs = wakeInMs(clock(), deadlineMs, lastReplyAtMs, collector.isEmpty())
                    if (sleepMs > 0) delay(minOf(sleepMs, QUIET_SLICE_MS))
                }
            }
        }
        return result ?: timeoutResult(collector)
    }

    /**
     * Long-poll timeout for the next getUpdates, in whole seconds (the Bot
     * API takes an integer), bounded by the smallest of [pollTimeoutSec],
     * the remaining quiet window once reply text exists, and the remaining
     * overall deadline — so a finished reply is never held for a full 25 s
     * poll and the deadline is never overshot by one. Floored, never
     * rounded up past the bound; a sub-second remainder polls with
     * timeout 0 and the slice delay in [awaitReply] covers the rest.
     */
    private fun nextPollTimeoutSec(
        nowMs: Long,
        deadlineMs: Long,
        lastReplyAtMs: Long,
        collectorEmpty: Boolean,
    ): Int {
        val boundMs = minOf(pollTimeoutSec * 1_000L, wakeInMs(nowMs, deadlineMs, lastReplyAtMs, collectorEmpty))
        return (boundMs / 1_000L).toInt().coerceAtLeast(0)
    }

    /** Ms until the earlier of the quiet window (once replying) and the deadline. */
    private fun wakeInMs(
        nowMs: Long,
        deadlineMs: Long,
        lastReplyAtMs: Long,
        collectorEmpty: Boolean,
    ): Long {
        val deadlineLeftMs = deadlineMs - nowMs
        val quietLeftMs = if (collectorEmpty) Long.MAX_VALUE else quietWindowMs - (nowMs - lastReplyAtMs)
        return minOf(deadlineLeftMs, quietLeftMs)
    }

    private fun replyResult(collector: InstinctReplyCollector): InstinctBridgeResult {
        val text = collector.text()
        return if (InstinctBridgeClassifier.isChallengeText(text)) {
            InstinctBridgeResult.Failure(
                InstinctBridgeFailure.HUMAN_CHALLENGE,
                "Instinct is asking for human verification in the dedicated account's chat: " +
                    SecretRedaction.redact(text) + " Complete it manually, then retry.",
            )
        } else {
            InstinctBridgeResult.Reply(ExternalBoundary.sanitizeReply(text), collector.messageCount)
        }
    }

    private fun timeoutResult(collector: InstinctReplyCollector): InstinctBridgeResult =
        if (collector.isEmpty()) {
            InstinctBridgeResult.Failure(
                InstinctBridgeFailure.UNKNOWN,
                "No reply from Instinct within ${overallTimeoutMs / 1_000}s. The packet was sent; " +
                    "check the dedicated account's Instinct chat before retrying, " +
                    "so the prompt is not duplicated.",
            )
        } else {
            replyResult(collector)
        }

    private fun manualWakeFailure(): InstinctBridgeResult.Failure =
        InstinctBridgeResult.Failure(
            kind = InstinctBridgeFailure.SESSION_EXPIRED,
            message =
                "The 24-hour Secretary reply window has lapsed (no Instinct message in the " +
                    "dedicated account's chat for over 24 hours). Send any message to the Instinct bot " +
                    "manually from that account once to wake it, then retry. Nothing was sent.",
            needsManualWake = true,
        )

    private fun connectionDisabledFailure(packetSent: Boolean = false): InstinctBridgeResult.Failure =
        InstinctBridgeResult.Failure(
            InstinctBridgeFailure.SESSION_EXPIRED,
            "The business connection was disabled or disconnected. Reconnect the Sōd bot in the " +
                "dedicated account's Telegram Secretary/Business settings. " +
                if (packetSent) {
                    "The packet was already sent; check the dedicated account's Instinct chat " +
                        "before retrying so the prompt is not duplicated. Nothing was imported."
                } else {
                    "Nothing was sent or imported."
                },
        )

    private fun noteInbound(atMs: Long) {
        if (atMs > (lastInboundAtMs ?: 0)) {
            lastInboundAtMs = atMs
            onLastInboundChanged(atMs)
        }
    }

    /** One getUpdates long poll; advances the offset past every returned update. */
    private suspend fun pollUpdates(timeoutSec: Int): List<JsonObject> {
        val result =
            apiCall(
                "getUpdates",
                buildJsonObject {
                    nextOffset?.let { put("offset", it) }
                    put("timeout", timeoutSec)
                    put("limit", UPDATE_BATCH_LIMIT)
                    put(
                        "allowed_updates",
                        buildJsonArray {
                            add(JsonPrimitive("business_message"))
                            add(JsonPrimitive("edited_business_message"))
                            add(JsonPrimitive("business_connection"))
                        },
                    )
                },
            )
        val updates = (result as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
        updates.mapNotNull { it["update_id"]?.jsonPrimitive?.longOrNull }.maxOrNull()?.let {
            nextOffset = it + 1
        }
        return updates
    }

    private fun isConnectionDisabled(update: JsonObject): Boolean {
        val connection = update["business_connection"] as? JsonObject ?: return false
        val id = connection["id"]?.jsonPrimitive?.contentOrNull
        val enabled = connection["is_enabled"]?.jsonPrimitive?.booleanOrNull ?: true
        return (id == null || id == config.businessConnectionId) && !enabled
    }

    private fun parseBusinessMessage(update: JsonObject): BusinessMessageEvent? {
        val edited = update["edited_business_message"] as? JsonObject
        val message = edited ?: update["business_message"] as? JsonObject ?: return null
        val chatId = (message["chat"] as? JsonObject)?.get("id")?.jsonPrimitive?.longOrNull ?: return null
        val from = message["from"] as? JsonObject
        return BusinessMessageEvent(
            messageId = message["message_id"]?.jsonPrimitive?.longOrNull ?: return null,
            chatId = chatId,
            businessConnectionId = message["business_connection_id"]?.jsonPrimitive?.contentOrNull,
            fromId = from?.get("id")?.jsonPrimitive?.longOrNull,
            fromIsBot = from?.get("is_bot")?.jsonPrimitive?.booleanOrNull ?: false,
            senderBusinessBotId =
                (message["sender_business_bot"] as? JsonObject)?.get("id")?.jsonPrimitive?.longOrNull,
            text = message["text"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            edited = edited != null,
            dateEpochSec = message["date"]?.jsonPrimitive?.longOrNull ?: 0,
        )
    }

    /**
     * One Bot API call. Returns the `result` element; throws
     * [BridgeApiException] with a classified, token-free failure otherwise.
     */
    private suspend fun apiCall(
        method: String,
        body: JsonObject,
    ): JsonElement {
        val request =
            Request.Builder()
                .url("$apiBase/bot${config.botToken.trim()}/$method")
                .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
        val (httpCode, responseText) = execute(request)
        val envelope = runCatching { Json.parseToJsonElement(responseText).jsonObject }.getOrNull()
        val ok = envelope?.get("ok")?.jsonPrimitive?.booleanOrNull ?: false
        if (ok) return envelope?.get("result") ?: JsonObject(emptyMap())
        val description = envelope?.get("description")?.jsonPrimitive?.contentOrNull
        val errorCode = envelope?.get("error_code")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        val retryAfter =
            (envelope?.get("parameters") as? JsonObject)?.get("retry_after")?.jsonPrimitive?.longOrNull
        throw BridgeApiException(
            kind = InstinctBridgeClassifier.classify(httpCode, errorCode, description),
            detail = safeDetail(method, httpCode, description),
            needsManualWake = InstinctBridgeClassifier.needsManualWake(description),
            retryAfterSeconds = retryAfter,
        )
    }

    /** Redacted, token-free error detail safe to show in the room. */
    private fun safeDetail(
        method: String,
        httpCode: Int,
        description: String?,
    ): String {
        val cleaned =
            SecretRedaction.redact(description.orEmpty())
                .replace(config.botToken.trim(), "[redacted]")
                .take(MAX_DETAIL_CHARS)
        val suffix = if (cleaned.isBlank()) "" else ": $cleaned"
        val hint =
            if (httpCode == 409) {
                " Another consumer (webhook or second poller) is using this bot token; " +
                    "the Sōd Secretary bot token must be dedicated to this bridge."
            } else {
                ""
            }
        return "Telegram $method failed (HTTP $httpCode)$suffix.$hint"
    }

    private suspend fun execute(request: Request): Pair<Int, String> =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        // Always close the response, body or not. A body-read
                        // failure is a network failure, not an empty envelope:
                        // propagate the IOException so callers classify it
                        // NETWORK instead of UNKNOWN.
                        response.use { resp ->
                            val text =
                                try {
                                    resp.body?.string().orEmpty()
                                } catch (error: IOException) {
                                    if (continuation.isActive) continuation.resumeWithException(error)
                                    return
                                }
                            if (continuation.isActive) continuation.resume(resp.code to text)
                        }
                    }
                },
            )
        }

    private class BridgeApiException(
        val kind: InstinctBridgeFailure,
        val detail: String,
        val needsManualWake: Boolean,
        val retryAfterSeconds: Long?,
        val sentChunks: Int? = null,
        val totalChunks: Int? = null,
    ) : Exception(detail) {
        /** Copy disclosing that [sent] of [total] packet chunks were delivered. */
        fun withPartialSend(
            sent: Int,
            total: Int,
        ): BridgeApiException =
            if (sent == 0) {
                this
            } else {
                BridgeApiException(
                    kind = kind,
                    detail =
                        "$detail Partial send: $sent of $total packet chunks were already " +
                            "delivered to the Instinct chat; check it before retrying so the " +
                            "prompt is not duplicated.",
                    needsManualWake = needsManualWake,
                    retryAfterSeconds = retryAfterSeconds,
                    sentChunks = sent,
                    totalChunks = total,
                )
            }

        fun toFailure(): InstinctBridgeResult.Failure =
            InstinctBridgeResult.Failure(
                kind = kind,
                message =
                    if (needsManualWake) {
                        "$detail Send any message to the Instinct bot manually from the dedicated " +
                            "account once to wake it, then retry."
                    } else {
                        detail
                    },
                needsManualWake = needsManualWake,
                retryAfterSeconds = retryAfterSeconds,
                sentChunks = sentChunks,
                totalChunks = totalChunks,
            )
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.telegram.org"

        /** Silence that marks the end of a multi-message reply (review: 900–1500 ms). */
        const val DEFAULT_QUIET_WINDOW_MS = 1_200L
        const val DEFAULT_POLL_TIMEOUT_SEC = 25
        const val DEFAULT_OVERALL_TIMEOUT_MS = 180_000L

        /** Minimum spacing between sends on one account (review: ~1200 ms). */
        const val DEFAULT_SEND_SPACING_MS = 1_200L

        /** Prompt chunk cap; Instinct's practical ceiling is ~3800 chars. */
        const val MAX_PROMPT_CHARS = 3_800

        /** Business reply window: peer must have messaged within this span. */
        const val WINDOW_MS = 24L * 60 * 60 * 1_000

        private const val READ_TIMEOUT_MARGIN_SEC = 15L
        private const val UPDATE_BATCH_LIMIT = 100
        private const val MAX_DRAIN_BATCHES = 10
        private const val QUIET_SLICE_MS = 100L
        private const val MAX_DETAIL_CHARS = 300
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /**
         * Split [text] into chunks of at most [maxChars], preferring
         * paragraph then line boundaries; a single over-long paragraph is
         * hard-split. Order and content are preserved.
         */
        fun chunkPacket(
            text: String,
            maxChars: Int = MAX_PROMPT_CHARS,
        ): List<String> {
            require(maxChars > 0) { "maxChars must be positive" }
            val chunks = mutableListOf<String>()
            var current = StringBuilder()

            fun flush() {
                if (current.isNotEmpty()) {
                    chunks += current.toString()
                    current = StringBuilder()
                }
            }
            for (paragraph in text.split("\n\n")) {
                var rest = paragraph
                while (rest.length > maxChars) {
                    flush()
                    chunks += rest.take(maxChars)
                    rest = rest.drop(maxChars)
                }
                val separator = if (current.isEmpty()) "" else "\n\n"
                if (current.length + separator.length + rest.length > maxChars) flush()
                if (current.isNotEmpty()) current.append("\n\n")
                current.append(rest)
            }
            flush()
            return chunks.ifEmpty { listOf("") }
        }
    }
}
