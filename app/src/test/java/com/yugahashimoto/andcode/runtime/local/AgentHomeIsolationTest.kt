package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Phase 8: isolated HOME per (tool, account), manual switching, migration. */
class AgentHomeIsolationTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `each tool and account gets its own home`() {
        assertEquals("/root/agents/codex/default", AgentPaths.guestHome("codex"))
        assertEquals("/root/agents/codex/acct-2", AgentPaths.guestHome("codex", "acct-2"))
        assertEquals("/root/agents/claude-code/acct-2", AgentPaths.guestHome("claude-code", "acct-2"))
        val homes =
            AgentPaths.OFFICIAL_TOOLS.flatMap { tool ->
                listOf(AgentPaths.guestHome(tool, "a"), AgentPaths.guestHome(tool, "b"))
            }
        assertEquals(homes.size, homes.distinct().size)
    }

    @Test
    fun `account ids cannot escape the agents root`() {
        assertEquals("default", AgentPaths.sanitizeAccountId(null))
        assertEquals("default", AgentPaths.sanitizeAccountId(".."))
        assertEquals("etc-passwd", AgentPaths.sanitizeAccountId("../etc/passwd"))
        assertFalse(AgentPaths.guestHome("codex", "../../x").contains(".."))
    }

    @Test
    fun `environment points each tool at its account home`() {
        val codex = AgentPaths.environment("codex", "acct-2")
        assertEquals("/root/agents/codex/acct-2", codex["HOME"])
        assertEquals("/root/agents/codex/acct-2/.codex", codex["CODEX_HOME"])
        val claude = AgentPaths.environment("claude-code", "acct-2")
        assertEquals("/root/agents/claude-code/acct-2/.claude", claude["CLAUDE_CONFIG_DIR"])
        val opencode = AgentPaths.environment("opencode", "acct-2")
        assertEquals("/root/agents/opencode/acct-2/.config/opencode", opencode["OPENCODE_CONFIG_DIR"])
        assertEquals("/root/agents/opencode/acct-2/.local/share", opencode["XDG_DATA_HOME"])
    }

    @Test
    fun `api keys are stripped from member environments by default`() {
        val stripped =
            AgentPaths.stripApiKeys(
                mapOf(
                    "ANTHROPIC_API_KEY" to "x",
                    "SOME_PROVIDER_API_KEY" to "y",
                    "HOME" to "/root/agents/codex/default",
                    "GH_TOKEN" to "governed-by-phase-3-gate",
                ),
            )
        assertEquals(setOf("HOME", "GH_TOKEN"), stripped.keys)
    }

    @Test
    fun `config dir refs round trip and legacy current is the default account`() {
        val ref = AgentPaths.configDirRef("codex", "acct-2")
        assertEquals("home:codex:acct-2", ref)
        assertEquals("acct-2", AgentPaths.accountIdOf("codex", ref))
        assertNull(AgentPaths.accountIdOf("claude-code", ref))
        assertEquals("default", AgentPaths.accountIdOf("codex", "current"))
        assertNull(AgentPaths.accountIdOf("codex", "manual"))
        assertTrue(AgentPaths.isIsolatedRef(ref))
        assertFalse(AgentPaths.isIsolatedRef("current"))
    }

    @Test
    fun `credential paths are recognised and ordinary paths are not`() {
        assertTrue(AgentPaths.isCredentialPath("/root/agents/codex/acct-2/.codex/auth.json"))
        assertTrue(AgentPaths.isCredentialPath("root/agents"))
        assertTrue(AgentPaths.isCredentialPath("/root/.claude/.credentials.json"))
        assertTrue(AgentPaths.isCredentialPath("/data/rootfs/root/.local/share/opencode/auth.json"))
        assertTrue(AgentPaths.isCredentialPath("/root/.git-credentials"))
        assertFalse(AgentPaths.isCredentialPath("/workspace/project/.codex-backup/notes.md"))
        assertFalse(AgentPaths.isCredentialPath("/root/agents-notes/todo.md"))
        assertFalse(AgentPaths.isCredentialPath("/workspace/app/src/Main.kt"))
    }

    @Test
    fun `active account switching is manual, persisted, and reports change`() {
        AgentAccountStore.resetForTest()
        try {
            val file = File(temporaryFolder.newFolder("store"), "agent-accounts.txt")
            AgentAccountStore.init(file)
            assertEquals("default", AgentAccountStore.activeAccount("codex"))
            assertTrue(AgentAccountStore.setActive("codex", "acct-2"))
            assertFalse(AgentAccountStore.setActive("codex", "acct-2"))
            assertEquals("acct-2", AgentAccountStore.activeAccount("codex"))
            // Another tool is untouched: no rotation, no coupling.
            assertEquals("default", AgentAccountStore.activeAccount("claude-code"))
            AgentAccountStore.resetForTest()
            AgentAccountStore.init(file)
            assertEquals("acct-2", AgentAccountStore.activeAccount("codex"))
        } finally {
            AgentAccountStore.resetForTest()
        }
    }

    @Test
    fun `migration moves legacy sign-ins into the default account home`() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        File(rootfs, "root/.codex").mkdirs()
        File(rootfs, "root/.codex/auth.json").writeText("codex-login")
        File(rootfs, "root/.claude").mkdirs()
        File(rootfs, "root/.claude/.credentials.json").writeText("claude-login")
        File(rootfs, "root/.claude.json").writeText("{}")
        File(rootfs, "root/.config/opencode").mkdirs()
        File(rootfs, "root/.config/opencode/opencode.json").writeText("{}")
        File(rootfs, "root/.local/share/opencode").mkdirs()
        File(rootfs, "root/.local/share/opencode/auth.json").writeText("opencode-login")

        val reports = AgentHomeMigration.migrateSharedRootfs(rootfs)

        assertTrue(reports.all { it.isClean })
        // Moved, not copied: no second readable copy in the shared home.
        assertFalse(File(rootfs, "root/.codex").exists())
        assertFalse(File(rootfs, "root/.claude").exists())
        assertFalse(File(rootfs, "root/.claude.json").exists())
        assertEquals(
            "codex-login",
            File(rootfs, "root/agents/codex/default/.codex/auth.json").readText(),
        )
        assertEquals(
            "claude-login",
            File(rootfs, "root/agents/claude-code/default/.claude/.credentials.json").readText(),
        )
        assertEquals(
            "opencode-login",
            File(rootfs, "root/agents/opencode/default/.local/share/opencode/auth.json").readText(),
        )
        // Temporary backups are gone after a verified move.
        assertTrue(
            File(rootfs, "root").listFiles().orEmpty().none { it.name.startsWith(".migration-backup") },
        )
        // Idempotent: a second run moves nothing and stays clean.
        val again = AgentHomeMigration.migrateSharedRootfs(rootfs)
        assertTrue(again.all { it.isClean && it.moved.isEmpty() })
    }

    @Test
    fun `migration never overwrites an existing isolated home`() {
        val rootfs = temporaryFolder.newFolder("rootfs-existing")
        File(rootfs, "root/.codex").mkdirs()
        File(rootfs, "root/.codex/auth.json").writeText("legacy")
        File(rootfs, "root/agents/codex/default/.codex").mkdirs()
        File(rootfs, "root/agents/codex/default/.codex/auth.json").writeText("current")

        val report = AgentHomeMigration.migrate(rootfs, "codex")

        assertEquals(listOf("root/.codex"), report.skippedExisting)
        assertEquals(
            "current",
            File(rootfs, "root/agents/codex/default/.codex/auth.json").readText(),
        )
        assertEquals("legacy", File(rootfs, "root/.codex/auth.json").readText())
    }
}
