package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.data.room.AccountProfileEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The simple setup screen's pure decisions (owner order 2026-12-25):
 * provider, account by the name the owner wrote, mention name as the
 * member's name, preset roles multi-select plus a free function.
 */
class RoomMemberSetupSimplifyTest {
    private fun profile(
        id: String,
        displayName: String,
        toolId: String = "opencode",
    ): AccountProfileEntity =
        AccountProfileEntity(
            id = id,
            displayName = displayName,
            toolId = toolId,
            configDirRef = "home:$toolId:$id",
            sourceLabel = "label-$id",
        )

    @Test
    fun `writing an existing account name reuses that account`() {
        val profiles =
            listOf(
                profile("p1", "الحساب الأول"),
                profile("p2", "الحساب الثاني"),
                profile("p3", "الحساب الأول", toolId = "codex"),
            )
        assertEquals(
            ProfileChoice.Existing("p2", "الحساب الثاني", "label-p2"),
            resolveAccountChoice(" الحساب الثاني ", "opencode", profiles),
        )
        // The same name under another provider is that provider's account.
        assertEquals(
            ProfileChoice.Existing("p3", "الحساب الأول", "label-p3"),
            resolveAccountChoice("الحساب الأول", "codex", profiles),
        )
    }

    @Test
    fun `writing a new account name creates the account`() {
        val profiles = listOf(profile("p1", "الحساب الأول"))
        assertEquals(
            ProfileChoice.New("حساب جديد", AUTO_PROFILE_SOURCE_LABEL),
            resolveAccountChoice("حساب جديد", "opencode", profiles),
        )
        assertNull(resolveAccountChoice("  ", "opencode", profiles))
    }

    @Test
    fun `repeated account names keep the member current account on edit`() {
        val profiles =
            listOf(
                profile("p1", "حسابي"),
                profile("p2", "حسابي"),
            )
        assertEquals(
            ProfileChoice.Existing("p2", "حسابي", "label-p2"),
            resolveAccountChoice("حسابي", "opencode", profiles, currentProfileId = "p2"),
        )
    }

    @Test
    fun `confirm needs only a mention name and an account name`() {
        assertTrue(canConfirmMemberSetup("منفذ", "الحساب الأول"))
        assertTrue(canConfirmMemberSetup("ali-1", "حساب جديد", takenSlugs = listOf("sara")))
        assertFalse(canConfirmMemberSetup("", "الحساب الأول"))
        assertFalse(canConfirmMemberSetup("has space", "الحساب الأول"))
        assertFalse(canConfirmMemberSetup("all", "الحساب الأول"))
        assertFalse(canConfirmMemberSetup("Ali", "الحساب الأول", takenSlugs = listOf("ali")))
        assertFalse(canConfirmMemberSetup("منفذ", " "))
    }

    @Test
    fun `roles join presets and the free function and split back`() {
        val presets = listOf("مراجع", "مخطط", "منفذ")
        assertEquals(
            "مراجع, منفذ, مسؤول النشر",
            joinMemberRoles(listOf("مراجع", "منفذ"), " مسؤول النشر "),
        )
        assertEquals("", joinMemberRoles(emptyList(), ""))
        val (selected, custom) = splitMemberRoles("مراجع، منفذ, مسؤول النشر", presets)
        assertEquals(setOf("مراجع", "منفذ"), selected)
        assertEquals("مسؤول النشر", custom)
        val (none, freeOnly) = splitMemberRoles("وظيفة حرة", presets)
        assertTrue(none.isEmpty())
        assertEquals("وظيفة حرة", freeOnly)
    }
}
