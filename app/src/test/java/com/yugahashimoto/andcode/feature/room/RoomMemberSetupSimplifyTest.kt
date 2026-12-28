package com.yugahashimoto.andcode.feature.room

import com.yugahashimoto.andcode.data.room.AccountProfileEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The simple setup screen's pure decisions (owner final order 2026-12-25):
 * room name, provider, account by the name the owner wrote, function
 * (preset roles multi-select plus a free function), model. The mention
 * name derives automatically and a new profile is named after the room.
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
    fun `writing a new account name creates the account named after the room`() {
        val profiles = listOf(profile("p1", "الحساب الأول"))
        assertEquals(
            ProfileChoice.New("غرفة التطوير", AUTO_PROFILE_SOURCE_LABEL),
            resolveAccountChoice(
                "حساب جديد",
                "opencode",
                profiles,
                newProfileName = "غرفة التطوير",
            ),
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
    fun `confirm needs only the room name when creating and an account name`() {
        assertTrue(canConfirmMemberSetup("غرفة", "الحساب الأول", roomNameRequired = true))
        assertFalse(canConfirmMemberSetup("", "الحساب الأول", roomNameRequired = true))
        assertFalse(canConfirmMemberSetup("غرفة", " ", roomNameRequired = true))
        // Adding or editing: the room already has its name.
        assertTrue(canConfirmMemberSetup("غرفة", "حساب جديد", roomNameRequired = false))
        assertFalse(canConfirmMemberSetup("غرفة", "", roomNameRequired = false))
    }

    @Test
    fun `plan build choice starts from the saved permission`() {
        assertEquals(
            MemberPermission.READ_ONLY,
            initialMemberPermission(MemberPermission.READ_ONLY.name),
        )
        assertEquals(
            MemberPermission.WRITE_WITH_APPROVAL,
            initialMemberPermission(MemberPermission.WRITE_WITH_APPROVAL.name),
        )
        // A new member starts on build; an unknown saved value never locks
        // the member into plan with no way back.
        assertEquals(MemberPermission.WRITE_WITH_APPROVAL, initialMemberPermission(null))
        assertEquals(MemberPermission.WRITE_WITH_APPROVAL, initialMemberPermission("bogus"))
    }

    @Test
    fun `mention name derives automatically and stays unique`() {
        assertEquals("الحساب-الأول", deriveMentionSlug("الحساب الأول"))
        assertEquals("ali-1", deriveMentionSlug(" Ali 1 "))
        assertEquals("member", deriveMentionSlug("!!!"))
        assertEquals("member", deriveMentionSlug("all"))
        assertEquals(
            "الحساب-الأول-2",
            deriveMentionSlug("الحساب الأول", takenSlugs = listOf("الحساب-الأول")),
        )
        assertEquals("ali-3", deriveMentionSlug("ali", takenSlugs = listOf("Ali", "ali-2")))
    }

    @Test
    fun `roles join preset ids and the free function and split back`() {
        assertEquals(
            "reviewer, implementer, مسؤول النشر",
            joinMemberRoles(listOf("reviewer", "implementer"), " مسؤول النشر "),
        )
        assertEquals("", joinMemberRoles(emptyList(), ""))
        val (selected, custom) = splitMemberRoles("reviewer، implementer, مسؤول النشر")
        assertEquals(setOf("reviewer", "implementer"), selected)
        assertEquals("مسؤول النشر", custom)
        // Legacy stored localized labels split to the same stable ids.
        val (legacy, legacyCustom) = splitMemberRoles("مراجع، منفذ, مسؤول النشر")
        assertEquals(setOf("reviewer", "implementer"), legacy)
        assertEquals("مسؤول النشر", legacyCustom)
        val (none, freeOnly) = splitMemberRoles("وظيفة حرة")
        assertTrue(none.isEmpty())
        assertEquals("وظيفة حرة", freeOnly)
    }
}
