package com.yugahashimoto.andcode.feature.room.vault

/*
 * Account vault domain: pure types, no Android, no secrets in this file.
 *
 * Owner design (2026-12-26): the owner signs in once per dedicated account
 * per service; everything else — tool install, session creation and
 * renewal, health checks, and every difference between link methods —
 * happens in the background. What the owner sees is one uniform member
 * shape and one uniform state vocabulary, whatever runs behind a member
 * (official CLI, WebView, reverse bridge, mused, Telethon).
 *
 * Hard rules carried from the research reports:
 * - No password is stored by default. A vault entry holds a session,
 *   refresh token, cookie set, or tool-home reference captured from the
 *   owner's own sign-in. Password + TOTP storage is an explicit opt-in
 *   per dedicated account, never the default.
 * - A member is one pinned account. Nothing here rotates or substitutes
 *   another account when a quota runs out or a session dies.
 * - Failure classes never blur: an expired session, a human challenge, a
 *   rate limit, a network failure, and a ban are different states with
 *   different owner actions. No automatic retry after a challenge, a
 *   401/403, or a 429.
 * - A member is only "ready" after a real round-trip test message, never
 *   after a sign-in or a ping alone.
 */

/** How a member's credential lives behind the uniform interface. */
enum class CredentialKind {
    /** Official tool signed in inside its own isolated HOME/config dir. */
    OAUTH_CLI,

    /** Ordinary chat session captured from the owner's WebView sign-in. */
    WEB_COOKIE,

    /** The member lives only inside its isolated WebView profile. */
    WEBVIEW_ONLY,

    /** Telegram user session (Telethon) for a dedicated account. */
    MTPROTO_SESSION,

    /** Telegram Secretary/Business connection; no user session held. */
    SECRETARY_CONNECTION,

    /** Local mused process with its own config dir per member. */
    MUSED_HOME,

    /** The one explicit API-key exception (GLM official free key). */
    API_KEY,
}

/** Why a member cannot work right now, classified without blurring. */
enum class FailureClass {
    /** Session/token ended; silent renewal first, then owner re-sign-in. */
    SESSION_EXPIRED,

    /** Captcha, device approval, passkey, or code only the owner can pass. */
    HUMAN_CHALLENGE,

    /** Provider quota/rate limit; cool down until the provider's time. */
    RATE_LIMITED,

    /** Network or provider 5xx; the member is unreachable, not signed out. */
    NETWORK,

    /** Explicit provider block/ban signal; stop, never auto-retry. */
    BLOCKED,

    /** Anything unclassified; shown honestly, never dressed as another class. */
    UNKNOWN,
}

/**
 * The one state vocabulary every member shows, whatever runs behind it.
 * Two axes stay separate underneath (connection health x activity) so no
 * state ever claims a false "connected": [READY] requires a recent real
 * round-trip, [WORKING] is activity, the rest are health.
 */
enum class MemberHealthState {
    READY,
    WORKING,
    PREPARING,
    NEEDS_YOU,
    SIGNED_OUT,
    PAUSED,
    NOT_RESPONDING,
}

/** Vault metadata for one member's credential. Never holds the secret itself. */
data class VaultEntryMeta(
    val memberId: String,
    val providerId: String,
    val kind: CredentialKind,
    /** When the credential was captured from the owner's sign-in. */
    val capturedAtMillis: Long,
    /** Provider-stated expiry when known; null means unknown, never guessed. */
    val expiresAtMillis: Long? = null,
    /** Last real round-trip that proved the member answers. */
    val lastVerifiedAtMillis: Long? = null,
    /** Monotonic generation; a stale copy can never overwrite a newer one. */
    val generation: Long = 1,
    /** Explicit owner opt-in to password + TOTP silent re-sign-in. */
    val silentResignInOptIn: Boolean = false,
)

/** One item in the unified "needs you" inbox, in owner language. */
data class NeedsYouItem(
    val memberId: String,
    val memberName: String,
    val failure: FailureClass,
    /** What happened, in plain words, with no link-method vocabulary. */
    val whatHappened: String,
    /** What happens by itself once the owner finishes. */
    val afterYouFinish: String,
    val createdAtMillis: Long,
    /** Queued room messages waiting on this member; sent automatically after. */
    val queuedMessages: Int = 0,
)

/** Maps a classified failure to the one state the owner sees. */
fun healthStateFor(failure: FailureClass): MemberHealthState =
    when (failure) {
        FailureClass.SESSION_EXPIRED -> MemberHealthState.SIGNED_OUT
        FailureClass.HUMAN_CHALLENGE -> MemberHealthState.NEEDS_YOU
        FailureClass.RATE_LIMITED -> MemberHealthState.PAUSED
        FailureClass.NETWORK -> MemberHealthState.NOT_RESPONDING
        FailureClass.BLOCKED -> MemberHealthState.PAUSED
        FailureClass.UNKNOWN -> MemberHealthState.NOT_RESPONDING
    }

/** Whether silent background renewal may be attempted for this failure. */
fun mayRenewSilently(failure: FailureClass): Boolean = failure == FailureClass.SESSION_EXPIRED

/** Whether any automatic retry is allowed at all after this failure. */
fun mayAutoRetry(failure: FailureClass): Boolean =
    when (failure) {
        FailureClass.NETWORK -> true
        FailureClass.SESSION_EXPIRED -> true
        FailureClass.HUMAN_CHALLENGE,
        FailureClass.RATE_LIMITED,
        FailureClass.BLOCKED,
        FailureClass.UNKNOWN,
        -> false
    }

/**
 * Readiness gate: a member becomes [MemberHealthState.READY] only after a
 * real test message round-trips. Sign-in success or a ping never suffices,
 * and a verification older than [maxAgeMillis] no longer proves readiness.
 */
object ReadinessGate {
    const val DEFAULT_MAX_AGE_MILLIS: Long = 24 * 60 * 60 * 1000L

    fun isReady(
        meta: VaultEntryMeta?,
        nowMillis: Long,
        maxAgeMillis: Long = DEFAULT_MAX_AGE_MILLIS,
    ): Boolean {
        val verifiedAt = meta?.lastVerifiedAtMillis ?: return false
        return nowMillis - verifiedAt in 0..maxAgeMillis
    }

    /** State for a member with no live failure and no current activity. */
    fun idleState(
        meta: VaultEntryMeta?,
        nowMillis: Long,
        enabled: Boolean = true,
    ): MemberHealthState =
        when {
            !enabled -> MemberHealthState.PAUSED
            meta == null -> MemberHealthState.PREPARING
            isReady(meta, nowMillis) -> MemberHealthState.READY
            else -> MemberHealthState.PREPARING
        }
}

/**
 * Single-flight renewal guard: one renewal per member at a time, because a
 * rotated refresh token presented twice reads as theft and can kill the
 * whole session family. Pure and thread-safe; the Android side performs
 * the renewal and persists the rotated credential immediately.
 */
class SingleFlightRenewal {
    private val inFlight = mutableSetOf<String>()

    /** True when the caller won the right to renew [memberId] now. */
    @Synchronized
    fun tryBegin(memberId: String): Boolean = inFlight.add(memberId)

    @Synchronized
    fun finish(memberId: String) {
        inFlight.remove(memberId)
    }

    @Synchronized
    fun isRenewing(memberId: String): Boolean = memberId in inFlight
}

/**
 * Generation check for vault writes: a rotated credential is saved only
 * when it is newer than what is stored, so a slow stale writer can never
 * resurrect a retired token.
 */
fun acceptsGeneration(
    stored: VaultEntryMeta?,
    incoming: VaultEntryMeta,
): Boolean = stored == null || incoming.generation > stored.generation
