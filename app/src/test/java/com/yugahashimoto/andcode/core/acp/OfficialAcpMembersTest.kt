package com.yugahashimoto.andcode.core.acp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficialAcpMembersTest {
    @Test
    fun `three official ACP members with distinct doors and base tools`() {
        assertEquals(
            listOf("acp:claude-code", "acp:codex", "acp:muse-code"),
            OfficialAcpMembers.ALL.map { it.toolId },
        )
        assertEquals("claude-code", OfficialAcpMembers.CLAUDE_CODE.baseToolId)
        assertEquals("codex", OfficialAcpMembers.CODEX.baseToolId)
        assertEquals("muse-code", OfficialAcpMembers.MUSE_CODE.baseToolId)
        assertEquals("claude-agent-acp", OfficialAcpMembers.CLAUDE_CODE.adapterCommand)
        assertEquals("codex-acp", OfficialAcpMembers.CODEX.adapterCommand)
        assertEquals("muse-code-acp", OfficialAcpMembers.MUSE_CODE.adapterCommand)
        // The adapter is pinned to the vendor's own unmodified CLI.
        assertEquals("CLAUDE_CODE_EXECUTABLE", OfficialAcpMembers.CLAUDE_CODE.executableEnvVar)
        assertEquals("CODEX_PATH", OfficialAcpMembers.CODEX.executableEnvVar)
        assertEquals("MUSE_CODE_EXECUTABLE", OfficialAcpMembers.MUSE_CODE.executableEnvVar)
    }

    @Test
    fun `direct doors and manual muse are not ACP members`() {
        assertFalse(OfficialAcpMembers.isAcpTool("claude-code"))
        assertFalse(OfficialAcpMembers.isAcpTool("codex"))
        // Personal Muse stays the manual experimental member, never ACP.
        assertFalse(OfficialAcpMembers.isAcpTool("manual:muse"))
        assertNull(OfficialAcpMembers.fromToolId("manual:muse"))
        assertTrue(OfficialAcpMembers.isAcpTool("acp:muse-code"))
    }

    @Test
    fun `base tool resolves ACP doors and passes direct ids through`() {
        assertEquals("claude-code", OfficialAcpMembers.baseToolId("acp:claude-code"))
        assertEquals("codex", OfficialAcpMembers.baseToolId("acp:codex"))
        assertEquals("muse-code", OfficialAcpMembers.baseToolId("acp:muse-code"))
        assertEquals("claude-code", OfficialAcpMembers.baseToolId("claude-code"))
        assertEquals("manual:muse", OfficialAcpMembers.baseToolId("manual:muse"))
    }
}
