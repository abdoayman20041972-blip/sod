package com.yugahashimoto.andcode.data.room

import android.content.SharedPreferences
import com.yugahashimoto.andcode.data.security.InMemorySharedPreferences
import com.yugahashimoto.andcode.feature.room.vault.CredentialKind
import com.yugahashimoto.andcode.feature.room.vault.FailureClass
import com.yugahashimoto.andcode.feature.room.vault.NEEDS_YOU_TTL_MILLIS
import com.yugahashimoto.andcode.feature.room.vault.NeedsYouItem
import com.yugahashimoto.andcode.feature.room.vault.VaultEntryMeta
import com.yugahashimoto.andcode.feature.room.vault.VaultIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountVaultStoreTest {
    private val preferences = InMemorySharedPreferences()
    private val store = AccountVaultStore(preferences)

    private fun meta(
        memberId: String = "m1",
        generation: Long = 1,
        providerId: String = "deepseek",
        kind: CredentialKind = CredentialKind.WEB_COOKIE,
        verifiedAt: Long? = null,
    ) = VaultEntryMeta(
        memberId = memberId,
        providerId = providerId,
        kind = kind,
        capturedAtMillis = 1_000L,
        lastVerifiedAtMillis = verifiedAt,
        generation = generation,
    )

    private fun identity(
        providerId: String = "deepseek",
        kind: CredentialKind = CredentialKind.WEB_COOKIE,
    ) = VaultIdentity(providerId, kind)

    private fun needsYou(
        memberId: String = "m1",
        whatHappened: String = "signed out",
        createdAtMillis: Long = 2_000L,
    ) = NeedsYouItem(
        memberId = memberId,
        memberName = "Member",
        failure = FailureClass.SESSION_EXPIRED,
        whatHappened = whatHappened,
        afterYouFinish = "queued send",
        createdAtMillis = createdAtMillis,
        queuedMessages = 2,
    )

    @Test
    fun credentialRoundTripsAtomically() {
        assertTrue(store.saveCredential(meta(), "secret-blob"))
        assertEquals("secret-blob", store.secretFor("m1"))
        assertEquals("deepseek", store.metaFor("m1")?.providerId)
        val state = store.entryState("m1") as VaultEntryState.Present
        assertTrue(state.hasSecret)
    }

    @Test
    fun staleWriterCannotOverwriteRotatedCredential() {
        assertTrue(store.saveCredential(meta(generation = 2), "new-secret"))
        assertFalse(store.saveCredential(meta(generation = 1), "old-secret"))
        assertFalse(store.saveCredential(meta(generation = 2), "same-generation"))
        assertEquals("new-secret", store.secretFor("m1"))
    }

    @Test
    fun blankSecretAndBlankProviderAreRefused() {
        assertFalse(store.saveCredential(meta(), ""))
        assertFalse(store.saveCredential(meta(), "   "))
        assertFalse(store.saveCredential(meta(providerId = " "), "secret"))
        assertFalse(store.saveCredential(meta(memberId = " "), "secret"))
        assertEquals(VaultEntryState.Absent, store.entryState("m1"))
    }

    @Test
    fun savedCredentialStartsUnverified() {
        // A caller carrying an old verification cannot mint READY for a
        // freshly captured or rotated credential.
        assertTrue(store.saveCredential(meta(verifiedAt = 9_000L), "secret"))
        assertNull(store.metaFor("m1")?.lastVerifiedAtMillis)
    }

    @Test
    fun markVerifiedRequiresStoredSecret() {
        assertTrue(store.enrollMeta(meta()))
        assertFalse(store.markVerified("m1", 5_000L, identity()))
        assertNull(store.metaFor("m1")?.lastVerifiedAtMillis)
        assertTrue(store.saveCredential(meta(generation = 2), "secret"))
        assertTrue(store.markVerified("m1", 5_000L, identity()))
        assertEquals(5_000L, store.metaFor("m1")?.lastVerifiedAtMillis)
    }

    @Test
    fun markVerifiedDoesNotAdvanceGeneration() {
        assertTrue(store.saveCredential(meta(generation = 3), "secret"))
        assertTrue(store.markVerified("m1", 5_000L, identity()))
        assertEquals(3L, store.metaFor("m1")?.generation)
        assertEquals(5_000L, store.metaFor("m1")?.lastVerifiedAtMillis)
        // A legitimate writer at the next generation still lands.
        assertTrue(store.saveCredential(meta(generation = 4), "rotated"))
    }

    @Test
    fun enrollMetaOnlyStartsANewEntry() {
        assertTrue(store.enrollMeta(meta()))
        assertEquals(false, (store.entryState("m1") as VaultEntryState.Present).hasSecret)
        assertFalse(store.enrollMeta(meta(generation = 2)))
        // Enrollment cannot claim a verification that has not happened.
        assertFalse(store.enrollMeta(meta(memberId = "m2", verifiedAt = 5_000L)))
        assertEquals(VaultEntryState.Absent, store.entryState("m2"))
    }

    @Test
    fun saveMetaCannotRepointIdentityOrMintVerification() {
        assertTrue(store.saveCredential(meta(), "secret"))
        // Provider, kind, and verification are identity, not editable meta.
        assertFalse(store.saveMeta(meta(generation = 2, providerId = "qwen")))
        assertFalse(store.saveMeta(meta(generation = 2, kind = CredentialKind.API_KEY)))
        assertFalse(store.saveMeta(meta(generation = 2, verifiedAt = 9_000L)))
        assertEquals("deepseek", store.metaFor("m1")?.providerId)
        assertNull(store.metaFor("m1")?.lastVerifiedAtMillis)
        // A mutable field (expiry) under a newer generation still lands.
        assertTrue(store.saveMeta(meta(generation = 2).copy(expiresAtMillis = 50_000L)))
        assertEquals(50_000L, store.metaFor("m1")?.expiresAtMillis)
        assertEquals("secret", store.secretFor("m1"))
    }

    @Test
    fun saveMetaCannotCreateAnEntry() {
        assertFalse(store.saveMeta(meta()))
        assertEquals(VaultEntryState.Absent, store.entryState("m1"))
    }

    @Test
    fun writesCommitSynchronouslyAndReportFailure() {
        val failing = CommitFailingPreferences()
        val failingStore = AccountVaultStore(failing)
        // A rotation whose commit fails is reported as failed, never as
        // saved: the provider may already have killed the old token.
        assertFalse(failingStore.saveCredential(meta(), "secret"))
        assertFalse(failingStore.enrollMeta(meta()))
        assertTrue(failing.commitAttempts > 0)
        assertEquals(0, failing.applyAttempts)
    }

    @Test
    fun removeCommitsAndReportsFailure() {
        val failing = CommitFailingPreferences()
        val failingStore = AccountVaultStore(failing)
        assertFalse(failingStore.remove("m1"))
        assertTrue(failing.commitAttempts > 0)
        assertEquals(0, failing.applyAttempts)
    }

    @Test
    fun degradedVaultRefusesSavesInsteadOfFakingSuccess() {
        val degradedStore = AccountVaultStore(InMemorySharedPreferences(), degraded = true)
        assertFalse(degradedStore.saveCredential(meta(), "secret"))
        assertFalse(degradedStore.enrollMeta(meta()))
        assertFalse(degradedStore.saveMeta(meta()))
        assertFalse(degradedStore.markVerified("m1", 5_000L, identity()))
        assertFalse(degradedStore.saveNeedsYou(needsYou()))
        assertNull(degradedStore.secretFor("m1"))
        assertNull(degradedStore.needsYouFor("m1", nowMillis = 3_000L))
        assertTrue(degradedStore.entryState("m1") is VaultEntryState.Corrupt)
    }

    @Test
    fun orphanSecretWithoutMetaIsCorruptAndNeverHandedOut() {
        preferences.edit().putString("m1:secret", "retired-token").commit()
        assertTrue(store.entryState("m1") is VaultEntryState.Corrupt)
        assertNull(store.secretFor("m1"))
        assertNull(store.metaFor("m1"))
        // A fresh writer cannot resurrect over it at generation 1...
        assertFalse(store.saveCredential(meta(generation = 1), "new-secret"))
        assertFalse(store.enrollMeta(meta()))
        // ...only removal clears the way.
        assertTrue(store.remove("m1"))
        assertEquals(VaultEntryState.Absent, store.entryState("m1"))
        assertTrue(store.saveCredential(meta(), "new-secret"))
    }

    @Test
    fun unknownKindIsCorruptNotAbsent() {
        assertTrue(store.saveCredential(meta(generation = 5), "secret"))
        preferences.edit().putString("m1:kind", "SOME_FUTURE_KIND").commit()
        assertTrue(store.entryState("m1") is VaultEntryState.Corrupt)
        assertNull(store.secretFor("m1"))
        // The generation-1 writer that used to slip past a null meta is refused.
        assertFalse(store.saveCredential(meta(generation = 1), "old-secret"))
    }

    @Test
    fun wrongTypedFieldsAreCorruptNotACrash() {
        assertTrue(store.saveCredential(meta(), "secret"))
        preferences.edit().putString("m1:generation", "five").commit()
        assertTrue(store.entryState("m1") is VaultEntryState.Corrupt)
        assertNull(store.metaFor("m1"))
    }

    @Test
    fun unreadablePreferencesAreCorruptNotACrash() {
        val throwingStore = AccountVaultStore(ThrowingPreferences())
        assertTrue(throwingStore.entryState("m1") is VaultEntryState.Corrupt)
        assertNull(throwingStore.secretFor("m1"))
        assertNull(throwingStore.needsYouFor("m1", nowMillis = 3_000L))
        assertEquals(emptySet<String>(), throwingStore.memberIds())
    }

    @Test
    fun schemaVersionIsStampedAndFutureSchemaIsRefused() {
        assertTrue(store.saveCredential(meta(), "secret"))
        assertEquals(1, preferences.getInt("__schema__:version", 0))
        preferences.edit().putInt("__schema__:version", 99).commit()
        assertTrue(store.entryState("m1") is VaultEntryState.Corrupt)
        assertFalse(store.saveCredential(meta(generation = 2), "rotated"))
        // Owner deletion still works against a newer schema.
        assertTrue(store.remove("m1"))
    }

    @Test
    fun removeDeletesSecretMetadataAndInboxItem() {
        assertTrue(store.saveCredential(meta(), "secret"))
        assertTrue(
            store.saveNeedsYou(
                NeedsYouItem(
                    memberId = "m1",
                    memberName = "Member",
                    failure = FailureClass.HUMAN_CHALLENGE,
                    whatHappened = "challenge",
                    afterYouFinish = "queued send",
                    createdAtMillis = 2_000L,
                ),
            ),
        )
        assertTrue(store.remove("m1"))
        assertNull(store.secretFor("m1"))
        assertNull(store.metaFor("m1"))
        assertNull(store.needsYouFor("m1", nowMillis = 3_000L))
        assertEquals(emptySet<String>(), store.memberIds())
    }

    @Test
    fun memberIdsEnumeratesEntriesIncludingCorruptOnes() {
        assertTrue(store.saveCredential(meta(memberId = "m1"), "secret"))
        assertTrue(store.enrollMeta(meta(memberId = "m2")))
        preferences.edit().putString("m3:secret", "orphan").commit()
        assertEquals(setOf("m1", "m2", "m3"), store.memberIds())
    }

    @Test
    fun pruneOrphansRemovesOnlyUnknownMembers() {
        assertTrue(store.saveCredential(meta(memberId = "kept"), "secret"))
        assertTrue(store.saveCredential(meta(memberId = "orphan"), "secret"))
        preferences.edit().putString("corrupt:secret", "orphan").commit()
        assertEquals(setOf("orphan", "corrupt"), store.pruneOrphans(setOf("kept")))
        assertEquals("secret", store.secretFor("kept"))
        assertNull(store.secretFor("orphan"))
        assertEquals(setOf("kept"), store.memberIds())
        assertEquals(emptySet<String>(), store.pruneOrphans(setOf("kept")))
    }

    @Test
    fun pendingCaptureIsNeverPrunedAsOrphan() {
        // Capture and prune serialize on the store lock, and a member
        // registered as mid-capture (key captured, row not yet inserted)
        // is skipped even by a prune with a pre-row snapshot — while a
        // true orphan beside it still goes.
        store.beginPendingCapture("pending")
        try {
            assertTrue(store.captureCredential("pending", identity(), "secret", 1_000L))
            assertTrue(store.saveCredential(meta(memberId = "orphan"), "secret"))
            val result = store.pruneOrphansChecked(knownMemberIds = emptySet())
            assertEquals(setOf("orphan"), result.removed)
            assertEquals("secret", store.secretFor("pending"))
        } finally {
            store.endPendingCapture("pending")
        }
        assertEquals(setOf("pending"), store.pruneOrphans(emptySet()))
        assertNull(store.secretFor("pending"))
    }

    @Test
    fun concurrentPruneCannotDeletePendingCapture() {
        // Prunes racing the capture from other threads: whichever side
        // of the lock each prune lands on, the pending key survives.
        store.beginPendingCapture("pending")
        val prunes =
            (1..8).map {
                Thread { repeat(50) { store.pruneOrphansChecked(emptySet()) } }
            }
        try {
            prunes.forEach { it.start() }
            assertTrue(store.captureCredential("pending", identity(), "secret", 1_000L))
            prunes.forEach { it.join() }
            assertEquals("secret", store.secretFor("pending"))
        } finally {
            store.endPendingCapture("pending")
        }
    }

    @Test
    fun removeAllClearsEveryNamedMember() {
        assertTrue(store.saveCredential(meta(memberId = "m1"), "secret"))
        assertTrue(store.saveCredential(meta(memberId = "m2"), "secret"))
        assertTrue(store.saveCredential(meta(memberId = "m3"), "secret"))
        assertTrue(store.removeAll(listOf("m1", "m2")))
        assertEquals(setOf("m3"), store.memberIds())
    }

    @Test
    fun needsYouRoundTripsAndClears() {
        assertTrue(store.saveNeedsYou(needsYou()))
        val item = store.needsYouFor("m1", nowMillis = 3_000L)
        assertEquals(FailureClass.SESSION_EXPIRED, item?.failure)
        assertEquals(2, item?.queuedMessages)
        assertTrue(store.clearNeedsYou("m1"))
        assertNull(store.needsYouFor("m1", nowMillis = 3_000L))
    }

    @Test
    fun needsYouTextIsRedactedBeforeItTouchesDisk() {
        assertTrue(store.saveCredential(meta(), "tok-live-1234567890abcdef"))
        assertTrue(
            store.saveNeedsYou(
                needsYou(whatHappened = "provider said token tok-live-1234567890abcdef expired"),
            ),
        )
        val stored = preferences.getString("m1:needs-what", null).orEmpty()
        assertFalse(stored.contains("tok-live-1234567890abcdef"))
        val item = store.needsYouFor("m1", nowMillis = 3_000L)
        assertFalse(item!!.whatHappened.contains("tok-live-1234567890abcdef"))
    }

    @Test
    fun expiredNeedsYouIsDroppedInsteadOfFreezingTheMember() {
        assertTrue(store.saveNeedsYou(needsYou(createdAtMillis = 2_000L)))
        assertNull(store.needsYouFor("m1", nowMillis = 2_001L + NEEDS_YOU_TTL_MILLIS))
        // And it stays gone: the stale item was cleared, not just hidden.
        assertNull(store.needsYouFor("m1", nowMillis = 3_000L))
        assertFalse(preferences.contains("m1:needs-failure"))
    }

    @Test
    fun corruptNeedsYouIsClearedNotFrozen() {
        preferences.edit()
            .putString("m1:needs-failure", "SOME_FUTURE_FAILURE")
            .putLong("m1:needs-at", 2_000L)
            .commit()
        assertNull(store.needsYouFor("m1", nowMillis = 3_000L))
        assertFalse(preferences.contains("m1:needs-failure"))
    }

    @Test
    fun markVerifiedRequiresMatchingProviderAndKind() {
        assertTrue(store.saveCredential(meta(), "secret"))
        // A reply through another provider or another kind never stamps.
        assertFalse(store.markVerified("m1", 5_000L, identity(providerId = "qwen")))
        assertFalse(store.markVerified("m1", 5_000L, identity(kind = CredentialKind.WEBVIEW_ONLY)))
        assertNull(store.metaFor("m1")?.lastVerifiedAtMillis)
        assertTrue(store.markVerified("m1", 5_000L, identity()))
        assertEquals(5_000L, store.metaFor("m1")?.lastVerifiedAtMillis)
    }

    @Suppress("DEPRECATION") // The refusing legacy overload is the point.
    @Test
    fun markVerifiedWithoutIdentityRefusesInsteadOfMintingReady() {
        assertTrue(store.saveCredential(meta(), "secret"))
        assertFalse(store.markVerified("m1", 5_000L))
        assertNull(store.metaFor("m1")?.lastVerifiedAtMillis)
    }

    @Test
    fun captureAndRetrieveAreBoundToIdentity() {
        assertTrue(store.captureCredential("m1", identity(), "secret-1", nowMillis = 1_000L))
        assertEquals("secret-1", store.secretFor("m1", identity()))
        // The same secret is never handed to another provider or kind.
        assertNull(store.secretFor("m1", identity(providerId = "qwen")))
        assertNull(store.secretFor("m1", identity(kind = CredentialKind.API_KEY)))
        // Re-capture under the same identity rotates at the next generation.
        assertTrue(store.captureCredential("m1", identity(), "secret-2", nowMillis = 2_000L))
        assertEquals("secret-2", store.secretFor("m1", identity()))
        assertEquals(2L, store.metaFor("m1")?.generation)
        assertNull(store.metaFor("m1")?.lastVerifiedAtMillis)
        // A different identity is an account change: refused until removal.
        assertFalse(store.captureCredential("m1", identity(providerId = "qwen"), "other", nowMillis = 3_000L))
        assertEquals("secret-2", store.secretFor("m1", identity()))
        assertTrue(store.remove("m1"))
        assertTrue(store.captureCredential("m1", identity(providerId = "qwen"), "other", nowMillis = 3_000L))
        assertEquals("other", store.secretFor("m1", identity(providerId = "qwen")))
    }

    @Test
    fun degradedVaultWipeIsRefusedNotFaked() {
        val degradedStore = AccountVaultStore(InMemorySharedPreferences(), degraded = true)
        // The real file may still hold the secret: no false "deleted".
        assertFalse(degradedStore.remove("m1"))
        assertFalse(degradedStore.removeAll(listOf("m1", "m2")))
        assertFalse(degradedStore.clearNeedsYou("m1"))
        val prune = degradedStore.pruneOrphansChecked(setOf("m1"))
        assertFalse(prune.succeeded)
        assertTrue(prune.enumerationFailed)
        assertEquals(emptySet<String>(), prune.removed)
    }

    @Test
    fun wipeThatCannotEnumerateAnswersFalse() {
        // Enumeration throws: unknown keys may remain, so the wipe must
        // not report success.
        val throwingStore = AccountVaultStore(ThrowingPreferences())
        assertFalse(throwingStore.remove("m1"))
        val prune = throwingStore.pruneOrphansChecked(emptySet())
        assertFalse(prune.succeeded)
        assertTrue(prune.enumerationFailed)
    }

    @Test
    fun pruneOrphansCheckedNamesFailures() {
        assertTrue(store.saveCredential(meta(memberId = "kept"), "secret"))
        assertTrue(store.saveCredential(meta(memberId = "orphan"), "secret"))
        val result = store.pruneOrphansChecked(setOf("kept"))
        assertTrue(result.succeeded)
        assertEquals(setOf("orphan"), result.removed)
        assertEquals(emptySet<String>(), result.failed)
    }

    @Test
    fun failedPrunePersistsOwnerSignalUntilSuccessfulPruneClearsIt() {
        val flaky = FlakyEnumerationPreferences()
        val flakyStore = AccountVaultStore(flaky)
        assertTrue(flakyStore.saveCredential(meta(memberId = "orphan"), "secret"))
        // Enumeration fails: the prune cannot prove anything was
        // removed, and that failure must reach the owner signal
        // instead of being swallowed by the deletion/startup caller.
        flaky.failEnumeration = true
        val failed = flakyStore.pruneOrphansChecked(emptySet())
        assertFalse(failed.succeeded)
        assertTrue(flakyStore.pruneFailedPending)
        // The flag is persisted in the vault file, so a fresh store
        // over the same preferences still reports it.
        flaky.failEnumeration = false
        assertTrue(AccountVaultStore(flaky).pruneFailedPending)
        // The next successful prune removes the orphan and clears it.
        val retried = flakyStore.pruneOrphansChecked(emptySet())
        assertTrue(retried.succeeded)
        assertEquals(setOf("orphan"), retried.removed)
        assertFalse(flakyStore.pruneFailedPending)
    }

    @Test
    fun schemaStampNeverRegressesOnWipeOrClear() {
        assertTrue(store.saveCredential(meta(), "secret"))
        assertTrue(store.saveNeedsYou(needsYou()))
        preferences.edit().putInt("__schema__:version", 99).commit()
        // Owner deletion still works against a newer schema, and the
        // stamp stays 99: overwriting it would make newer entries
        // suddenly (mis)readable by this schema.
        assertTrue(store.remove("m1"))
        assertEquals(99, preferences.getInt("__schema__:version", 0))
        assertTrue(store.clearNeedsYou("m1"))
        assertEquals(99, preferences.getInt("__schema__:version", 0))
        assertEquals(emptySet<String>(), store.memberIds())
    }

    @Test
    fun schemaKeyIsNotAMemberAndSurvivesPrune() {
        assertTrue(store.saveCredential(meta(memberId = "kept"), "secret"))
        assertEquals(setOf("kept"), store.memberIds())
        assertTrue(store.pruneOrphansChecked(setOf("kept")).succeeded)
        assertEquals(1, preferences.getInt("__schema__:version", 0))
        // Even a direct remove of the reserved id cannot delete the stamp.
        assertTrue(store.remove("__schema__"))
        assertEquals(1, preferences.getInt("__schema__:version", 0))
        assertEquals("secret", store.secretFor("kept"))
    }

    @Test
    fun reservedAndColonMemberIdsAreRefused() {
        assertFalse(store.saveCredential(meta(memberId = "__schema__"), "secret"))
        assertFalse(store.saveCredential(meta(memberId = "a:b"), "secret"))
        assertFalse(store.captureCredential("__schema__", identity(), "secret", nowMillis = 1_000L))
        assertEquals(0, preferences.getInt("__schema__:version", 0))
    }

    /** Preferences whose disk write always fails; counts commit vs apply. */
    private class CommitFailingPreferences : SharedPreferences {
        private val delegate = InMemorySharedPreferences()
        var commitAttempts = 0
        var applyAttempts = 0

        override fun getAll(): MutableMap<String, *> = delegate.all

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

        override fun edit(): SharedPreferences.Editor = FailingEditor(delegate.edit())

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class FailingEditor(
            private val editor: SharedPreferences.Editor,
        ) : SharedPreferences.Editor {
            override fun putString(
                key: String?,
                value: String?,
            ): SharedPreferences.Editor = apply { editor.putString(key, value) }

            override fun putStringSet(
                key: String?,
                values: MutableSet<String>?,
            ): SharedPreferences.Editor = apply { editor.putStringSet(key, values) }

            override fun putInt(
                key: String?,
                value: Int,
            ): SharedPreferences.Editor = apply { editor.putInt(key, value) }

            override fun putLong(
                key: String?,
                value: Long,
            ): SharedPreferences.Editor = apply { editor.putLong(key, value) }

            override fun putFloat(
                key: String?,
                value: Float,
            ): SharedPreferences.Editor = apply { editor.putFloat(key, value) }

            override fun putBoolean(
                key: String?,
                value: Boolean,
            ): SharedPreferences.Editor = apply { editor.putBoolean(key, value) }

            override fun remove(key: String?): SharedPreferences.Editor = apply { editor.remove(key) }

            override fun clear(): SharedPreferences.Editor = apply { editor.clear() }

            override fun commit(): Boolean {
                commitAttempts++
                return false
            }

            override fun apply() {
                applyAttempts++
            }
        }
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

    /** Preferences that throw on every read, like an undecryptable value. */
    private class ThrowingPreferences : SharedPreferences {
        private fun fail(): Nothing = error("undecryptable")

        override fun getAll(): MutableMap<String, *> = fail()

        override fun getString(
            key: String?,
            defValue: String?,
        ): String? = fail()

        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? = fail()

        override fun getInt(
            key: String?,
            defValue: Int,
        ): Int = fail()

        override fun getLong(
            key: String?,
            defValue: Long,
        ): Long = fail()

        override fun getFloat(
            key: String?,
            defValue: Float,
        ): Float = fail()

        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ): Boolean = fail()

        override fun contains(key: String?): Boolean = fail()

        override fun edit(): SharedPreferences.Editor = InMemorySharedPreferences().edit()

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
