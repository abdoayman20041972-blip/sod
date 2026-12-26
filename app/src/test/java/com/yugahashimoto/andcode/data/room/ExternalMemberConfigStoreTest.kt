package com.yugahashimoto.andcode.data.room

import com.yugahashimoto.andcode.data.security.InMemorySharedPreferences
import com.yugahashimoto.andcode.feature.room.ExternalMemberConfig
import com.yugahashimoto.andcode.feature.room.ExternalPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * External setup storage: removal on member/room deletion or account
 * change must erase the Telegram API credentials too, and only for the
 * profile being removed.
 */
class ExternalMemberConfigStoreTest {
    @Test
    fun removeErasesSetupAndCredentialsForThatProfileOnly() {
        val store = ExternalMemberConfigStore(InMemorySharedPreferences())
        store.save(
            ExternalMemberConfig(
                profileId = "profile-1",
                preset = ExternalPreset.INSTINCT,
                endpoint = "instinct_telegram_bot",
                telegramApiId = "12345",
                telegramApiHash = "hash-1",
            ),
        )
        store.save(
            ExternalMemberConfig(
                profileId = "profile-2",
                preset = ExternalPreset.MUSE,
                endpoint = "/usr/local/bin/mused",
            ),
        )

        assertTrue(store.remove("profile-1"))

        assertNull(store.load("profile-1"))
        assertEquals("/usr/local/bin/mused", store.load("profile-2")?.endpoint)
        // Removing again (retry after a partial cleanup) still succeeds.
        assertTrue(store.remove("profile-1"))
    }
}
