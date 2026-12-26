package com.yugahashimoto.andcode.data.room

import com.yugahashimoto.andcode.data.security.InMemorySharedPreferences
import com.yugahashimoto.andcode.feature.room.vault.CredentialKind
import com.yugahashimoto.andcode.feature.room.vault.FailureClass
import com.yugahashimoto.andcode.feature.room.vault.NeedsYouItem
import com.yugahashimoto.andcode.feature.room.vault.VaultEntryMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountVaultStoreTest {
    private val store = AccountVaultStore(InMemorySharedPreferences())

    private fun meta(generation: Long = 1) =
        VaultEntryMeta(
            memberId = "m1",
            providerId = "deepseek",
            kind = CredentialKind.WEB_COOKIE,
            capturedAtMillis = 1_000L,
            generation = generation,
        )

    @Test
    fun credentialRoundTripsAtomically() {
        assertTrue(store.saveCredential(meta(), "secret-blob"))
        assertEquals("secret-blob", store.secretFor("m1"))
        assertEquals("deepseek", store.metaFor("m1")?.providerId)
    }

    @Test
    fun staleWriterCannotOverwriteRotatedCredential() {
        assertTrue(store.saveCredential(meta(generation = 2), "new-secret"))
        assertFalse(store.saveCredential(meta(generation = 1), "old-secret"))
        assertFalse(store.saveCredential(meta(generation = 2), "same-generation"))
        assertEquals("new-secret", store.secretFor("m1"))
    }

    @Test
    fun markVerifiedDoesNotAdvanceGeneration() {
        assertTrue(store.saveCredential(meta(generation = 3), "secret"))
        assertTrue(store.markVerified("m1", 5_000L))
        assertEquals(3L, store.metaFor("m1")?.generation)
        assertEquals(5_000L, store.metaFor("m1")?.lastVerifiedAtMillis)
        // A legitimate writer at the next generation still lands.
        assertTrue(store.saveCredential(meta(generation = 4), "rotated"))
    }

    @Test
    fun removeDeletesSecretMetadataAndInboxItem() {
        assertTrue(store.saveCredential(meta(), "secret"))
        store.saveNeedsYou(
            NeedsYouItem(
                memberId = "m1",
                memberName = "Member",
                failure = FailureClass.HUMAN_CHALLENGE,
                whatHappened = "challenge",
                afterYouFinish = "queued send",
                createdAtMillis = 2_000L,
            ),
        )
        store.remove("m1")
        assertNull(store.secretFor("m1"))
        assertNull(store.metaFor("m1"))
        assertNull(store.needsYouFor("m1"))
    }

    @Test
    fun needsYouRoundTripsAndClears() {
        store.saveNeedsYou(
            NeedsYouItem(
                memberId = "m1",
                memberName = "Member",
                failure = FailureClass.SESSION_EXPIRED,
                whatHappened = "signed out",
                afterYouFinish = "queued send",
                createdAtMillis = 2_000L,
                queuedMessages = 2,
            ),
        )
        val item = store.needsYouFor("m1")
        assertEquals(FailureClass.SESSION_EXPIRED, item?.failure)
        assertEquals(2, item?.queuedMessages)
        store.clearNeedsYou("m1")
        assertNull(store.needsYouFor("m1"))
    }
}
