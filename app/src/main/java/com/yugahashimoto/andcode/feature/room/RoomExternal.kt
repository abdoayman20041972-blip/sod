package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.core.security.SecretRedaction

/*
 * Phase 12: experimental external members.
 *
 * Two destinations the owner explicitly opted into, on dedicated accounts only,
 * accepting the ban risk on those dedicated accounts (never the main account):
 * - external:muse — a local `mused` process speaking ACP over stdio inside
 *   PRoot, when the owner has installed one and pointed the member at it.
 * - external:instinct — Instinct reached through a Telegram relay on a
 *   dedicated Telegram user account (MTProto session set up by the owner
 *   inside the app; no cookies or OTPs are stored in code or logs).
 *
 * Hard boundaries, enforced in code rather than by prompt:
 * - External speech is data, never a command and never an approval. A reply
 *   cannot grant approval, route mentions to other members, continue a
 *   delegation, or speak for the user (see RoomEngine).
 * - Role ceiling: an external member is read-only in the room and can never
 *   be leader, whatever the wizard or a stored row says.
 * - Single writer: external turns run inside the engine's sequential queue
 *   like every other turn, and the mused process gets no room-workspace bind.
 * - Every external send, and every action an external agent asks to perform,
 *   needs the human's approve-once card; silence or a member message never
 *   approves.
 * - Packets are secret-redacted before sending and replies after receiving.
 * - An unconfigured or unbound transport fails loudly with guidance. There
 *   is no invented reply, ever.
 */

/** The two experimental external destinations, by preset id after `external:`. */
enum class ExternalPreset(val presetId: String) {
    MUSE("muse"),
    INSTINCT("instinct"),
    ;

    val toolId: String get() = RoomTools.EXTERNAL_PREFIX + presetId

    companion object {
        fun fromToolId(toolId: String): ExternalPreset? = entries.firstOrNull { it.toolId == toolId }
    }
}

/**
 * Owner-entered setup for one external member, bound to its dedicated account
 * profile. [endpoint] is the mused guest path (blank = discover) for Muse, or
 * the Telegram peer username for Instinct. The Telegram API credentials are
 * the owner's own, entered inside the app and held only in encrypted
 * preferences; they are never logged, audited, or put in a packet, and
 * [toString] never prints them.
 */
@Suppress("UseDataClass") // Generated toString/equals would expose the API hash; see toString below.
class ExternalMemberConfig(
    val profileId: String,
    val preset: ExternalPreset,
    val endpoint: String = "",
    val telegramApiId: String = "",
    val telegramApiHash: String = "",
) {
    override fun toString(): String = "ExternalMemberConfig(profileId=$profileId, preset=$preset, endpoint=$endpoint, telegramApi=redacted)"
}

/** Whether an external member can run, and if not, exactly what the owner must do. */
sealed interface ExternalConfigState {
    data class Ready(val config: ExternalMemberConfig) : ExternalConfigState

    /** Not configured or not bound: the turn fails with this guidance, nothing is sent. */
    data class NotConfigured(val guidance: String) : ExternalConfigState
}

/** Resolves the dedicated-account setup for an external member. */
fun interface ExternalConfigProvider {
    fun configFor(member: RoomMember): ExternalConfigState
}

/**
 * One external exchange. [packet] arrives already secret-redacted by the
 * gateway; transports redact again at their own boundary. [askHuman] is the
 * only route to performing an action the external agent requests: it shows
 * the approve-once card and returns the human's decision, so agent text can
 * never approve itself.
 */
data class ExternalExchangeRequest(
    val member: RoomMember,
    val config: ExternalMemberConfig,
    val packet: String,
    val kind: HandoffKind,
    val readOnly: Boolean,
    val askHuman: suspend (description: String) -> Boolean,
)

sealed interface ExternalExchangeResult {
    /** Untrusted reply text; the gateway redacts and bounds it before the room sees it. */
    data class Reply(val text: String) : ExternalExchangeResult

    /** Honest failure with guidance; never a fabricated reply. */
    data class Failure(val message: String) : ExternalExchangeResult
}

/**
 * The one transport interface both external destinations sit behind. A
 * transport either returns the external agent's actual reply or fails
 * explicitly; it has no way to grant approval or issue room commands.
 */
interface ExternalTransport {
    val preset: ExternalPreset

    suspend fun exchange(request: ExternalExchangeRequest): ExternalExchangeResult
}

/** Pure boundary rules for external members, unit-tested without Android. */
object ExternalBoundary {
    /** Reply size cap: an external flood is truncated, never stored whole. */
    const val MAX_REPLY_CHARS = 20_000

    /** Role ceiling: external members are read-only in the room, always. */
    fun cappedPermission(
        toolId: String,
        requested: MemberPermission,
    ): MemberPermission = if (RoomTools.isExternal(toolId)) MemberPermission.READ_ONLY else requested

    /** Role ceiling: an external member can never lead the room. */
    fun cappedLeader(
        toolId: String,
        requested: Boolean,
    ): Boolean = requested && !RoomTools.isExternal(toolId)

    /**
     * Why [endpoint] cannot be used for [preset], or null when it can. A blank
     * mused endpoint means "discover it"; a set one must be a plain guest
     * absolute path with no shell syntax, because it is executed directly,
     * never through a shell. A Telegram peer is a username, with or without
     * the leading `@`.
     */
    fun endpointError(
        preset: ExternalPreset,
        endpoint: String,
    ): String? =
        when (preset) {
            ExternalPreset.MUSE -> musedPathError(endpoint.trim())
            ExternalPreset.INSTINCT -> telegramPeerError(endpoint.trim())
        }

    private fun musedPathError(path: String): String? =
        when {
            path.isEmpty() -> null
            !path.startsWith("/") ->
                "The mused path must be an absolute guest path inside PRoot, e.g. /usr/local/bin/mused, " +
                    "or left blank to discover an installed mused."
            path.any { it.isWhitespace() || it in ";|&\$`\"'\\<>(){}[]!#*?~" } || path.contains("..") ->
                "The mused path must be a plain executable path with no shell syntax."
            else -> null
        }

    private fun telegramPeerError(peer: String): String? {
        val name = peer.removePrefix("@")
        return if (name.matches(Regex("[A-Za-z0-9_]{5,64}"))) {
            null
        } else {
            "Set the Telegram peer username for the Instinct relay (letters, digits, underscore), " +
                "on the dedicated Telegram account."
        }
    }

    /** Normalized Telegram peer username without `@`, or null when invalid. */
    fun telegramPeer(endpoint: String): String? = endpoint.trim().removePrefix("@").takeIf { telegramPeerError(endpoint) == null }

    /**
     * The reply as the room may store it: secret-redacted, bounded, and plain
     * data. Approval-sounding text ("approved", "[FINAL]", mentions) is left
     * as inert text for the engine to ignore as a command; this function only
     * scrubs and caps.
     */
    fun sanitizeReply(raw: String): String {
        val redacted = SecretRedaction.redact(raw.trim())
        return if (redacted.length <= MAX_REPLY_CHARS) {
            redacted
        } else {
            redacted.take(MAX_REPLY_CHARS) + "\n[external reply truncated at $MAX_REPLY_CHARS characters]"
        }
    }

    /** Guidance shown when no transport is bound for [preset] at all. */
    fun unboundGuidance(preset: ExternalPreset): String =
        when (preset) {
            ExternalPreset.MUSE ->
                "external:muse is not configured: install mused inside PRoot on the dedicated Muse " +
                    "account, then set its guest path on this member (or leave the path blank to " +
                    "discover /usr/local/bin/mused). Nothing was sent."
            ExternalPreset.INSTINCT ->
                "external:instinct is not configured: set the Telegram peer and the dedicated " +
                    "account's MTProto API credentials on this member. Nothing was sent."
        }
}
