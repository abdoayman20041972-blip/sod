package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.acp.OfficialAcpMembers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OfficialAcpLauncherTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `missing adapter and official cli are named explicitly`() {
        val rootfs = tmp.newFolder("rootfs")
        assertEquals(
            listOf("/usr/bin/claude", "/usr/local/bin/claude-agent-acp"),
            OfficialAcpLauncher.missingGuestPaths(OfficialAcpMembers.CLAUDE_CODE, rootfs),
        )
        assertEquals(
            listOf("/usr/local/bin/codex", "/usr/local/bin/codex-acp"),
            OfficialAcpLauncher.missingGuestPaths(OfficialAcpMembers.CODEX, rootfs),
        )
        assertEquals(
            listOf("/usr/local/bin/muse", "/usr/local/bin/muse-code-acp"),
            OfficialAcpLauncher.missingGuestPaths(OfficialAcpMembers.MUSE_CODE, rootfs),
        )
        // Present binaries clear the check; nothing is downloaded to fill gaps.
        File(rootfs, "usr/local/bin").mkdirs()
        File(rootfs, "usr/local/bin/muse").writeText("x")
        File(rootfs, "usr/local/bin/muse-code-acp").writeText("x")
        assertTrue(
            OfficialAcpLauncher.missingGuestPaths(OfficialAcpMembers.MUSE_CODE, rootfs).isEmpty(),
        )
    }

    @Test
    fun `acp member shares base tool home and sign-in config`() {
        assertEquals(
            AgentPaths.guestHome("claude-code", "acct-1"),
            AgentPaths.guestHome("acp:claude-code", "acct-1"),
        )
        assertEquals("/root/agents/muse-code/acct-1", AgentPaths.guestHome("acp:muse-code", "acct-1"))
        assertEquals("home:claude-code:acct-1", AgentPaths.configDirRef("acp:claude-code", "acct-1"))
        assertEquals("acct-1", AgentPaths.accountIdOf("acp:codex", "home:codex:acct-1"))
        assertEquals(null, AgentPaths.accountIdOf("acp:codex", "home:claude-code:acct-1"))
        val claudeEnv = AgentPaths.environment("acp:claude-code", "acct-1")
        assertEquals("/root/agents/claude-code/acct-1", claudeEnv["HOME"])
        assertEquals("/root/agents/claude-code/acct-1/.claude", claudeEnv["CLAUDE_CONFIG_DIR"])
        val codexEnv = AgentPaths.environment("acp:codex", "acct-1")
        assertEquals("/root/agents/codex/acct-1/.codex", codexEnv["CODEX_HOME"])
        assertTrue(AgentPaths.isOfficialTool("acp:muse-code"))
        assertTrue(AgentPaths.isOfficialTool("muse-code"))
    }

    @Test
    fun `api keys are stripped from acp member environments`() {
        val stripped =
            AgentPaths.stripApiKeys(
                mapOf(
                    "ANTHROPIC_API_KEY" to "x",
                    "OPENAI_API_KEY" to "x",
                    "META_API_KEY" to "x",
                    "CODEX_API_KEY" to "x",
                    "HOME" to "/root/agents/codex/acct-1",
                ),
            )
        assertEquals(mapOf("HOME" to "/root/agents/codex/acct-1"), stripped)
        assertFalse(stripped.keys.any { it.endsWith("_API_KEY") })
    }
}
