package com.yugahashimoto.andcode.data.room

import android.content.Context
import android.content.SharedPreferences
import com.yugahashimoto.andcode.core.security.SecretRedaction
import com.yugahashimoto.andcode.data.security.EncryptedPreferences
import com.yugahashimoto.andcode.feature.room.vault.CredentialKind
import com.yugahashimoto.andcode.feature.room.vault.FailureClass
import com.yugahashimoto.andcode.feature.room.vault.NeedsYouItem
import com.yugahashimoto.andcode.feature.room.vault.VaultEntryMeta
import com.yugahashimoto.andcode.feature.room.vault.VaultIdentity
import com.yugahashimoto.andcode.feature.room.vault.acceptsGeneration
import com.yugahashimoto.andcode.feature.room.vault.isNeedsYouExpired
import com.yugahashimoto.andcode.feature.room.vault.matchesIdentity

/**
 * What the vault holds for one member, read defensively. [Corrupt] is an
 * explicit state, never silently folded into [Absent]: a half-written or
 * hand-damaged entry must not let a stale writer resurrect a retired
 * secret, must not hand out an orphan secret with no metadata, and must
 * not crash the health read with a type error. The only way out of
 * [Corrupt] is [AccountVaultStore.remove] (account change, member or
 * room deletion), after which a fresh credential may be captured.
 */
sealed interface VaultEntryState {
    /** No metadata and no secret: a pre-vault member, or never enrolled. */
    data object Absent : VaultEntryState

    /** Metadata read cleanly; [hasSecret] is false while enrollment awaits capture. */
    data class Present(
        val meta: VaultEntryMeta,
        val hasSecret: Boolean,
    ) : VaultEntryState

    /** Something is stored but it does not parse as a whole entry. */
    data class Corrupt(
        val reason: String,
    ) : VaultEntryState
}

/**
 * The honest outcome of an orphan prune: what was removed, what is still
 * there because its removal failed, and whether the vault could not even
 * be enumerated (in which case nothing was pruned and [failed] cannot
 * name the orphans). A bare empty set cannot tell "nothing orphaned"
 * from "the wipe failed", and a secret left behind must never read as
 * cleaned up.
 */
data class VaultPruneResult(
    val removed: Set<String> = emptySet(),
    val failed: Set<String> = emptySet(),
    val enumerationFailed: Boolean = false,
) {
    val succeeded: Boolean get() = failed.isEmpty() && !enumerationFailed
}

/**
 * Encrypted account vault storage, outside PRoot.
 *
 * Secrets (session tokens, cookie sets, connection ids, tool-home
 * references) live only in Keystore-backed encrypted preferences under a
 * per-member key; metadata needed for display (provider, kind, capture
 * and verification times, generation) is stored beside them in the same
 * encrypted file so nothing about an account leaks into plain
 * preferences. The file has its own master-key alias, so recovery of
 * this file can never discard the key other encrypted files depend on,
 * and theirs can never discard this one's. No password is stored by
 * default; silent re-sign-in material belongs only in entries whose
 * metadata carries the owner's explicit opt-in, and adapters must check
 * that flag before capturing any.
 *
 * Every write is a synchronous `commit()` whose result is checked and
 * returned: a rotated credential the provider has already invalidated
 * the predecessor of, or a deletion the owner asked for, must be on disk
 * before the caller is told it succeeded — `apply()` would report
 * success and then lose the write if the process died. Credential writes
 * are generation-checked ([acceptsGeneration]), synchronized, and
 * applied in one edit so a stale writer can never resurrect a retired,
 * rotated credential or split metadata from its secret. Every write
 * stamps the schema version; an entry written by a newer schema is
 * [VaultEntryState.Corrupt] here rather than misread.
 *
 * When the encrypted file cannot be opened at all the store is
 * [degraded]: reads answer absent/corrupt honestly and every save is
 * refused, so a secret is never "saved" into memory that dies with the
 * process while the caller believes it persisted. A wipe is refused the
 * same way — the real file may still hold the secret, so reporting it
 * deleted would be a false success — and a wipe that does run is
 * verified by re-reading the keys before it answers true.
 *
 * Recovery never deletes this file silently: an unopenable vault file is
 * moved aside to a quarantined copy (see [EncryptedPreferences.openChecked])
 * and [recoveredQuarantine] says so, instead of the secrets vanishing
 * with no trace and the members quietly showing as never enrolled.
 */
@Suppress("TooManyFunctions") // One store for vault entries, metadata, and needs-you items.
class AccountVaultStore(
    private val preferences: SharedPreferences,
    /** True when encryption could not be opened; saves are refused, never faked. */
    val degraded: Boolean = false,
    /** True when opening quarantined an unopenable vault file instead of deleting it. */
    val recoveredQuarantine: Boolean = false,
) {
    constructor(context: Context) : this(openVaultPreferences(context))

    private constructor(handle: EncryptedPreferences.Handle) :
        this(handle.preferences, handle.degraded, handle.quarantined)

    /**
     * Members whose credential is being captured before their row
     * exists (room/member creation captures the GLM key first, then
     * inserts the row). Guarded by this store's monitor, the same lock
     * every capture and prune runs under, so registration, capture, and
     * prune are serialized: a prune whose known-member snapshot predates
     * the new row must not delete the just-captured key as an orphan.
     * In-memory only — a process death mid-creation leaves a true
     * orphan the next startup prune removes.
     */
    private val pendingCaptures = mutableSetOf<String>()

    /**
     * Marks [memberId] as mid-capture; [pruneOrphansChecked] skips it
     * until [endPendingCapture]. Callers must end it in a finally once
     * the member row is inserted (or creation is abandoned), or the
     * entry is exempt from pruning for the life of the process.
     */
    @Synchronized
    fun beginPendingCapture(memberId: String) {
        pendingCaptures += memberId
    }

    /** Ends a [beginPendingCapture]; the entry prunes normally again. */
    @Synchronized
    fun endPendingCapture(memberId: String) {
        pendingCaptures -= memberId
    }

    /** The member's entry, parsed defensively; never throws on damaged data. */
    @Synchronized
    fun entryState(memberId: String): VaultEntryState {
        if (degraded) return VaultEntryState.Corrupt("vault-degraded")
        return try {
            readEntryState(memberId)
        } catch (_: Exception) {
            // Encrypted preferences can throw on a value that no longer
            // decrypts; that is corruption to surface, not a crash.
            VaultEntryState.Corrupt("vault-unreadable")
        }
    }

    @Suppress("ReturnCount") // Guard clauses: each refusal has its own state.
    private fun readEntryState(memberId: String): VaultEntryState {
        schemaProblem()?.let { return VaultEntryState.Corrupt(it) }
        val provider = readString(key(memberId, KEY_PROVIDER))
        val kindName = readString(key(memberId, KEY_KIND))
        val secret = readString(key(memberId, KEY_SECRET))
        val hasMetaFields =
            listOf(KEY_PROVIDER, KEY_KIND, KEY_CAPTURED, KEY_EXPIRES, KEY_VERIFIED, KEY_GENERATION, KEY_OPT_IN)
                .any { preferences.contains(key(memberId, it)) }
        if (!hasMetaFields) {
            return if (secret == null) {
                VaultEntryState.Absent
            } else {
                VaultEntryState.Corrupt("secret-without-meta")
            }
        }
        if (provider.isNullOrBlank()) return VaultEntryState.Corrupt("meta-provider-missing")
        val kind =
            kindName?.let { name -> CredentialKind.entries.firstOrNull { it.name == name } }
                ?: return VaultEntryState.Corrupt("meta-kind-unknown")
        val captured = readLong(key(memberId, KEY_CAPTURED)) ?: return VaultEntryState.Corrupt("meta-captured")
        val expires = readLong(key(memberId, KEY_EXPIRES)) ?: return VaultEntryState.Corrupt("meta-expires")
        val verified = readLong(key(memberId, KEY_VERIFIED)) ?: return VaultEntryState.Corrupt("meta-verified")
        val generation = readLong(key(memberId, KEY_GENERATION)) ?: return VaultEntryState.Corrupt("meta-generation")
        val optIn = readBoolean(key(memberId, KEY_OPT_IN)) ?: return VaultEntryState.Corrupt("meta-opt-in")
        if (captured < 0L || generation < 1L) return VaultEntryState.Corrupt("meta-out-of-range")
        if (secret != null && secret.isBlank()) return VaultEntryState.Corrupt("secret-blank")
        return VaultEntryState.Present(
            meta =
                VaultEntryMeta(
                    memberId = memberId,
                    providerId = provider,
                    kind = kind,
                    capturedAtMillis = captured,
                    expiresAtMillis = expires.takeIf { it != UNKNOWN_TIME },
                    lastVerifiedAtMillis = verified.takeIf { it != UNKNOWN_TIME },
                    generation = generation,
                    silentResignInOptIn = optIn,
                ),
            hasSecret = !secret.isNullOrBlank(),
        )
    }

    /** Metadata for display, or null when absent or corrupt. */
    fun metaFor(memberId: String): VaultEntryMeta? = (entryState(memberId) as? VaultEntryState.Present)?.meta

    /**
     * The stored secret, only beside metadata that parses as a whole
     * entry. An orphan secret with damaged or missing metadata is never
     * handed out.
     */
    @Synchronized
    fun secretFor(memberId: String): String? {
        val state = entryState(memberId) as? VaultEntryState.Present ?: return null
        if (!state.hasSecret) return null
        return try {
            preferences.getString(key(memberId, KEY_SECRET), null)?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * [secretFor] bound to the member's expected [identity]: a secret
     * captured for another provider or kind — the member was edited into
     * a different tool, or a stale entry outlived an account change — is
     * never handed out. This is the retrieve door live callers use.
     */
    @Synchronized
    fun secretFor(
        memberId: String,
        identity: VaultIdentity,
    ): String? {
        val state = entryState(memberId) as? VaultEntryState.Present ?: return null
        if (!state.meta.matchesIdentity(identity)) return null
        return secretFor(memberId)
    }

    /**
     * Starts enrollment for a member with no entry yet: metadata without
     * a secret, so the member shows as preparing until capture and a
     * real round-trip verify it. Refused when an entry already exists
     * (use [saveCredential] to rotate, [remove] first to re-enroll a
     * different account) and when [meta] claims a verification that has
     * not happened.
     */
    @Synchronized
    fun enrollMeta(meta: VaultEntryMeta): Boolean {
        if (degraded || !isValidMeta(meta) || meta.lastVerifiedAtMillis != null) return false
        if (entryState(meta.memberId) != VaultEntryState.Absent) return false
        val editor = preferences.edit()
        putMeta(editor, meta)
        return commit(editor)
    }

    /**
     * Updates the mutable metadata of an existing entry (expiry, opt-in)
     * under the generation check. Identity is not editable here:
     * provider, kind, capture time, and verification must match what is
     * stored, so metadata can never be re-pointed at a different account
     * than the secret beside it, and verification can never be minted
     * without a round-trip. Changing account means [remove] plus a fresh
     * capture.
     */
    @Suppress("ReturnCount") // Guard clauses: each refusal is checked in order.
    @Synchronized
    fun saveMeta(meta: VaultEntryMeta): Boolean {
        if (degraded || !isValidMeta(meta)) return false
        val stored = (entryState(meta.memberId) as? VaultEntryState.Present)?.meta ?: return false
        if (!acceptsGeneration(stored, meta)) return false
        val identityChanged =
            meta.providerId != stored.providerId ||
                meta.kind != stored.kind ||
                meta.capturedAtMillis != stored.capturedAtMillis ||
                meta.lastVerifiedAtMillis != stored.lastVerifiedAtMillis
        if (identityChanged) return false
        val editor = preferences.edit()
        putMeta(editor, meta)
        return commit(editor)
    }

    /**
     * Atomically stores metadata and secret together in one committed
     * edit, under the generation check: a stale writer loses whole,
     * never half. A blank secret, a blank provider, or a write over a
     * corrupt entry is refused. Any verification the caller carries is
     * stripped: a newly captured or rotated credential is unverified
     * until [markVerified] records a real round-trip with it.
     */
    @Synchronized
    fun saveCredential(
        meta: VaultEntryMeta,
        secret: String,
    ): Boolean {
        if (degraded || !isValidMeta(meta) || secret.isBlank()) return false
        val stored =
            when (val state = entryState(meta.memberId)) {
                is VaultEntryState.Absent -> null
                is VaultEntryState.Present -> state.meta
                is VaultEntryState.Corrupt -> return false
            }
        if (!acceptsGeneration(stored, meta)) return false
        val editor = preferences.edit()
        putMeta(editor, meta.copy(lastVerifiedAtMillis = null))
        editor.putString(key(meta.memberId, KEY_SECRET), secret)
        return commit(editor)
    }

    /**
     * The capture door live callers use: stores [secret] for [memberId]
     * under [identity], computing the next generation from what is
     * stored so callers never guess it. A first capture enrolls the
     * entry; a re-capture under the same identity rotates it. A capture
     * under a DIFFERENT provider/kind than the stored entry is refused —
     * that is an account change, which goes through [remove] first, so
     * one account's secret can never silently replace another's under
     * the same member. The fresh credential starts unverified.
     */
    @Synchronized
    fun captureCredential(
        memberId: String,
        identity: VaultIdentity,
        secret: String,
        nowMillis: Long,
        expiresAtMillis: Long? = null,
        silentResignInOptIn: Boolean = false,
    ): Boolean {
        if (nowMillis < 0L) return false
        val stored =
            when (val state = entryState(memberId)) {
                is VaultEntryState.Absent -> null
                is VaultEntryState.Present -> state.meta
                is VaultEntryState.Corrupt -> return false
            }
        if (stored != null && !stored.matchesIdentity(identity)) return false
        return saveCredential(
            VaultEntryMeta(
                memberId = memberId,
                providerId = identity.providerId,
                kind = identity.kind,
                capturedAtMillis = nowMillis,
                expiresAtMillis = expiresAtMillis,
                generation = (stored?.generation ?: 0L) + 1L,
                silentResignInOptIn = silentResignInOptIn,
            ),
            secret,
        )
    }

    /**
     * Records a real round-trip proof; the only path to a READY state.
     * The proof is credited only when the stored entry's provider AND
     * kind match the member's expected [identity]: any reply arriving
     * through another door — a manual paste, a tool the member was
     * edited into, another provider's session — must not stamp this
     * entry verified. Requires a stored secret — verifying an entry
     * with nothing behind it would mint readiness from thin air.
     * Verification is not a credential rotation: it must not advance the
     * generation, or a legitimate in-flight credential writer would be
     * rejected as stale.
     */
    @Suppress("ReturnCount") // Each refusal is a distinct false-READY guard.
    @Synchronized
    fun markVerified(
        memberId: String,
        nowMillis: Long,
        identity: VaultIdentity,
    ): Boolean {
        if (degraded || nowMillis <= 0L) return false
        val state = entryState(memberId) as? VaultEntryState.Present ?: return false
        if (!state.meta.matchesIdentity(identity)) return false
        if (!state.hasSecret || nowMillis < state.meta.capturedAtMillis) return false
        val editor = preferences.edit()
        editor.putLong(key(memberId, KEY_VERIFIED), nowMillis)
        stampSchema(editor)
        return commit(editor)
    }

    /**
     * Refuses, always: a verification stamp with no provider/kind to
     * match against would credit any reply to whatever entry happens to
     * be stored. Kept only so existing callers fail honestly (no stamp,
     * member stays preparing) instead of minting a false READY until
     * they pass the member's [VaultIdentity] to the overload above.
     */
    @Suppress("FunctionOnlyReturningConstant", "UnusedParameter") // Deliberate refusal; see KDoc.
    @Deprecated("Pass the member's VaultIdentity; an unmatched stamp is a false READY.")
    fun markVerified(
        memberId: String,
        nowMillis: Long,
    ): Boolean = false

    /**
     * Removes a member's credential, metadata, and inbox item together,
     * committed before returning. Also the only exit from a corrupt
     * entry, so it removes every key under the member's prefix, not just
     * the fields this schema knows. Answers true only when the wipe is
     * verified gone: a degraded vault (the real file may still hold the
     * secret), a failed commit, an unenumerable file, or keys still
     * present after the commit all answer false, never a false success
     * the caller could report as deleted. The schema stamp is not a
     * member key and is never removed here.
     */
    @Synchronized
    fun remove(memberId: String): Boolean = removeAll(listOf(memberId))

    /** [remove] for several members in one committed edit (room deletion). */
    @Suppress("ReturnCount") // Each unverified wipe answers false explicitly.
    @Synchronized
    fun removeAll(memberIds: Collection<String>): Boolean {
        if (memberIds.isEmpty()) return true
        if (degraded) return false
        val before = storedKeysOrNull() ?: return false
        val editor = preferences.edit()
        memberIds.forEach { memberId ->
            ALL_FIELDS.forEach { field -> editor.remove(key(memberId, field)) }
            before
                .filter { it.startsWith("$memberId:") && it != KEY_SCHEMA_VERSION && it != KEY_PRUNE_FAILED }
                .forEach { editor.remove(it) }
        }
        stampSchema(editor)
        if (!commit(editor)) return false
        val after = storedKeysOrNull() ?: return false
        return memberIds.none { memberId ->
            after.any { it.startsWith("$memberId:") && it != KEY_SCHEMA_VERSION && it != KEY_PRUNE_FAILED }
        }
    }

    /**
     * Every member id the vault holds anything for, corrupt entries
     * included, so orphan cleanup can find secrets whose member row is
     * already gone. Empty when the file cannot be enumerated — callers
     * that must tell "empty" from "unreadable" use [pruneOrphansChecked].
     * The schema stamp is never reported as a member.
     */
    @Synchronized
    fun memberIds(): Set<String> = memberIdsOrNull().orEmpty()

    private fun memberIdsOrNull(): Set<String>? {
        // A degraded vault answers from memory, not the real file: its
        // contents are unknown, never "no orphans".
        if (degraded) return null
        return storedKeysOrNull()
            ?.mapNotNull { storedKey ->
                if (storedKey == KEY_SCHEMA_VERSION) return@mapNotNull null
                ALL_FIELDS.firstOrNull { field -> storedKey.endsWith(":$field") }
                    ?.let { field -> storedKey.removeSuffix(":$field") }
                    ?.takeIf { it.isNotBlank() && it != SCHEMA_MEMBER_ID }
            }?.toSet()
    }

    /**
     * Removes every entry whose member is not in [knownMemberIds] —
     * secrets orphaned by a room or member deleted before vault cleanup
     * existed, or by a deletion that crashed halfway — and reports the
     * outcome honestly: [VaultPruneResult.failed] names orphans whose
     * wipe did not complete, and an unenumerable or degraded vault is a
     * failure, not a clean bill. Run at startup against every member id
     * in the database, and after deletions as the backstop. A member
     * mid-capture ([beginPendingCapture]) is never an orphan here: its
     * key was captured before its row landed, and the caller's snapshot
     * may predate both. Capture and prune serialize on this store's
     * monitor, so a capture either completes before the prune
     * enumerates (and is protected) or after it (and survives).
     */
    @Synchronized
    fun pruneOrphansChecked(knownMemberIds: Set<String>): VaultPruneResult {
        val stored = memberIdsOrNull()
        val result =
            if (stored == null) {
                VaultPruneResult(enumerationFailed = true)
            } else {
                val orphans = stored - knownMemberIds - pendingCaptures
                when {
                    orphans.isEmpty() -> VaultPruneResult()
                    removeAll(orphans) -> VaultPruneResult(removed = orphans)
                    else -> VaultPruneResult(failed = orphans)
                }
            }
        // The outcome is persisted, not just returned: callers on
        // deletion paths have no owner surface of their own, so a
        // failed prune must still reach the owner through
        // [pruneFailedPending] instead of being swallowed. A later
        // successful prune clears it.
        recordPruneOutcome(result.succeeded)
        return result
    }

    /**
     * True while the last orphan prune failed and no successful prune
     * has cleared it since: a saved sign-in whose member is gone may
     * still be on the device. Read by the owner-signal surface; a
     * degraded vault cannot prove the flag either way, so it answers
     * false and the unavailable-vault signal carries the warning.
     */
    val pruneFailedPending: Boolean
        @Synchronized
        get() =
            !degraded &&
                runCatching {
                    preferences.getBoolean(KEY_PRUNE_FAILED, false)
                }.getOrDefault(false)

    /** Persists the prune outcome; a degraded vault writes nothing it cannot prove. */
    private fun recordPruneOutcome(succeeded: Boolean) {
        if (degraded) return
        runCatching {
            val editor = preferences.edit()
            if (succeeded) {
                editor.remove(KEY_PRUNE_FAILED)
            } else {
                editor.putBoolean(KEY_PRUNE_FAILED, true)
            }
            commit(editor)
        }
    }

    /**
     * [pruneOrphansChecked] for callers that only need the removed ids.
     * Prefer the checked form anywhere the failure must not be swallowed.
     */
    @Synchronized
    fun pruneOrphans(knownMemberIds: Set<String>): Set<String> = pruneOrphansChecked(knownMemberIds).removed

    /**
     * Persists one "needs you" item so it survives process death. The
     * free-text fields are redacted before they touch disk — a failure
     * message from a provider can carry the very token that failed —
     * and capped, so the inbox never becomes a secret store of its own.
     */
    @Synchronized
    fun saveNeedsYou(item: NeedsYouItem): Boolean {
        if (degraded || !isValidMemberId(item.memberId) || item.createdAtMillis <= 0L) return false
        val knownSecrets = listOfNotNull(secretFor(item.memberId))
        val editor = preferences.edit()
        editor
            .putString(key(item.memberId, KEY_NEEDS_FAILURE), item.failure.name)
            .putString(key(item.memberId, KEY_NEEDS_NAME), redact(item.memberName, knownSecrets))
            .putString(key(item.memberId, KEY_NEEDS_WHAT), redact(item.whatHappened, knownSecrets))
            .putString(key(item.memberId, KEY_NEEDS_AFTER), redact(item.afterYouFinish, knownSecrets))
            .putLong(key(item.memberId, KEY_NEEDS_AT), item.createdAtMillis)
            .putInt(key(item.memberId, KEY_NEEDS_QUEUED), item.queuedMessages.coerceAtLeast(0))
        stampSchema(editor)
        return commit(editor)
    }

    /**
     * The member's live inbox item, or null. An expired item (past its
     * TTL), a future-dated one, or one that no longer parses is cleared
     * on read and answered as absent, so a stale failure can never
     * freeze the member's state forever. Text is redacted again on the
     * way out for items stored before redaction existed.
     */
    @Synchronized
    fun needsYouFor(
        memberId: String,
        nowMillis: Long = System.currentTimeMillis(),
    ): NeedsYouItem? {
        if (degraded) return null
        val item =
            try {
                readNeedsYou(memberId)
            } catch (_: Exception) {
                null
            }
        if (item == null) {
            // Nothing stored, or something stored that does not parse:
            // clear the remains so they cannot resurface.
            val hasRemains =
                try {
                    NEEDS_FIELDS.any { preferences.contains(key(memberId, it)) }
                } catch (_: Exception) {
                    false
                }
            if (hasRemains) clearNeedsYou(memberId)
            return null
        }
        if (isNeedsYouExpired(item, nowMillis)) {
            clearNeedsYou(memberId)
            return null
        }
        val knownSecrets = listOfNotNull(secretFor(memberId))
        return item.copy(
            memberName = redact(item.memberName, knownSecrets),
            whatHappened = redact(item.whatHappened, knownSecrets),
            afterYouFinish = redact(item.afterYouFinish, knownSecrets),
        )
    }

    @Suppress("ReturnCount") // Guard clauses: each malformed field refuses the item.
    private fun readNeedsYou(memberId: String): NeedsYouItem? {
        val failureName = readString(key(memberId, KEY_NEEDS_FAILURE)) ?: return null
        val failure = FailureClass.entries.firstOrNull { it.name == failureName } ?: return null
        val createdAt = readLong(key(memberId, KEY_NEEDS_AT)) ?: return null
        val queued = readInt(key(memberId, KEY_NEEDS_QUEUED)) ?: return null
        if (createdAt <= 0L || queued < 0) return null
        return NeedsYouItem(
            memberId = memberId,
            memberName = readString(key(memberId, KEY_NEEDS_NAME)).orEmpty(),
            failure = failure,
            whatHappened = readString(key(memberId, KEY_NEEDS_WHAT)).orEmpty(),
            afterYouFinish = readString(key(memberId, KEY_NEEDS_AFTER)).orEmpty(),
            createdAtMillis = createdAt,
            queuedMessages = queued,
        )
    }

    /**
     * Clears the member's inbox item, verified gone before answering
     * true. A degraded vault answers false: the item may still be in
     * the real file, and "cleared" must not be faked from memory.
     */
    @Synchronized
    fun clearNeedsYou(memberId: String): Boolean {
        if (degraded) return false
        val editor = preferences.edit()
        NEEDS_FIELDS.forEach { field -> editor.remove(key(memberId, field)) }
        stampSchema(editor)
        if (!commit(editor)) return false
        return try {
            NEEDS_FIELDS.none { preferences.contains(key(memberId, it)) }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * A member id usable as a key prefix: non-blank, no ':' (the key
     * separator, which would make enumeration misread the owner), and
     * never the reserved schema id, whose keys are the file's own.
     */
    private fun isValidMemberId(memberId: String): Boolean = memberId.isNotBlank() && ':' !in memberId && memberId != SCHEMA_MEMBER_ID

    private fun isValidMeta(meta: VaultEntryMeta): Boolean =
        isValidMemberId(meta.memberId) &&
            meta.providerId.isNotBlank() &&
            meta.capturedAtMillis >= 0L &&
            meta.generation >= 1L &&
            (meta.expiresAtMillis == null || meta.expiresAtMillis > 0L)

    private fun putMeta(
        editor: SharedPreferences.Editor,
        meta: VaultEntryMeta,
    ) {
        editor
            .putString(key(meta.memberId, KEY_PROVIDER), meta.providerId)
            .putString(key(meta.memberId, KEY_KIND), meta.kind.name)
            .putLong(key(meta.memberId, KEY_CAPTURED), meta.capturedAtMillis)
            .putLong(key(meta.memberId, KEY_EXPIRES), meta.expiresAtMillis ?: UNKNOWN_TIME)
            .putLong(key(meta.memberId, KEY_VERIFIED), meta.lastVerifiedAtMillis ?: UNKNOWN_TIME)
            .putLong(key(meta.memberId, KEY_GENERATION), meta.generation)
            .putBoolean(key(meta.memberId, KEY_OPT_IN), meta.silentResignInOptIn)
        stampSchema(editor)
    }

    /** Null when the stored schema is this one (or a pre-stamp legacy entry). */
    private fun schemaProblem(): String? {
        if (!preferences.contains(KEY_SCHEMA_VERSION)) return null
        val version = readInt(KEY_SCHEMA_VERSION) ?: return "schema-version-unreadable"
        return if (version == SCHEMA_VERSION) null else "schema-version-$version"
    }

    /**
     * Stamps this schema version — but never regresses the stamp. A wipe
     * or inbox clear against a file written by a NEWER schema must leave
     * its stamp untouched: overwriting it with this version would make
     * the newer entries suddenly readable (and misreadable) here, and
     * deleting it would fold the file back into "pre-stamp legacy". An
     * unreadable stamp is likewise preserved, not papered over.
     */
    private fun stampSchema(editor: SharedPreferences.Editor) {
        val present =
            try {
                preferences.contains(KEY_SCHEMA_VERSION)
            } catch (_: Exception) {
                return
            }
        if (present) {
            val existing = readInt(KEY_SCHEMA_VERSION)
            if (existing == null || existing > SCHEMA_VERSION) return
        }
        editor.putInt(KEY_SCHEMA_VERSION, SCHEMA_VERSION)
    }

    /** Commits and reports the platform's answer; a throw is a failed write. */
    private fun commit(editor: SharedPreferences.Editor): Boolean =
        try {
            editor.commit()
        } catch (_: Exception) {
            false
        }

    /** Every stored key, or null when the file cannot be enumerated at all. */
    private fun storedKeysOrNull(): Set<String>? =
        try {
            preferences.all.keys.filterIsInstance<String>().toSet()
        } catch (_: Exception) {
            null
        }

    // Typed reads that answer null on a type mismatch instead of throwing
    // ClassCastException into the caller; null then reads as corruption.
    private fun readString(key: String): String? =
        try {
            preferences.getString(key, null)
        } catch (_: Exception) {
            null
        }

    private fun readLong(key: String): Long? =
        try {
            if (preferences.contains(key)) preferences.getLong(key, UNKNOWN_TIME) else null
        } catch (_: Exception) {
            null
        }

    private fun readInt(key: String): Int? =
        try {
            if (preferences.contains(key)) preferences.getInt(key, 0) else null
        } catch (_: Exception) {
            null
        }

    private fun readBoolean(key: String): Boolean? =
        try {
            if (preferences.contains(key)) preferences.getBoolean(key, false) else null
        } catch (_: Exception) {
            null
        }

    private fun redact(
        text: String,
        knownSecrets: List<String>,
    ): String = SecretRedaction.redact(text, knownSecrets).take(MAX_NEEDS_TEXT_CHARS)

    private fun key(
        memberId: String,
        field: String,
    ): String = "$memberId:$field"

    private companion object {
        const val PREFERENCES_NAME = "sod-account-vault"

        /** The vault's own master key: recovery here never touches other files' key. */
        const val MASTER_KEY_ALIAS = "sod-account-vault-master-key"
        const val SCHEMA_VERSION = 1
        const val SCHEMA_MEMBER_ID = "__schema__"
        const val KEY_SCHEMA_VERSION = "$SCHEMA_MEMBER_ID:version"

        /** Persistent "an orphan prune failed" flag; see [pruneFailedPending]. */
        const val KEY_PRUNE_FAILED = "$SCHEMA_MEMBER_ID:prune-failed"
        const val UNKNOWN_TIME = -1L
        const val MAX_NEEDS_TEXT_CHARS = 500
        const val KEY_PROVIDER = "provider"
        const val KEY_KIND = "kind"
        const val KEY_CAPTURED = "captured"
        const val KEY_EXPIRES = "expires"
        const val KEY_VERIFIED = "verified"
        const val KEY_GENERATION = "generation"
        const val KEY_OPT_IN = "silent-opt-in"
        const val KEY_SECRET = "secret"
        const val KEY_NEEDS_FAILURE = "needs-failure"
        const val KEY_NEEDS_NAME = "needs-name"
        const val KEY_NEEDS_WHAT = "needs-what"
        const val KEY_NEEDS_AFTER = "needs-after"
        const val KEY_NEEDS_AT = "needs-at"
        const val KEY_NEEDS_QUEUED = "needs-queued"

        val NEEDS_FIELDS =
            listOf(KEY_NEEDS_FAILURE, KEY_NEEDS_NAME, KEY_NEEDS_WHAT, KEY_NEEDS_AFTER, KEY_NEEDS_AT, KEY_NEEDS_QUEUED)
        val ALL_FIELDS =
            listOf(
                KEY_PROVIDER,
                KEY_KIND,
                KEY_CAPTURED,
                KEY_EXPIRES,
                KEY_VERIFIED,
                KEY_GENERATION,
                KEY_OPT_IN,
                KEY_SECRET,
            ) + NEEDS_FIELDS

        fun openVaultPreferences(context: Context): EncryptedPreferences.Handle =
            EncryptedPreferences.openChecked(context, PREFERENCES_NAME, MASTER_KEY_ALIAS)
    }
}
