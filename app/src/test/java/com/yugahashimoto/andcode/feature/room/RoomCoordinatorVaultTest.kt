package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.data.room.AccountVaultStore
import com.yugahashimoto.andcode.data.security.InMemorySharedPreferences
import com.yugahashimoto.andcode.feature.room.vault.CredentialKind
import com.yugahashimoto.andcode.feature.room.vault.VaultEntryMeta
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Vault cleanup on whole-room deletion: the room's members' secrets are
 * removed with the room, and secrets orphaned by older deletions are
 * pruned, while other rooms' members keep theirs.
 */
class RoomCoordinatorVaultTest {
    private val vault = AccountVaultStore(InMemorySharedPreferences())

    private fun save(memberId: String) {
        assertTrue(
            vault.saveCredential(
                VaultEntryMeta(
                    memberId = memberId,
                    providerId = "deepseek",
                    kind = CredentialKind.WEB_COOKIE,
                    capturedAtMillis = 1_000L,
                ),
                "secret-$memberId",
            ),
        )
    }

    @Test
    fun deletingRoomRemovesItsMembersSecretsAndPrunesOrphans() =
        runBlocking {
            save("room-member-1")
            save("room-member-2")
            save("other-room-member")
            save("orphan-from-old-deletion")
            val order = mutableListOf<String>()

            deleteRoomAndVault(
                memberIds = {
                    order += "read-member-ids"
                    listOf("room-member-1", "room-member-2")
                },
                deleteRoom = { order += "delete-room" },
                remainingMemberIds = { setOf("other-room-member") },
                vault = vault,
            )

            // Ids are read before the rows go, or there would be no way
            // to know whose secrets to remove.
            assertEquals(listOf("read-member-ids", "delete-room"), order)
            assertNull(vault.secretFor("room-member-1"))
            assertNull(vault.secretFor("room-member-2"))
            assertNull(vault.secretFor("orphan-from-old-deletion"))
            assertEquals("secret-other-room-member", vault.secretFor("other-room-member"))
            assertEquals(setOf("other-room-member"), vault.memberIds())
        }
}
