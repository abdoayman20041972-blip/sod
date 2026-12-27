package com.yugahashimoto.andcode.feature.room

import android.content.SharedPreferences
import com.yugahashimoto.andcode.data.room.AccountVaultStore
import com.yugahashimoto.andcode.data.security.InMemorySharedPreferences
import com.yugahashimoto.andcode.feature.room.vault.CredentialKind
import com.yugahashimoto.andcode.feature.room.vault.VaultEntryMeta
import com.yugahashimoto.andcode.feature.room.vault.VaultOwnerSignal
import com.yugahashimoto.andcode.feature.room.vault.vaultOwnerSignalFor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * A prune that fails during a member/room deletion must reach the
 * owner banner in the same session: the deletion sequence the
 * ViewModel runs refreshes the vault signal after the deletion,
 * before the result reaches the caller, instead of leaving the
 * persisted prune-failure flag for the next process start to show.
 */
class RoomViewModelVaultSignalTest {
    @Test
    fun failedPruneDuringDeletionShowsCleanupFailedInSameSession() =
        runBlocking {
            val preferences = FlakyEnumerationPreferences()
            val vault = AccountVaultStore(preferences)
            assertTrue(
                vault.saveCredential(
                    VaultEntryMeta(
                        memberId = "orphan-from-old-deletion",
                        providerId = "deepseek",
                        kind = CredentialKind.WEB_COOKIE,
                        capturedAtMillis = 1_000L,
                    ),
                    "secret",
                ),
            )
            // The banner state the rooms surface holds, starting clean.
            val signal = MutableStateFlow(VaultOwnerSignal.NONE)
            val refresh = {
                signal.value =
                    vaultOwnerSignalFor(
                        quarantined = vault.recoveredQuarantine,
                        degraded = vault.degraded,
                        cleanupFailed = vault.pruneFailedPending,
                    )
            }

            // The deletion's backstop prune cannot enumerate the vault,
            // so it fails and persists the owner signal.
            preferences.failEnumeration = true
            val deleted =
                deleteThenRefreshVaultSignal(
                    delete = {
                        vault.pruneOrphansChecked(emptySet())
                        true
                    },
                    refreshVaultSignal = refresh,
                )

            assertTrue(deleted)
            // Same session, no restart and no new ViewModel: the
            // banner already carries the cleanup failure.
            assertEquals(VaultOwnerSignal.CLEANUP_FAILED, signal.value)
        }

    @Test
    fun refreshRunsEvenWhenDeletionThrows() =
        runBlocking {
            var refreshed = false
            try {
                deleteThenRefreshVaultSignal(
                    delete = { error("deletion blew up") },
                    refreshVaultSignal = { refreshed = true },
                )
                fail("the deletion failure must propagate")
            } catch (expected: IllegalStateException) {
                assertEquals("deletion blew up", expected.message)
            }
            assertTrue("the owner signal is refreshed either way", refreshed)
        }

    /** Delegates to memory, but enumeration throws while [failEnumeration]. */
    private class FlakyEnumerationPreferences : SharedPreferences {
        private val delegate = InMemorySharedPreferences()
        var failEnumeration = false

        override fun getAll(): MutableMap<String, *> = if (failEnumeration) error("enumeration failed") else delegate.all

        override fun getString(
            key: String?,
            defValue: String?,
        ): String? = delegate.getString(key, defValue)

        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? = delegate.getStringSet(key, defValues)

        override fun getInt(
            key: String?,
            defValue: Int,
        ): Int = delegate.getInt(key, defValue)

        override fun getLong(
            key: String?,
            defValue: Long,
        ): Long = delegate.getLong(key, defValue)

        override fun getFloat(
            key: String?,
            defValue: Float,
        ): Float = delegate.getFloat(key, defValue)

        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ): Boolean = delegate.getBoolean(key, defValue)

        override fun contains(key: String?): Boolean = delegate.contains(key)

        override fun edit(): SharedPreferences.Editor = delegate.edit()

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
