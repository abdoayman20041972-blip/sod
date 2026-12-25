package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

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
        assertTrue(AgentPaths.isIsolatedRef("codex", ref))
        assertFalse(AgentPaths.isIsolatedRef("claude-code", ref))
        assertFalse(AgentPaths.isIsolatedRef("codex", "current"))
        assertFalse(AgentPaths.isIsolatedRef("codex", "home:codex:../escape"))
        assertNull(AgentPaths.accountIdOf("codex", "home:codex:"))
        assertNull(AgentPaths.accountIdOf("codex", "home:codex:a b"))
    }

    @Test
    fun `credential paths are recognised and ordinary paths are not`() {
        assertTrue(AgentPaths.isCredentialPath("/root/agents/codex/acct-2/.codex/auth.json"))
        assertTrue(AgentPaths.isCredentialPath("root/agents"))
        assertTrue(AgentPaths.isCredentialPath("/root/.claude/.credentials.json"))
        assertTrue(AgentPaths.isCredentialPath("/data/rootfs/root/.local/share/opencode/auth.json"))
        assertTrue(AgentPaths.isCredentialPath("/root/.git-credentials"))
        assertTrue(AgentPaths.isCredentialPath("/root/.migration-backup-codex-9/.codex/auth.json"))
        assertTrue(AgentPaths.isCredentialPath("/root/agents/codex/default/.migration-staging-.codex/auth.json"))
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
    fun `malformed persisted account pick fails explicitly instead of substituting`() {
        AgentAccountStore.resetForTest()
        try {
            val file = File(temporaryFolder.newFolder("store-bad"), "agent-accounts.txt")
            file.writeText("codex=../escape\nclaude-code=acct-2")
            AgentAccountStore.init(file)
            // "../escape" must not sanitize into the "escape" account, and
            // the default must not be substituted silently either.
            val failure = runCatching { AgentAccountStore.activeAccount("codex") }
            assertTrue(failure.isFailure)
            assertEquals("acct-2", AgentAccountStore.activeAccount("claude-code"))
            // A fresh explicit pick clears the failure.
            assertTrue(AgentAccountStore.setActive("codex", "acct-9"))
            assertEquals("acct-9", AgentAccountStore.activeAccount("codex"))
            assertTrue(runCatching { AgentAccountStore.setActive("codex", "a b") }.isFailure)
        } finally {
            AgentAccountStore.resetForTest()
        }
    }

    @Test
    fun `a pick that cannot be persisted leaves memory on the previous account`() {
        AgentAccountStore.resetForTest()
        try {
            // Parent is a regular file, so the tmp write must fail.
            val blocker = File(temporaryFolder.newFolder("store-blocked"), "blocker")
            blocker.writeText("not a directory")
            AgentAccountStore.init(File(blocker, "agent-accounts.txt"))
            assertEquals("default", AgentAccountStore.activeAccount("codex"))
            val failure = runCatching { AgentAccountStore.setActive("codex", "acct-2") }
            assertTrue(failure.isFailure)
            // Memory must not have moved: the next turn cannot connect
            // under acct-2 while a restart would revert to default.
            assertEquals("default", AgentAccountStore.activeAccount("codex"))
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
        // A skipped duplicate credential is not clean: no completion
        // marker may bless it, and the next run must re-report it.
        assertFalse(report.isClean)
        assertFalse(
            File(rootfs, "root/agents/codex/default/${AgentHomeMigration.MARKER_NAME}").exists(),
        )
        assertEquals(
            "current",
            File(rootfs, "root/agents/codex/default/.codex/auth.json").readText(),
        )
        assertEquals("legacy", File(rootfs, "root/.codex/auth.json").readText())
    }

    @Test
    fun `migration replaces a journalled partial destination from the intact legacy copy`() {
        val rootfs = temporaryFolder.newFolder("rootfs-partial")
        File(rootfs, "root/.codex").mkdirs()
        File(rootfs, "root/.codex/auth.json").writeText("complete-login")
        File(rootfs, "root/.codex/config.toml").writeText("cfg")
        // Crash mid-install: partial destination plus journal, legacy intact.
        File(rootfs, "root/agents/codex/default/.codex").mkdirs()
        File(rootfs, "root/agents/codex/default/.codex/auth.json").writeText("part")
        File(rootfs, "root/agents/codex/default/.migration-journal-codex").writeText(".codex")

        val report = AgentHomeMigration.migrate(rootfs, "codex")

        assertTrue(report.isClean)
        assertEquals(
            "complete-login",
            File(rootfs, "root/agents/codex/default/.codex/auth.json").readText(),
        )
        assertEquals(
            "cfg",
            File(rootfs, "root/agents/codex/default/.codex/config.toml").readText(),
        )
        assertFalse(File(rootfs, "root/.codex").exists())
        assertFalse(File(rootfs, "root/agents/codex/default/.migration-journal-codex").exists())
    }

    @Test
    fun `migration recovers the only copy from a leftover backup`() {
        val rootfs = temporaryFolder.newFolder("rootfs-backup-only")
        // Legacy gone, destination missing, backup is the sole copy.
        File(rootfs, "root/.migration-backup-codex-123/.codex").mkdirs()
        File(rootfs, "root/.migration-backup-codex-123/.codex/auth.json").writeText("only-copy")

        val report = AgentHomeMigration.migrate(rootfs, "codex")

        assertTrue(report.isClean)
        assertEquals(
            "only-copy",
            File(rootfs, "root/agents/codex/default/.codex/auth.json").readText(),
        )
        // Backup removed only after the destination verified.
        assertFalse(File(rootfs, "root/.migration-backup-codex-123").exists())
    }

    @Test
    fun `migration never installs a backup over an unjournalled destination`() {
        val rootfs = temporaryFolder.newFolder("rootfs-backup-disagrees")
        // Destination may be newer than the backup: without a journal
        // proving it is our partial install, it must not be replaced.
        File(rootfs, "root/agents/codex/default/.codex").mkdirs()
        File(rootfs, "root/agents/codex/default/.codex/auth.json").writeText("current")
        File(rootfs, "root/.migration-backup-codex-9/.codex").mkdirs()
        File(rootfs, "root/.migration-backup-codex-9/.codex/auth.json").writeText("older")
        File(rootfs, "root/.migration-backup-codex-9/.codex/extra").writeText("x")

        val report = AgentHomeMigration.migrate(rootfs, "codex")

        assertFalse(report.isClean)
        assertEquals(listOf("root/.codex"), report.conflicts)
        assertEquals(
            "current",
            File(rootfs, "root/agents/codex/default/.codex/auth.json").readText(),
        )
        // Both copies kept for the owner to resolve.
        assertEquals(
            "older",
            File(rootfs, "root/.migration-backup-codex-9/.codex/auth.json").readText(),
        )
    }

    @Test
    fun `migration reports disagreeing backups instead of guessing which is newest`() {
        val rootfs = temporaryFolder.newFolder("rootfs-backups-disagree")
        File(rootfs, "root/.migration-backup-codex-1/.codex").mkdirs()
        File(rootfs, "root/.migration-backup-codex-1/.codex/auth.json").writeText("one")
        File(rootfs, "root/.migration-backup-codex-2/.codex").mkdirs()
        File(rootfs, "root/.migration-backup-codex-2/.codex/auth.json").writeText("two")

        val report = AgentHomeMigration.migrate(rootfs, "codex")

        assertFalse(report.isClean)
        assertEquals(listOf("root/.codex"), report.conflicts)
        assertFalse(File(rootfs, "root/agents/codex/default/.codex").exists())
        assertTrue(File(rootfs, "root/.migration-backup-codex-1/.codex/auth.json").exists())
        assertTrue(File(rootfs, "root/.migration-backup-codex-2/.codex/auth.json").exists())
    }

    @Test
    fun `migration does not reinstall a partially deleted source over the complete destination`() {
        val rootfs = temporaryFolder.newFolder("rootfs-partial-delete")
        // Crash while deleting the legacy source after a verified install:
        // destination complete, legacy a subset remainder, journal plain.
        File(rootfs, "root/agents/codex/default/.codex").mkdirs()
        File(rootfs, "root/agents/codex/default/.codex/auth.json").writeText("complete-login")
        File(rootfs, "root/agents/codex/default/.codex/config.toml").writeText("cfg")
        File(rootfs, "root/.codex").mkdirs()
        File(rootfs, "root/.codex/auth.json").writeText("complete-login")
        File(rootfs, "root/agents/codex/default/.migration-journal-codex").writeText(".codex")

        val report = AgentHomeMigration.migrate(rootfs, "codex")

        assertTrue(report.isClean)
        assertEquals(
            "cfg",
            File(rootfs, "root/agents/codex/default/.codex/config.toml").readText(),
        )
        assertFalse(File(rootfs, "root/.codex").exists())
        assertFalse(File(rootfs, "root/agents/codex/default/.migration-journal-codex").exists())
    }

    @Test
    fun `migration finishes an installed journal by cleaning the source remainder`() {
        val rootfs = temporaryFolder.newFolder("rootfs-installed")
        File(rootfs, "root/agents/codex/default/.codex").mkdirs()
        File(rootfs, "root/agents/codex/default/.codex/auth.json").writeText("complete-login")
        File(rootfs, "root/.codex").mkdirs()
        File(rootfs, "root/.codex/auth.json").writeText("stale-partial")
        File(rootfs, "root/agents/codex/default/.migration-journal-codex")
            .writeText("installed:.codex")

        val report = AgentHomeMigration.migrate(rootfs, "codex")

        assertTrue(report.isClean)
        assertEquals(
            "complete-login",
            File(rootfs, "root/agents/codex/default/.codex/auth.json").readText(),
        )
        assertFalse(File(rootfs, "root/.codex").exists())
    }

    @Test
    fun `migration copies symlinks as links and never deletes through them`() {
        val rootfs = temporaryFolder.newFolder("rootfs-symlink")
        val outside = File(rootfs, "outside.txt")
        outside.writeText("outside")
        File(rootfs, "root/.codex").mkdirs()
        File(rootfs, "root/.codex/auth.json").writeText("login")
        Files.createSymbolicLink(
            File(rootfs, "root/.codex/linked").toPath(),
            outside.toPath(),
        )
        // A planted staging symlink must delete as a link, not wipe its target.
        val victim = File(rootfs, "victim")
        victim.mkdirs()
        File(victim, "keep.txt").writeText("keep")
        File(rootfs, "root/agents/codex/default").mkdirs()
        Files.createSymbolicLink(
            File(rootfs, "root/agents/codex/default/.migration-staging-.codex").toPath(),
            victim.toPath(),
        )

        val report = AgentHomeMigration.migrate(rootfs, "codex")

        assertTrue(report.isClean)
        assertEquals("keep", File(victim, "keep.txt").readText())
        assertEquals("outside", outside.readText())
        val installed = File(rootfs, "root/agents/codex/default/.codex/linked")
        assertTrue(Files.isSymbolicLink(installed.toPath()))
        assertEquals(outside.toPath(), Files.readSymbolicLink(installed.toPath()))
    }

    @Test
    fun `migration cleans staging leftovers and stays idempotent after a crash`() {
        val rootfs = temporaryFolder.newFolder("rootfs-staging")
        File(rootfs, "root/.codex").mkdirs()
        File(rootfs, "root/.codex/auth.json").writeText("login")
        File(rootfs, "root/agents/codex/default/.migration-staging-.codex").mkdirs()
        File(rootfs, "root/agents/codex/default/.migration-staging-.codex/auth.json").writeText("junk")

        val report = AgentHomeMigration.migrate(rootfs, "codex")

        assertTrue(report.isClean)
        assertEquals(
            "login",
            File(rootfs, "root/agents/codex/default/.codex/auth.json").readText(),
        )
        assertFalse(File(rootfs, "root/agents/codex/default/.migration-staging-.codex").exists())
        val again = AgentHomeMigration.migrate(rootfs, "codex")
        assertTrue(again.isClean && again.moved.isEmpty())
    }
}
