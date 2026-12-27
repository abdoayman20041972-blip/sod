package com.yugahashimoto.andcode.data.security

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.yugahashimoto.andcode.core.security.SecretRedaction
import java.io.File
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicBoolean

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
 *   takes a dedicated master-key alias: recovery of those other files,
 *   which may discard the shared key, can never make the secret store
 *   undecryptable. Each alias gets its own [RecoveringOpener], so "some
 *   other file opened fine" never blocks repairing this file's own key.
 *   Recovery here NEVER silently deletes: an unopenable secret file is
 *   moved aside to a quarantined copy ([Handle.quarantined]) and its
 *   master key is kept, so the stored secrets are preserved for repair
 *   instead of vanishing while members quietly look never-enrolled. If
 *   even a fresh file cannot be opened under the kept key, the handle
 *   is [Handle.degraded] — explicit, with the quarantined copy intact.
 */
object EncryptedPreferences {
    private const val TAG = "EncryptedPreferences"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"

    /** An opened encrypted file, with the failure made explicit instead of hidden. */
    data class Handle(
        val preferences: SharedPreferences,
        /** True when encryption could not be opened and [preferences] is only in memory. */
        val degraded: Boolean,
        /**
         * True when a quarantined copy of this file exists: recovery
         * moved the unopenable file aside instead of deleting it, in
         * this open or an earlier one. The secrets in that copy still
         * exist on disk under the kept master key; the fresh file
         * behind [preferences] starts empty, and the caller must not
         * present that as "nothing was ever stored". Reporting only
         * the open that moved the file would go silent again on the
         * next launch — before the owner ever saw it — so an existing
         * copy keeps reporting until it is repaired or removed.
         */
        val quarantined: Boolean = false,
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
        val quarantined = AtomicBoolean(false)
        val preferences =
            aliasedOpener.open(
                name = name,
                create = { create(context, name, masterKeyAlias) },
                // Never delete a secret store silently: move the
                // unopenable file aside to a quarantined copy. If the
                // move itself fails the file stays where it is, the next
                // open attempt fails the same way, and the handle comes
                // back degraded with the original intact.
                discardStoredPreferences = {
                    val moved = quarantinePreferencesFile(sharedPreferencesFile(context, name))
                    if (moved != null) {
                        quarantined.set(true)
                        Log.w(TAG, "Quarantined unopenable encrypted preferences '$name' as '${moved.name}'")
                    }
                },
                // The master key is kept: discarding it would make the
                // quarantined copy permanently undecryptable — the same
                // silent destruction as deleting the file, one step
                // removed. A key that cannot open even a fresh file
                // leaves the store explicitly degraded instead.
                discardMasterKey = {
                    Log.w(TAG, "Keeping the master key for '$name' so its quarantined copy stays recoverable")
                },
            )
        // InMemorySharedPreferences is only ever the recovery fallback,
        // so its presence is exactly the degraded signal. Quarantine
        // also reports a copy left by an earlier open: the owner signal
        // must survive a restart, not just the launch that moved it.
        return Handle(
            preferences = preferences,
            degraded = preferences is InMemorySharedPreferences,
            quarantined = quarantined.get() || hasQuarantinedCopy(sharedPreferencesFile(context, name)),
        )
    }

    /** The on-disk file behind shared preferences [name]. */
    private fun sharedPreferencesFile(
        context: Context,
        name: String,
    ): File = File(File(context.applicationInfo.dataDir, "shared_prefs"), "$name.xml")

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

/**
 * Moves an unopenable encrypted-preferences [file] aside to a quarantined
 * copy beside it (`<name>.quarantined-<millis>.xml`, suffixed further on
 * collision) and returns the copy, or null when there is no file or the
 * move fails. The original is never deleted and never overwritten: on
 * failure it stays exactly where it was, so recovery can fail loudly
 * (degraded) instead of destroying stored secrets silently.
 */
internal fun quarantinePreferencesFile(
    file: File,
    nowMillis: Long = System.currentTimeMillis(),
): File? {
    if (!file.isFile) return null
    val base = file.name.removeSuffix(".xml")
    var candidate = File(file.parentFile, "$base.quarantined-$nowMillis.xml")
    var suffix = 1
    while (candidate.exists()) {
        candidate = File(file.parentFile, "$base.quarantined-$nowMillis-${suffix++}.xml")
    }
    return if (file.renameTo(candidate)) candidate else null
}

/**
 * True when a quarantined copy of [file] (`<name>.quarantined-*.xml`,
 * as [quarantinePreferencesFile] names it) sits beside it. Only this
 * file's own copies count — another preferences file's quarantine is
 * that file's signal, not this one's — and an unlistable directory
 * answers false rather than throwing into the open path; the move in
 * the current open is still reported by the caller.
 */
internal fun hasQuarantinedCopy(file: File): Boolean {
    val parent = file.parentFile ?: return false
    val prefix = file.name.removeSuffix(".xml") + ".quarantined-"
    val siblings =
        try {
            parent.listFiles()
        } catch (_: Exception) {
            null
        } ?: return false
    return siblings.any { it.isFile && it.name.startsWith(prefix) && it.name.endsWith(".xml") }
}
