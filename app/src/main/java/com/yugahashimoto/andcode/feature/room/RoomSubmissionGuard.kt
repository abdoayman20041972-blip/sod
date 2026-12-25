package com.yugahashimoto.andcode.feature.room

import java.security.MessageDigest

/**
 * Double-send lock for room submissions (Phase 5d).
 *
 * A submission is claimed by fingerprint before it starts. The same
 * fingerprint in the same room is refused while the first submission is in
 * flight and for [windowMillis] after it finishes, which is what stops a
 * double tap (or two concurrent resume taps carrying the same dedup key) from
 * running the same message twice. A genuinely repeated message after the
 * window, a different message, or the same message in another room is
 * allowed: this is a duplicate lock, not a ban on repeating oneself.
 *
 * Thread-safe; the coordinator claims inside its own jobs lock so claim and
 * the one-run-per-room check are atomic together.
 */
class RoomSubmissionGuard(
    private val windowMillis: Long = DEFAULT_WINDOW_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Claim(
        val claimedAtMillis: Long,
        var inFlight: Boolean,
    )

    private val claims = mutableMapOf<String, Claim>()

    /**
     * Claims [fingerprint] for [roomId]; false when an identical submission is
     * in flight or finished inside the duplicate window.
     */
    @Synchronized
    fun tryClaim(
        roomId: String,
        fingerprint: String,
    ): Boolean {
        val now = clock()
        prune(now)
        val key = key(roomId, fingerprint)
        val existing = claims[key]
        if (existing != null && (existing.inFlight || now - existing.claimedAtMillis < windowMillis)) {
            return false
        }
        claims[key] = Claim(claimedAtMillis = now, inFlight = true)
        return true
    }

    /** Marks a claimed submission finished; the duplicate window runs from the claim. */
    @Synchronized
    fun release(
        roomId: String,
        fingerprint: String,
    ) {
        claims[key(roomId, fingerprint)]?.inFlight = false
    }

    private fun prune(now: Long) {
        claims.entries.removeAll { (_, claim) ->
            !claim.inFlight && now - claim.claimedAtMillis >= windowMillis
        }
    }

    private fun key(
        roomId: String,
        fingerprint: String,
    ): String = "$roomId\n$fingerprint"

    companion object {
        const val DEFAULT_WINDOW_MS = 10_000L
    }
}

/** SHA-256 fingerprints for submissions and member turns; never the text itself. */
object RoomFingerprints {
    /** Fingerprint of a user submission: room plus whitespace-normalized text. */
    fun submission(
        roomId: String,
        text: String,
    ): String = sha256("submit\n$roomId\n${text.trim().replace(WHITESPACE, " ")}")

    /** Fingerprint of one member turn's packet, recorded on its outbox run. */
    fun turn(
        roomId: String,
        memberId: String,
        contextPacket: String,
    ): String = sha256("turn\n$roomId\n$memberId\n$contextPacket")

    /**
     * Phase 10 turn fingerprint bound to the full member identity: the same
     * packet sent by two members of the same tool/model, or by one member
     * after its account profile changed, is a different turn — never a
     * duplicate of, or a resume of, the other account's turn.
     */
    fun turn(
        roomId: String,
        identity: MemberIdentity,
        contextPacket: String,
    ): String =
        sha256(
            "turn\n$roomId\n${identity.memberId}\n${identity.accountProfileId}\n" +
                "${identity.toolId}\n$contextPacket",
        )

    /**
     * Phase 10 session-binding fingerprint: which member, on which account
     * profile, through which tool and runtime, owns [sessionId]. A binding
     * whose fingerprint does not match the member's current identity is
     * never resumed — a session opened under one account must not continue
     * under another, even when the tool would still answer for its id.
     */
    fun session(
        identity: MemberIdentity,
        runtimeId: String,
        sessionId: String,
    ): String =
        sha256(
            "session\n${identity.memberId}\n${identity.accountProfileId}\n" +
                "${identity.toolId}\n$runtimeId\n$sessionId",
        )

    /** Fingerprint of an explicit dedup key (e.g. one interrupted run's resume). */
    fun key(dedupKey: String): String = sha256("key\n$dedupKey")

    private val WHITESPACE = Regex("\\s+")

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
