package com.yugahashimoto.andcode.data.room

import android.content.Context
import android.content.SharedPreferences
import com.yugahashimoto.andcode.data.security.EncryptedPreferences
import com.yugahashimoto.andcode.feature.room.vault.CredentialKind
import com.yugahashimoto.andcode.feature.room.vault.FailureClass
import com.yugahashimoto.andcode.feature.room.vault.NeedsYouItem
import com.yugahashimoto.andcode.feature.room.vault.VaultEntryMeta
import com.yugahashimoto.andcode.feature.room.vault.acceptsGeneration

/**
 * Encrypted account vault storage, outside PRoot.
 *
 * Secrets (session tokens, cookie sets, connection ids) live only in
 * Keystore-backed encrypted preferences under a per-member key; metadata
 * needed for display (provider, kind, capture/verification times,
 * generation) is stored beside them in the same encrypted file so nothing
 * about an account leaks into plain preferences. No password is stored
 * by default; silent re-sign-in material belongs only in entries whose
 * metadata carries the owner's explicit opt-in, and adapters must check
 * that flag before capturing any.
 *
 * Credential writes are generation-checked ([acceptsGeneration]),
 * synchronized, and applied in one edit so a stale writer can never
 * resurrect a retired, rotated credential or split metadata from its
 * secret. The vault file is
 * excluded from Auto Backup by the app backup rules because Keystore keys
 * never leave the device; a restored copy would be undecryptable anyway.
 */
class AccountVaultStore(
    private val preferences: SharedPreferences,
) {
    constructor(context: Context) : this(EncryptedPreferences.open(context, PREFERENCES_NAME))

    /** Saves metadata when newer than stored; returns false when rejected as stale. */
    @Synchronized
    fun saveMeta(meta: VaultEntryMeta): Boolean {
        val stored = metaFor(meta.memberId)
        if (!acceptsGeneration(stored, meta)) return false
        preferences.edit()
            .putString(key(meta.memberId, KEY_PROVIDER), meta.providerId)
            .putString(key(meta.memberId, KEY_KIND), meta.kind.name)
            .putLong(key(meta.memberId, KEY_CAPTURED), meta.capturedAtMillis)
            .putLong(key(meta.memberId, KEY_EXPIRES), meta.expiresAtMillis ?: UNKNOWN_TIME)
            .putLong(key(meta.memberId, KEY_VERIFIED), meta.lastVerifiedAtMillis ?: UNKNOWN_TIME)
            .putLong(key(meta.memberId, KEY_GENERATION), meta.generation)
            .putBoolean(key(meta.memberId, KEY_OPT_IN), meta.silentResignInOptIn)
            .apply()
        return true
    }

    fun metaFor(memberId: String): VaultEntryMeta? {
        val provider = preferences.getString(key(memberId, KEY_PROVIDER), null) ?: return null
        val kind =
            preferences.getString(key(memberId, KEY_KIND), null)
                ?.let { name -> CredentialKind.entries.firstOrNull { it.name == name } }
                ?: return null
        return VaultEntryMeta(
            memberId = memberId,
            providerId = provider,
            kind = kind,
            capturedAtMillis = preferences.getLong(key(memberId, KEY_CAPTURED), 0L),
            expiresAtMillis = preferences.getLong(key(memberId, KEY_EXPIRES), UNKNOWN_TIME).takeIf { it != UNKNOWN_TIME },
            lastVerifiedAtMillis =
                preferences.getLong(key(memberId, KEY_VERIFIED), UNKNOWN_TIME).takeIf { it != UNKNOWN_TIME },
            generation = preferences.getLong(key(memberId, KEY_GENERATION), 1L),
            silentResignInOptIn = preferences.getBoolean(key(memberId, KEY_OPT_IN), false),
        )
    }

    /**
     * Atomically stores metadata and secret together in one edit, under
     * the generation check: a stale writer loses whole, never half.
     * Returns false when rejected as stale.
     */
    @Synchronized
    fun saveCredential(
        meta: VaultEntryMeta,
        secret: String,
    ): Boolean {
        if (!acceptsGeneration(metaFor(meta.memberId), meta)) return false
        preferences.edit()
            .putString(key(meta.memberId, KEY_PROVIDER), meta.providerId)
            .putString(key(meta.memberId, KEY_KIND), meta.kind.name)
            .putLong(key(meta.memberId, KEY_CAPTURED), meta.capturedAtMillis)
            .putLong(key(meta.memberId, KEY_EXPIRES), meta.expiresAtMillis ?: UNKNOWN_TIME)
            .putLong(key(meta.memberId, KEY_VERIFIED), meta.lastVerifiedAtMillis ?: UNKNOWN_TIME)
            .putLong(key(meta.memberId, KEY_GENERATION), meta.generation)
            .putBoolean(key(meta.memberId, KEY_OPT_IN), meta.silentResignInOptIn)
            .putString(key(meta.memberId, KEY_SECRET), secret)
            .apply()
        return true
    }

    fun secretFor(memberId: String): String? = preferences.getString(key(memberId, KEY_SECRET), null)

    /** Records a real round-trip proof; the only path to a READY state. */
    @Synchronized
    fun markVerified(
        memberId: String,
        nowMillis: Long,
    ): Boolean {
        // Verification is not a credential rotation: it must not advance
        // the generation, or a legitimate in-flight credential writer
        // would be rejected as stale.
        if (metaFor(memberId) == null) return false
        preferences.edit().putLong(key(memberId, KEY_VERIFIED), nowMillis).apply()
        return true
    }

    /** Removes a member's credential and metadata together. */
    @Synchronized
    fun remove(memberId: String) {
        val editor = preferences.edit()
        ALL_FIELDS.forEach { field -> editor.remove(key(memberId, field)) }
        editor.apply()
    }

    /** Persists one "needs you" item so it survives process death. */
    @Synchronized
    fun saveNeedsYou(item: NeedsYouItem) {
        preferences.edit()
            .putString(key(item.memberId, KEY_NEEDS_FAILURE), item.failure.name)
            .putString(key(item.memberId, KEY_NEEDS_NAME), item.memberName)
            .putString(key(item.memberId, KEY_NEEDS_WHAT), item.whatHappened)
            .putString(key(item.memberId, KEY_NEEDS_AFTER), item.afterYouFinish)
            .putLong(key(item.memberId, KEY_NEEDS_AT), item.createdAtMillis)
            .putInt(key(item.memberId, KEY_NEEDS_QUEUED), item.queuedMessages)
            .apply()
    }

    fun needsYouFor(memberId: String): NeedsYouItem? {
        val failure =
            preferences.getString(key(memberId, KEY_NEEDS_FAILURE), null)
                ?.let { name -> FailureClass.entries.firstOrNull { it.name == name } }
                ?: return null
        return NeedsYouItem(
            memberId = memberId,
            memberName = preferences.getString(key(memberId, KEY_NEEDS_NAME), "").orEmpty(),
            failure = failure,
            whatHappened = preferences.getString(key(memberId, KEY_NEEDS_WHAT), "").orEmpty(),
            afterYouFinish = preferences.getString(key(memberId, KEY_NEEDS_AFTER), "").orEmpty(),
            createdAtMillis = preferences.getLong(key(memberId, KEY_NEEDS_AT), 0L),
            queuedMessages = preferences.getInt(key(memberId, KEY_NEEDS_QUEUED), 0),
        )
    }

    @Synchronized
    fun clearNeedsYou(memberId: String) {
        val editor = preferences.edit()
        NEEDS_FIELDS.forEach { field -> editor.remove(key(memberId, field)) }
        editor.apply()
    }

    private fun key(
        memberId: String,
        field: String,
    ): String = "$memberId:$field"

    private companion object {
        const val PREFERENCES_NAME = "sod-account-vault"
        const val UNKNOWN_TIME = -1L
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
    }
}
