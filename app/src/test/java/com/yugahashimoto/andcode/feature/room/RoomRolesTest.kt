package com.yugahashimoto.andcode.feature.room

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RoomRolesTest {
    private fun member(
        role: String,
        leader: Boolean = false,
        toolId: String = "opencode",
    ) = RoomMember(
        id = "id-1",
        displayName = "member",
        mentionSlug = "member",
        role = role,
        accountProfileId = "acct-1",
        toolId = toolId,
        isLeader = leader,
    )

    @Test
    fun `preset roles have stable ids and prompts`() {
        assertEquals(
            listOf(
                "coordinator",
                "planner",
                "architect",
                "implementer",
                "code-reviewer",
                "ui-reviewer",
                "reviewer",
                "auditor",
                "tester",
                "debugger",
                "security",
                "researcher",
                "writer",
                "translator",
                "ui-designer",
                "devops",
                "data",
            ),
            RoomRoles.all.map { it.id },
        )
        assertTrue(RoomRoles.all.all { it.englishLabel.isNotBlank() })
        assertTrue(RoomRoles.all.all { it.arabicLabel.isNotBlank() })
        assertTrue(RoomRoles.all.all { it.prompt.isNotBlank() })
    }

    @Test
    fun `role prompt matches stored english and arabic labels`() {
        for (role in RoomRoles.all) {
            assertTrue(
                "english label for ${role.id}",
                RoomRoles.rolePrompt(role.englishLabel)?.contains(role.prompt) == true,
            )
            assertTrue(
                "arabic label for ${role.id}",
                RoomRoles.rolePrompt(role.arabicLabel)?.contains(role.prompt) == true,
            )
            assertEquals(listOf(role.id), RoomRoles.rolesFor(role.englishLabel).map { it.id })
            assertEquals(listOf(role.id), RoomRoles.rolesFor(role.arabicLabel).map { it.id })
        }
    }

    @Test
    fun `longer reviewer labels win over plain reviewer`() {
        assertEquals(listOf("code-reviewer"), RoomRoles.rolesFor("Code reviewer").map { it.id })
        assertEquals(listOf("code-reviewer"), RoomRoles.rolesFor("مراجع كود").map { it.id })
        assertEquals(listOf("ui-reviewer"), RoomRoles.rolesFor("UI reviewer").map { it.id })
        assertEquals(listOf("ui-reviewer"), RoomRoles.rolesFor("مراجع واجهات").map { it.id })
        assertEquals(listOf("reviewer"), RoomRoles.rolesFor("مراجع").map { it.id })
    }

    @Test
    fun `several stored roles combine in text order`() {
        val english = RoomRoles.rolePrompt("Implementer, Code reviewer")
        assertTrue(english != null && english.indexOf("Implementer:") < english.indexOf("Code reviewer:"))
        val arabic = RoomRoles.rolesFor("منسّق، منفّذ")
        assertEquals(listOf("coordinator", "implementer"), arabic.map { it.id })
    }

    @Test
    fun `free text role gets no preset prompt`() {
        assertNull(RoomRoles.rolePrompt("صاحب الموقع"))
        assertNull(RoomRoles.rolePrompt("role of a"))
        assertNull(RoomRoles.rolePrompt(""))
    }

    @Test
    fun `coordinator is leader or coordinator or planner role`() {
        assertTrue(RoomRoles.isCoordinator(member("anything", leader = true)))
        assertTrue(RoomRoles.isCoordinator(member("Coordinator")))
        assertTrue(RoomRoles.isCoordinator(member("Planner")))
        assertTrue(RoomRoles.isCoordinator(member("منسّق")))
        assertTrue(RoomRoles.isCoordinator(member("مخطط")))
        assertFalse(RoomRoles.isCoordinator(member("Implementer")))
        assertFalse(RoomRoles.isCoordinator(member("مراجع كود")))
    }

    @Test
    fun `packet prompt gives leader coordinator instructions but never to external`() {
        val leaderPrompt = RoomRoles.promptFor(member("منفذ", leader = true))
        assertTrue(leaderPrompt != null && leaderPrompt.startsWith("Coordinator:"))
        assertTrue(leaderPrompt?.contains("Implementer:") == true)

        assertNull(RoomRoles.promptFor(member("Coordinator", leader = true, toolId = "external:muse")))
    }

    @Test
    fun `policy limits default to unlimited and reject negatives`() {
        assertEquals(0, RoomPolicy().maxHops)
        assertEquals(0, RoomPolicy().maxTurnsPerUserMessage)
        RoomPolicy(maxHops = 0, maxTurnsPerUserMessage = 0)
        RoomPolicy(maxHops = 3, maxTurnsPerUserMessage = 6)
        try {
            RoomPolicy(maxHops = -1)
            fail("negative maxHops must be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message?.contains("maxHops") == true)
        }
        try {
            RoomPolicy(maxTurnsPerUserMessage = -1)
            fail("negative maxTurnsPerUserMessage must be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message?.contains("maxTurnsPerUserMessage") == true)
        }
    }

    @Test
    fun `legacy localized labels are recognized in every locale`() {
        // Stored chip labels from before stable ids, one per locale family.
        assertEquals(listOf("coordinator"), RoomRoles.rolesFor("Coordinateur").map { it.id })
        assertEquals(listOf("coordinator"), RoomRoles.rolesFor("Координатор").map { it.id })
        assertEquals(listOf("coordinator"), RoomRoles.rolesFor("协调员").map { it.id })
        assertEquals(listOf("coordinator"), RoomRoles.rolesFor("هماهنگ‌کننده").map { it.id })
        assertEquals(listOf("planner"), RoomRoles.rolesFor("Planlayıcı").map { it.id })
        assertEquals(listOf("code-reviewer"), RoomRoles.rolesFor("Revisor de código").map { it.id })
        assertEquals(listOf("ui-reviewer"), RoomRoles.rolesFor("مراجع واجهة").map { it.id })
        assertTrue(RoomRoles.isCoordinator(member("Coordenador")))
        // Stable ids stored by the current setup screen.
        assertEquals(
            listOf("coordinator", "code-reviewer"),
            RoomRoles.rolesFor("coordinator, code-reviewer").map { it.id },
        )
    }

    @Test
    fun `free text containing a preset word names no preset`() {
        assertTrue(RoomRoles.rolesFor("مساعد منسق المشروع").isEmpty())
        assertTrue(RoomRoles.rolesFor("منسق المشروع").isEmpty())
        assertTrue(RoomRoles.rolesFor("assistant to the coordinator").isEmpty())
        assertFalse(RoomRoles.isCoordinator(member("مساعد المنسق")))
        assertNull(RoomRoles.rolePrompt("مراجع كود المشروع"))
        // An exact segment beside free text still names its preset.
        assertEquals(listOf("coordinator"), RoomRoles.rolesFor("منسق، مساعد").map { it.id })
    }

    @Test
    fun `stored roles round trip as stable ids with free text kept`() {
        val stored = joinMemberRoles(listOf("coordinator", "code-reviewer"), "صاحب الموقع")
        assertEquals("coordinator, code-reviewer, صاحب الموقع", stored)
        val (selected, custom) = splitMemberRoles(stored)
        assertEquals(setOf("coordinator", "code-reviewer"), selected)
        assertEquals("صاحب الموقع", custom)
        // Legacy localized storage splits to the same ids.
        val (legacySelected, legacyCustom) = splitMemberRoles("Coordinateur, مساعد منسق")
        assertEquals(setOf("coordinator"), legacySelected)
        assertEquals("مساعد منسق", legacyCustom)
    }
}
