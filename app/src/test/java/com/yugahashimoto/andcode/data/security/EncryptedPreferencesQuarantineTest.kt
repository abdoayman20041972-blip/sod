package com.yugahashimoto.andcode.data.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Recovery of a secret store must never silently delete its file: the
 * unopenable file is quarantined (moved aside, content intact) so the
 * stored secrets survive for repair, and a failed move leaves the
 * original exactly where it was for an explicit degraded answer.
 */
class EncryptedPreferencesQuarantineTest {
    private fun tempDir(): File = Files.createTempDirectory("vault-quarantine").toFile()

    @Test
    fun `quarantine moves the file aside with its content intact`() {
        val dir = tempDir()
        val file = File(dir, "sod-account-vault.xml").apply { writeText("encrypted-secrets") }

        val moved = quarantinePreferencesFile(file, nowMillis = 123_456L)

        assertEquals("sod-account-vault.quarantined-123456.xml", moved?.name)
        assertFalse(file.exists())
        assertEquals("encrypted-secrets", moved?.readText())
    }

    @Test
    fun `quarantine never overwrites an earlier quarantined copy`() {
        val dir = tempDir()
        File(dir, "vault.quarantined-1000.xml").writeText("first")
        val file = File(dir, "vault.xml").apply { writeText("second") }

        val moved = quarantinePreferencesFile(file, nowMillis = 1_000L)

        assertEquals("vault.quarantined-1000-1.xml", moved?.name)
        assertEquals("first", File(dir, "vault.quarantined-1000.xml").readText())
        assertEquals("second", moved?.readText())
    }

    @Test
    fun `quarantine of a missing file is a no-op`() {
        val dir = tempDir()
        assertNull(quarantinePreferencesFile(File(dir, "vault.xml"), nowMillis = 1_000L))
        assertTrue(dir.listFiles().isNullOrEmpty())
    }

    @Test
    fun `a failed quarantine move leaves the original untouched`() {
        val dir = tempDir()
        val file = File(dir, "vault.xml").apply { writeText("encrypted-secrets") }
        // A read-only directory makes the rename fail; recovery must
        // then answer degraded with the original intact, not delete it.
        dir.setWritable(false)
        try {
            assumeFalse("running as root ignores directory permissions", dir.canWrite())
            assertNull(quarantinePreferencesFile(file, nowMillis = 1_000L))
            assertTrue(file.exists())
            assertEquals("encrypted-secrets", file.readText())
        } finally {
            dir.setWritable(true)
        }
    }

    @Test
    fun `recovery quarantines instead of deleting and keeps the master key`() {
        val dir = tempDir()
        val file = File(dir, "vault.xml").apply { writeText("encrypted-secrets") }
        val steps = mutableListOf<String>()
        var attempts = 0
        val opener = RecoveringOpener<String> { "in-memory" }

        val opened =
            opener.open(
                name = "vault",
                create = {
                    attempts++
                    if (attempts == 1) error("keyset cannot be decrypted") else "fresh-vault"
                },
                // The openChecked wiring: quarantine, never delete;
                // keep the master key so the copy stays recoverable.
                discardStoredPreferences = {
                    steps += "quarantine"
                    quarantinePreferencesFile(file, nowMillis = 7_000L)
                },
                discardMasterKey = { steps += "discardMasterKey" },
            )

        assertEquals("fresh-vault", opened)
        assertEquals(listOf("quarantine"), steps)
        assertFalse(file.exists())
        assertEquals("encrypted-secrets", File(dir, "vault.quarantined-7000.xml").readText())
    }

    @Test
    fun `an earlier quarantined copy still reports on the next launch`() {
        // The owner signal must survive a restart: a copy moved aside
        // by a previous open is still unrepaired, so the next open
        // reports quarantine even though it moved nothing itself.
        val dir = tempDir()
        val file = File(dir, "vault.xml").apply { writeText("fresh") }
        File(dir, "vault.quarantined-7000.xml").writeText("encrypted-secrets")
        File(dir, "vault.quarantined-7000-1.xml").writeText("older-secrets")

        assertTrue(hasQuarantinedCopy(file))
    }

    @Test
    fun `only this file's own quarantined copy reports`() {
        val dir = tempDir()
        val file = File(dir, "vault.xml").apply { writeText("fresh") }
        // Another preferences file's quarantine, a similarly named
        // file, and the live file itself are not this file's signal.
        File(dir, "other.quarantined-7000.xml").writeText("x")
        File(dir, "vault-2.quarantined-7000.xml").writeText("x")
        File(dir, "vault.quarantined-notes.txt").writeText("x")

        assertFalse(hasQuarantinedCopy(file))
        assertFalse(hasQuarantinedCopy(File(dir, "missing.xml")))
        assertFalse(hasQuarantinedCopy(File(File(dir, "no-such-dir"), "vault.xml")))
    }
}
