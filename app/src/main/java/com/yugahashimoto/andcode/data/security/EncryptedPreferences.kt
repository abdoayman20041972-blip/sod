package com.yugahashimoto.andcode.data.security

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.yugahashimoto.andcode.core.security.SecretRedaction
import java.security.KeyStore

/**
 * Opens the app's encrypted preference files without ever failing the caller.
 *
 * See [openWithRecovery] for why this must not throw and [RecoveringOpener] for what is remembered
 * between calls. This object is only the Android side: the Keystore and file operations.
 *
 * Two doors, deliberately different:
 * - [open] is the historical one for settings-like files: on total
 *   failure it answers an in-memory fallback so the app stays usable.
 * - [openChecked] is for stores holding secrets. It reports the failure
 *   explicitly as [Handle.degraded] so the caller can refuse to save
 *   instead of reporting a success that dies with the process, and it
 *   takes a dedicated master-key alias: recovery of a secret store may
 *   discard its own key, never the shared default key every other
 *   encrypted file depends on — and recovery of those files, which may
 *   discard the shared key, can never make the secret store
 *   undecryptable. Each alias gets its own [RecoveringOpener], so "some
 *   other file opened fine" never blocks repairing this file's own key.
 */
object EncryptedPreferences {
    private const val TAG = "EncryptedPreferences"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"

    /** An opened encrypted file, with the failure made explicit instead of hidden. */
    data class Handle(
        val preferences: SharedPreferences,
        /** True when encryption could not be opened and [preferences] is only in memory. */
        val degraded: Boolean,
    )

    private val opener =
        RecoveringOpener<SharedPreferences> { name ->
            Log.e(TAG, "Encrypted preferences '$name' are unavailable; settings will not be saved")
            InMemorySharedPreferences()
        }

    /** One opener per dedicated master-key alias; see the class doc. */
    private val aliasedOpeners = HashMap<String, RecoveringOpener<SharedPreferences>>()

    /** Returns the encrypted preferences [name], or an [InMemorySharedPreferences] if none can be had. */
    fun open(
        context: Context,
        name: String,
    ): SharedPreferences =
        opener.open(
            name = name,
            create = { create(context, name, masterKeyAlias = null) },
            discardStoredPreferences = { context.deleteSharedPreferences(name) },
            discardMasterKey = { deleteMasterKey(MasterKey.DEFAULT_MASTER_KEY_ALIAS) },
        )

    /**
     * Opens [name] under its own master key [masterKeyAlias] and reports
     * degradation explicitly. Callers holding secrets must check
     * [Handle.degraded] and refuse to save when it is true: the fallback
     * preferences are memory-only, so a "saved" secret would vanish with
     * the process while the caller believes it persisted.
     */
    fun openChecked(
        context: Context,
        name: String,
        masterKeyAlias: String,
    ): Handle {
        val aliasedOpener =
            synchronized(aliasedOpeners) {
                aliasedOpeners.getOrPut(masterKeyAlias) {
                    RecoveringOpener { fallbackName ->
                        Log.e(TAG, "Encrypted preferences '$fallbackName' are unavailable; secrets will not be saved")
                        InMemorySharedPreferences()
                    }
                }
            }
        val preferences =
            aliasedOpener.open(
                name = name,
                create = { create(context, name, masterKeyAlias) },
                discardStoredPreferences = { context.deleteSharedPreferences(name) },
                // Only this store's own key is ever discarded here; the
                // shared default key other files depend on is untouched.
                discardMasterKey = { deleteMasterKey(masterKeyAlias) },
            )
        // InMemorySharedPreferences is only ever the recovery fallback,
        // so its presence is exactly the degraded signal.
        return Handle(preferences = preferences, degraded = preferences is InMemorySharedPreferences)
    }

    private fun create(
        context: Context,
        name: String,
        masterKeyAlias: String?,
    ): SharedPreferences =
        try {
            // Building the master key is part of opening: it is where Keystore key generation fails.
            val masterKeyBuilder =
                if (masterKeyAlias == null) {
                    MasterKey.Builder(context)
                } else {
                    MasterKey.Builder(context, masterKeyAlias)
                }
            EncryptedSharedPreferences.create(
                context,
                name,
                masterKeyBuilder.setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        } catch (error: Exception) {
            Log.w(TAG, SecretRedaction.logMessage("Encrypted preferences '$name' failed to open", error))
            throw error
        }

    private fun deleteMasterKey(alias: String) {
        Log.w(TAG, "Discarding the unusable master key so a new one can be created")
        KeyStore.getInstance(ANDROID_KEYSTORE)
            .apply { load(null) }
            .deleteEntry(alias)
    }
}
