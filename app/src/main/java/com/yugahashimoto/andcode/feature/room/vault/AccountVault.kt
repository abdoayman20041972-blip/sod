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

    /**
     * Neutral state for a member with no vault entry at all (pre-vault,
     * manual, or a link method that has not enrolled): nothing is being
     * prepared and nothing has failed, so it must not read as
     * [PREPARING] forever.
     */
    NOT_ENROLLED,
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

/**
 * Whether silent background renewal may be attempted for this failure.
 * Renewal is not a retry: it exchanges the stored credential once, and the
 * member only works again after a real round-trip verifies the new one.
 */
fun mayRenewSilently(failure: FailureClass): Boolean = failure == FailureClass.SESSION_EXPIRED

/**
 * Whether the failed request itself may be sent again automatically.
 * Never after a 401/403-class failure ([FailureClass.SESSION_EXPIRED],
 * [FailureClass.BLOCKED]), a challenge, or a rate limit: resending the
 * same request against a dead or blocked session only deepens the block.
 * Only a network/5xx failure may retry as-is.
 */
fun mayAutoRetry(failure: FailureClass): Boolean = failure == FailureClass.NETWORK

/**
 * How long a "needs you" item may freeze a member's state. After this the
 * item is stale — the owner may have fixed the account elsewhere, or the
 * limit may have lifted — so it is dropped and the member's state is
 * derived fresh instead of showing the old failure forever.
 */
const val NEEDS_YOU_TTL_MILLIS: Long = 7 * 24 * 60 * 60 * 1000L

/** True when [item] is older than [NEEDS_YOU_TTL_MILLIS] (or dated in the future). */
fun isNeedsYouExpired(
    item: NeedsYouItem,
    nowMillis: Long,
): Boolean = item.createdAtMillis > nowMillis || nowMillis - item.createdAtMillis > NEEDS_YOU_TTL_MILLIS

/**
 * Whether the owner can finish this item themselves in the takeover
 * window. A rate limit or a block has nothing for the owner to finish —
 * offering the button there invites exactly the retry those states
 * forbid — and a network failure heals by itself.
 */
fun needsYouActionable(failure: FailureClass): Boolean = failure == FailureClass.SESSION_EXPIRED || failure == FailureClass.HUMAN_CHALLENGE

/**
 * Classifies a provider/tool failure message into a [FailureClass] for
 * the live "needs you" producer. Only call this where the message is
 * the provider's own status text (an HTTP status, a session/challenge/
 * limit error), never on room configuration wording: the classes must
 * not blur, so anything without a clear signal stays
 * [FailureClass.UNKNOWN] instead of being dressed as another class.
 *
 * Precedence when several signals appear together: a human challenge
 * first (a 403 challenge page needs the owner, not a re-sign-in), then
 * a rate limit, then an explicit block/ban (a banned account answering
 * 403 is blocked, not merely signed out), then an expired session,
 * then network/5xx.
 */
fun classifyFailureMessage(message: String): FailureClass {
    val text = message.lowercase()
    return when {
        HUMAN_CHALLENGE_SIGNALS.any { it in text } -> FailureClass.HUMAN_CHALLENGE
        RATE_LIMITED_SIGNALS.any { it in text } || HTTP_429.containsMatchIn(text) ->
            FailureClass.RATE_LIMITED
        BLOCKED_SIGNALS.any { it in text } -> FailureClass.BLOCKED
        SESSION_EXPIRED_SIGNALS.any { it in text } || HTTP_401_403.containsMatchIn(text) ->
            FailureClass.SESSION_EXPIRED
        NETWORK_SIGNALS.any { it in text } || HTTP_5XX.containsMatchIn(text) ->
            FailureClass.NETWORK
        else -> FailureClass.UNKNOWN
    }
}

private val HTTP_401_403 = Regex("""\b(401|403)\b""")
private val HTTP_429 = Regex("""\b429\b""")
private val HTTP_5XX = Regex("""\b5\d\d\b""")

private val HUMAN_CHALLENGE_SIGNALS =
    listOf(
        "captcha",
        "challenge",
        "device approval",
        "approve on your",
        "verify it's you",
        "verify it\u2019s you",
        "human verification",
        "passkey",
        "two-factor",
        "two factor",
        "2fa",
        "checkpoint",
    )

private val RATE_LIMITED_SIGNALS =
    listOf(
        "rate limit",
        "rate-limit",
        "ratelimit",
        "too many requests",
        "quota exceeded",
        "quota exhausted",
        "usage limit",
        "limit reached",
    )

private val BLOCKED_SIGNALS =
    listOf(
        "blocked",
        "banned",
        "account suspended",
        "account disabled",
        "account restricted",
        "access denied for this account",
    )

private val SESSION_EXPIRED_SIGNALS =
    listOf(
        "session expired",
        "session has expired",
        "session ended",
        "session invalid",
        "invalid session",
        "signed out",
        "not signed in",
        "no longer signed in",
        "needs sign-in",
        "session expired or",
        "sign in again",
        "sign-in required",
        "sign in required",
        "please sign in",
        "log in again",
        "login required",
        "unauthorized",
        "unauthenticated",
        "authentication failed",
        "authentication required",
        "token expired",
        "expired token",
        "invalid token",
        "credential expired",
        "credentials expired",
    )

private val NETWORK_SIGNALS =
    listOf(
        "network",
        "timeout",
        "timed out",
        "connection",
        "could not connect",
        "unreachable",
        "offline",
        "dns",
        "socket",
        "econn",
        "service unavailable",
        "bad gateway",
        "gateway timeout",
        "temporarily unavailable",
        "server error",
    )

/**
 * What the owner must be told about the vault itself, as opposed to one
 * member. A quarantined vault file (the unopenable file was moved aside
 * instead of deleted) and a degraded vault (encryption could not be
 * opened, so saved sign-ins are unavailable and new ones cannot be
 * saved) must never be silent: without this signal the members simply
 * look never-enrolled or not responding, and the owner has no idea
 * their saved sign-ins were set aside. [NONE] is the only quiet state.
 */
enum class VaultOwnerSignal {
    NONE,
    QUARANTINED,
    UNAVAILABLE,
    QUARANTINED_UNAVAILABLE,

    /**
     * An orphan prune (startup, or the backstop after a deletion) could
     * not remove a saved sign-in whose member is gone. The sign-in is
     * still on the device; the owner is told instead of the failure
     * being swallowed, and the next successful prune clears it.
     */
    CLEANUP_FAILED,
}

/**
 * The owner signal for a vault opened with these facts. A quarantine or
 * an unavailable vault dominates: both already tell the owner the saved
 * sign-ins need attention, and a prune failure on top adds no separate
 * action. [cleanupFailed] alone is its own signal.
 */
fun vaultOwnerSignalFor(
    quarantined: Boolean,
    degraded: Boolean,
    cleanupFailed: Boolean = false,
): VaultOwnerSignal =
    when {
        quarantined && degraded -> VaultOwnerSignal.QUARANTINED_UNAVAILABLE
        quarantined -> VaultOwnerSignal.QUARANTINED
        degraded -> VaultOwnerSignal.UNAVAILABLE
        cleanupFailed -> VaultOwnerSignal.CLEANUP_FAILED
        else -> VaultOwnerSignal.NONE
    }

/** One member's resolved health, as the needs-you producer consumes it. */
data class MemberHealthSnapshot(
    val memberId: String,
    val memberName: String,
    val enabled: Boolean,
    val health: MemberHealthState,
)

/**
 * Owner-language texts for the two derived "needs you" items, supplied
 * by the Android layer from string resources (`sod_strings.xml`, every
 * locale) so this pure layer holds no hardcoded owner sentences and
 * the inbox follows the app locale.
 */
data class NeedsYouDerivedTexts(
    val signedOutWhatHappened: String,
    val signedOutAfterYouFinish: String,
    val unreadableWhatHappened: String,
    val unreadableAfterYouFinish: String,
)

/**
 * The needs-you producer: the inbox the owner sees is the stored items
 * PLUS the failure states that can be derived from member health, so
 * the inbox fills even when nothing recorded an item.
 *
 * Stored items are the only source for the failures health cannot
 * reconstruct — a human challenge, a rate limit, a block, a network
 * failure during a turn ([MemberHealthState.NEEDS_YOU] and an enabled
 * member's [MemberHealthState.PAUSED] exist only because a stored item
 * says so). Recording those at turn-failure time is the coordinator's
 * job; this derivation never invents them from a state word alone.
 *
 * Two states DO derive an item when no stored item covers the member:
 * - [MemberHealthState.SIGNED_OUT] with no stored item means the
 *   credential passed its stated expiry: a [FailureClass.SESSION_EXPIRED]
 *   the owner can finish by signing in again.
 * - [MemberHealthState.NOT_RESPONDING] with no stored item and a vault
 *   that opened means this member's stored entry is corrupt/unreadable:
 *   an [FailureClass.UNKNOWN] item with no finish button, because
 *   re-signing in over a corrupt entry is refused until the member is
 *   edited or re-added. When the vault itself is unavailable every
 *   member reads not-responding for the same one reason, so the
 *   per-member items are suppressed and the single vault banner
 *   ([VaultOwnerSignal]) carries that signal instead of a flood.
 *
 * [MemberHealthState.PREPARING] and [MemberHealthState.NOT_ENROLLED]
 * never derive an item: they cover pre-vault and manual members and a
 * verification merely gone stale,
 * none of which is a failure the owner must act on. Disabled members
 * derive nothing and their stored items stay hidden. Derived items
 * are not persisted: they exist exactly while the condition does, so
 * they can never freeze a member past the fix the way a stored item
 * could, and they need no TTL.
 */
fun deriveNeedsYouItems(
    members: List<MemberHealthSnapshot>,
    storedItems: List<NeedsYouItem>,
    vaultSignal: VaultOwnerSignal,
    nowMillis: Long,
    texts: NeedsYouDerivedTexts,
): List<NeedsYouItem> {
    val enabledIds = members.filter { it.enabled }.map { it.memberId }.toSet()
    // Newest stored item per enabled member; a stored item always wins
    // over a derived one for the same member (it knows what happened).
    val stored =
        storedItems
            .filter { it.memberId in enabledIds }
            .sortedByDescending { it.createdAtMillis }
            .distinctBy { it.memberId }
    val storedIds = stored.map { it.memberId }.toSet()
    val vaultUnavailable =
        vaultSignal == VaultOwnerSignal.UNAVAILABLE ||
            vaultSignal == VaultOwnerSignal.QUARANTINED_UNAVAILABLE
    val derived =
        members
            .filter { it.enabled && it.memberId !in storedIds }
            .mapNotNull { member ->
                when (member.health) {
                    MemberHealthState.SIGNED_OUT ->
                        NeedsYouItem(
                            memberId = member.memberId,
                            memberName = member.memberName,
                            failure = FailureClass.SESSION_EXPIRED,
                            whatHappened = texts.signedOutWhatHappened,
                            afterYouFinish = texts.signedOutAfterYouFinish,
                            createdAtMillis = nowMillis,
                        )
                    MemberHealthState.NOT_RESPONDING ->
                        if (vaultUnavailable) {
                            null
                        } else {
                            NeedsYouItem(
                                memberId = member.memberId,
                                memberName = member.memberName,
                                failure = FailureClass.UNKNOWN,
                                whatHappened = texts.unreadableWhatHappened,
                                afterYouFinish = texts.unreadableAfterYouFinish,
                                createdAtMillis = nowMillis,
                            )
                        }
                    else -> null
                }
            }
    return (stored + derived).sortedByDescending { it.createdAtMillis }
}

/**
 * True when a live turn belongs to [memberId]. Working is matched by
 * member id, never by mention slug: two rooms may hold members with the
 * same slug on different accounts, and one room's work must not mark the
 * other room's member as working. [working] holds (roomId, memberId)
 * pairs; a null [roomId] matches work in any room.
 */
fun isMemberWorking(
    working: Collection<Pair<String, String>>,
    memberId: String,
    roomId: String? = null,
): Boolean =
    working.any { (workingRoomId, workingMemberId) ->
        workingMemberId == memberId && (roomId == null || workingRoomId == roomId)
    }

/**
 * Readiness gate: a member becomes [MemberHealthState.READY] only after a
 * real test message round-trips. Sign-in success or a ping never suffices,
 * a verification older than [maxAgeMillis] no longer proves readiness, an
 * entry without a stored secret (or tool-home reference) is never ready,
 * and a credential past its provider-stated expiry is signed out, not
 * ready, however recent the last verification was.
 */
object ReadinessGate {
    const val DEFAULT_MAX_AGE_MILLIS: Long = 24 * 60 * 60 * 1000L

    @Suppress("ReturnCount") // Guard clauses: each readiness check in order.
    fun isReady(
        meta: VaultEntryMeta?,
        nowMillis: Long,
        hasSecret: Boolean = false,
        maxAgeMillis: Long = DEFAULT_MAX_AGE_MILLIS,
    ): Boolean {
        if (meta == null || !hasSecret) return false
        val verifiedAt = meta.lastVerifiedAtMillis ?: return false
        if (verifiedAt < meta.capturedAtMillis) return false
        val expiresAt = meta.expiresAtMillis
        if (expiresAt != null && expiresAt <= nowMillis) return false
        return nowMillis - verifiedAt in 0..maxAgeMillis
    }

    /**
     * State for a member with no live failure and no current activity.
     *
     * [MemberHealthState.READY] requires metadata AND a stored secret AND
     * a recent real round-trip ([isReady]); nothing weaker may claim it.
     * A null [meta] — a member from before the vault, or one whose link
     * method has not enrolled yet — is the neutral
     * [MemberHealthState.NOT_ENROLLED], never ready and never
     * [MemberHealthState.PREPARING] forever: without an entry there is no
     * captured credential and no verification behind the word, and
     * showing "ready" for a member nobody ever signed in is exactly the
     * false state this vocabulary exists to prevent, while "preparing"
     * would promise progress nothing is making. [MemberHealthState.PREPARING]
     * is only for an enrolled entry still awaiting its first (or a fresh)
     * verification. A credential past its stated expiry is
     * [MemberHealthState.SIGNED_OUT].
     */
    fun idleState(
        meta: VaultEntryMeta?,
        nowMillis: Long,
        enabled: Boolean = true,
        hasSecret: Boolean = false,
    ): MemberHealthState =
        when {
            !enabled -> MemberHealthState.PAUSED
            meta == null -> MemberHealthState.NOT_ENROLLED
            meta.expiresAtMillis != null && meta.expiresAtMillis <= nowMillis ->
                MemberHealthState.SIGNED_OUT
            isReady(meta, nowMillis, hasSecret) -> MemberHealthState.READY
            else -> MemberHealthState.PREPARING
        }
}

/**
 * The one owner-facing state for a member, resolved in one place so the
 * precedence is testable without Android: a disabled member is paused
 * whatever stale item it carries, then a live "needs you" failure, then
 * live work (matched by member id), then the readiness gate. A corrupt
 * vault entry or a degraded (unopenable) vault is shown honestly as not
 * responding — never dressed as ready, preparing, or signed out.
 */
@Suppress("LongParameterList") // The full health inputs, resolved in order.
fun resolveMemberHealth(
    enabled: Boolean,
    needsYouFailure: FailureClass?,
    working: Boolean,
    meta: VaultEntryMeta?,
    hasSecret: Boolean,
    vaultUnreadable: Boolean,
    nowMillis: Long,
): MemberHealthState =
    when {
        !enabled -> MemberHealthState.PAUSED
        vaultUnreadable -> MemberHealthState.NOT_RESPONDING
        needsYouFailure != null -> healthStateFor(needsYouFailure)
        working -> MemberHealthState.WORKING
        else -> ReadinessGate.idleState(meta, nowMillis, enabled = true, hasSecret = hasSecret)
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

/**
 * The provider/kind pair a member's vault entry must carry. A reply, a
 * captured secret, or a stored secret is only ever credited to the member
 * when the entry's provider AND kind match this identity: a reply that
 * arrived through some other door (a manual paste, a different tool the
 * member was edited into, another provider's session) must never stamp
 * this entry verified, and a secret captured for one provider must never
 * be handed to another.
 */
data class VaultIdentity(
    val providerId: String,
    val kind: CredentialKind,
)

/** True when [meta] belongs to [identity] — provider and kind both match. */
fun VaultEntryMeta.matchesIdentity(identity: VaultIdentity): Boolean = providerId == identity.providerId && kind == identity.kind

/**
 * The vault identity a member with [toolId] (and [providerId] for the
 * any-provider tool) enrolls under, or null when the member holds no
 * vault credential at all — manual members, whose replies the owner
 * carries by hand, and unknown tools. A null identity can never stamp
 * verification and never receives a secret. The tool-id shapes mirror
 * `RoomTools`; they are spelled out here so this file stays pure.
 */
fun vaultIdentityForMember(
    toolId: String,
    providerId: String? = null,
): VaultIdentity? {
    val base = toolId.removePrefix("acp:")
    return when {
        toolId.startsWith("manual:") -> null
        toolId == "glm-api" -> VaultIdentity("glm", CredentialKind.API_KEY)
        toolId.startsWith("web:") ->
            toolId.removePrefix("web:").takeIf { it.isNotBlank() }
                ?.let { VaultIdentity(it, CredentialKind.WEBVIEW_ONLY) }
        toolId.startsWith("bridge:") ->
            toolId.removePrefix("bridge:").takeIf { it.isNotBlank() }
                ?.let { VaultIdentity(it, CredentialKind.WEB_COOKIE) }
        toolId == "external:muse" -> VaultIdentity("muse", CredentialKind.MUSED_HOME)
        toolId == "external:instinct" -> VaultIdentity("instinct", CredentialKind.MTPROTO_SESSION)
        base == "codex" -> VaultIdentity("openai", CredentialKind.OAUTH_CLI)
        base == "claude-code" -> VaultIdentity("claude-code", CredentialKind.OAUTH_CLI)
        base == "antigravity" -> VaultIdentity("antigravity", CredentialKind.OAUTH_CLI)
        base == "muse-code" -> VaultIdentity("muse-code", CredentialKind.OAUTH_CLI)
        base == "opencode" ->
            providerId?.takeIf { it.isNotBlank() }
                ?.let { VaultIdentity(it, CredentialKind.OAUTH_CLI) }
        else -> null
    }
}

/**
 * Whether a guest-home wipe may proceed, skip, or must fail, decided
 * from what is actually on disk. A null rootfs from the runtime layer
 * conflates "never installed" with "metadata corrupt or rootfs
 * missing": in the first case no guest home can exist and skipping the
 * wipe is honest, in the second a live session home may still sit in
 * the rootfs and reporting the member deleted would be a false
 * success. Only [NO_RUNTIME] may skip; [CORRUPT] must fail explicitly
 * so the deletion is retried after the runtime is repaired.
 */
enum class HomeWipeRootfsState {
    /** No metadata and no rootfs: no guest home exists to wipe. */
    NO_RUNTIME,

    /** Metadata readable and rootfs present: wipe the homes. */
    READY,

    /** Exactly one of metadata/rootfs present, or metadata unreadable. */
    CORRUPT,
}

/** [HomeWipeRootfsState] for the runtime files a home wipe found. */
fun homeWipeRootfsState(
    metadataExists: Boolean,
    metadataReadable: Boolean,
    rootfsExists: Boolean,
): HomeWipeRootfsState =
    when {
        !metadataExists && !rootfsExists -> HomeWipeRootfsState.NO_RUNTIME
        metadataExists && metadataReadable && rootfsExists -> HomeWipeRootfsState.READY
        else -> HomeWipeRootfsState.CORRUPT
    }
