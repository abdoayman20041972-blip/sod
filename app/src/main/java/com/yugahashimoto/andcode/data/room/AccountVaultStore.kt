package com.yugahashimoto.andcode.data.room

import android.content.Context
import android.content.SharedPreferences
import com.yugahashimoto.andcode.core.security.SecretRedaction
import com.yugahashimoto.andcode.data.security.EncryptedPreferences
import com.yugahashimoto.andcode.feature.room.vault.CredentialKind
import com.yugahashimoto.andcode.feature.room.vault.FailureClass
import com.yugahashimoto.andcode.feature.room.vault.NeedsYouItem
import com.yugahashimoto.andcode.feature.room.vault.VaultEntryMeta
import com.yugahashimoto.andcode.feature.room.vault.acceptsGeneration
import com.yugahashimoto.andcode.feature.room.vault.isNeedsYouExpired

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
 * process while the caller believes it persisted.
 */
@Suppress("TooManyFunctions") // One store for vault entries, metadata, and needs-you items.
class AccountVaultStore(
    private val preferences: SharedPreferences,
    /** True when encryption could not be opened; saves are refused, never faked. */
    val degraded: Boolean = false,
) {
    constructor(context: Context) : this(openVaultPreferences(context))

    private constructor(handle: EncryptedPreferences.Handle) : this(handle.preferences, handle.degraded)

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
     * Records a real round-trip proof; the only path to a READY state.
     * Requires a stored secret — verifying an entry with nothing behind
     * it would mint readiness from thin air. Verification is not a
     * credential rotation: it must not advance the generation, or a
     * legitimate in-flight credential writer would be rejected as stale.
     */
    @Synchronized
    fun markVerified(
        memberId: String,
        nowMillis: Long,
    ): Boolean {
        if (degraded || nowMillis <= 0L) return false
        val state = entryState(memberId) as? VaultEntryState.Present ?: return false
        if (!state.hasSecret || nowMillis < state.meta.capturedAtMillis) return false
        val editor = preferences.edit()
        editor.putLong(key(memberId, KEY_VERIFIED), nowMillis)
        stampSchema(editor)
        return commit(editor)
    }

    /**
     * Removes a member's credential, metadata, and inbox item together,
     * committed before returning. Also the only exit from a corrupt
     * entry, so it removes every key under the member's prefix, not just
     * the fields this schema knows.
     */
    @Synchronized
    fun remove(memberId: String): Boolean = removeAll(listOf(memberId))

    /** [remove] for several members in one committed edit (room deletion). */
    @Synchronized
    fun removeAll(memberIds: Collection<String>): Boolean {
        if (memberIds.isEmpty()) return true
        val editor = preferences.edit()
        memberIds.forEach { memberId ->
            ALL_FIELDS.forEach { field -> editor.remove(key(memberId, field)) }
            storedKeys()
                .filter { it.startsWith("$memberId:") }
                .forEach { editor.remove(it) }
        }
        stampSchema(editor)
        return commit(editor)
    }

    /**
     * Every member id the vault holds anything for, corrupt entries
     * included, so orphan cleanup can find secrets whose member row is
     * already gone. Empty when the file cannot be enumerated.
     */
    @Synchronized
    fun memberIds(): Set<String> =
        storedKeys()
            .mapNotNull { storedKey ->
                ALL_FIELDS.firstOrNull { field -> storedKey.endsWith(":$field") }
                    ?.let { field -> storedKey.removeSuffix(":$field") }
                    ?.takeIf { it.isNotBlank() }
            }.toSet()

    /**
     * Removes every entry whose member is not in [knownMemberIds] —
     * secrets orphaned by a room or member deleted before vault cleanup
     * existed, or by a deletion that crashed halfway. Returns the ids
     * removed; empty when nothing was orphaned or the removal failed.
     */
    @Synchronized
    fun pruneOrphans(knownMemberIds: Set<String>): Set<String> {
        val orphans = memberIds() - knownMemberIds
        if (orphans.isEmpty()) return emptySet()
        return if (removeAll(orphans)) orphans else emptySet()
    }

    /**
     * Persists one "needs you" item so it survives process death. The
     * free-text fields are redacted before they touch disk — a failure
     * message from a provider can carry the very token that failed —
     * and capped, so the inbox never becomes a secret store of its own.
     */
    @Synchronized
    fun saveNeedsYou(item: NeedsYouItem): Boolean {
        if (degraded || item.memberId.isBlank() || item.createdAtMillis <= 0L) return false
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

    @Synchronized
    fun clearNeedsYou(memberId: String): Boolean {
        val editor = preferences.edit()
        NEEDS_FIELDS.forEach { field -> editor.remove(key(memberId, field)) }
        stampSchema(editor)
        return commit(editor)
    }

    private fun isValidMeta(meta: VaultEntryMeta): Boolean =
        meta.memberId.isNotBlank() &&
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

    private fun stampSchema(editor: SharedPreferences.Editor) {
        editor.putInt(KEY_SCHEMA_VERSION, SCHEMA_VERSION)
    }

    /** Commits and reports the platform's answer; a throw is a failed write. */
    private fun commit(editor: SharedPreferences.Editor): Boolean =
        try {
            editor.commit()
        } catch (_: Exception) {
            false
        }

    private fun storedKeys(): Set<String> =
        try {
            preferences.all.keys.filterIsInstance<String>().toSet()
        } catch (_: Exception) {
            emptySet()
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
        const val KEY_SCHEMA_VERSION = "__schema__:version"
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
