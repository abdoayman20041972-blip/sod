package com.yugahashimoto.andcode.feature.room.bridge

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * Mused install/sign-in layer: derivation, checksum, escaping-path
 * rejection, install classification, and cookie-over-stdin handling.
 * Everything runs against fakes; no device, network, or account involved.
 */
class MusedInstallerTest {
    /** Minimal ELF header; [machine] 0xB7 is aarch64, 0x3E is x86_64. */
    private fun elfHeader(machine: Int = 0xB7): ByteArray {
        val header = ByteArray(64)
        header[0] = 0x7F
        header[1] = 'E'.code.toByte()
        header[2] = 'L'.code.toByte()
        header[3] = 'F'.code.toByte()
        header[4] = 2 // ELFCLASS64
        header[5] = 1 // little-endian
        header[18] = (machine and 0xFF).toByte()
        header[19] = ((machine shr 8) and 0xFF).toByte()
        return header
    }

    private class FakeGuestFileSystem : MusedGuestFileSystem {
        val files = mutableMapOf<String, ByteArray>()
        val directories = mutableSetOf<String>()
        var failWrites = false

        override fun isExecutableFile(guestPath: String): Boolean = guestPath in files

        override fun readHeader(
            guestPath: String,
            maxBytes: Int,
        ): ByteArray? = files[guestPath]?.copyOf(minOf(maxBytes, files.getValue(guestPath).size))

        override fun ensureDirectory(guestPath: String): Boolean {
            if (failWrites) return false
            directories += guestPath
            return true
        }

        override fun writeExecutableAtomically(
            guestPath: String,
            bytes: ByteArray,
        ): Boolean {
            if (failWrites) return false
            files[guestPath] = bytes
            return true
        }
    }

    private fun planFor(
        archive: ByteArray,
        memberId: String = "member-a",
        configuredGuestPath: String = "",
    ): MusedInstallPlan =
        MusedInstallPlan.forMember(
            memberId = memberId,
            configuredGuestPath = configuredGuestPath,
            downloadUrl = "https://example.invalid/mused.tar.gz",
            assetName = "mused.tar.gz",
            expectedArchiveSha256 = MusedChecksum.sha256Hex(archive),
        ) ?: error("test plan must build")

    // --- Derivation -------------------------------------------------------

    @Test
    fun `each member gets its own home config dir and environment`() {
        val planA = MusedInstallPlan.forMember("member-a") ?: error("plan a")
        val planB = MusedInstallPlan.forMember("member-b") ?: error("plan b")

        assertEquals("/root/agents/external-muse/member-a", planA.guestHome)
        assertEquals("/root/agents/external-muse/member-a/.config/mused", planA.guestConfigDir)
        assertEquals(planA.guestConfigDir, planA.environment["MUSED_CONFIG_DIR"])
        assertEquals(planA.guestHome, planA.environment["HOME"])
        assertNotEquals(planA.guestConfigDir, planB.guestConfigDir)
        assertNotEquals(planA.environment, planB.environment)
        assertEquals(MUSED_DEFAULT_GUEST_BINARY_PATH, planA.guestBinaryPath)
        assertEquals(MusedReleasePin.DOWNLOAD_URL, planA.downloadUrl)
        assertEquals(MusedReleasePin.ARCHIVE_SHA256, planA.expectedArchiveSha256)
    }

    @Test
    fun `command specs carry subcommands and no secret`() {
        val plan = MusedInstallPlan.forMember("member-a") ?: error("plan")

        assertEquals(listOf("/usr/local/bin/mused", "acp"), plan.acpSpec().command)
        assertEquals(listOf("/usr/local/bin/mused", "login", "--manual"), plan.loginSpec().command)
        assertEquals(listOf("/usr/local/bin/mused", "doctor"), plan.doctorSpec().command)
        assertEquals(plan.guestHome, plan.loginSpec().guestWorkingDirectory)
        assertEquals(plan.environment, plan.acpSpec().environment)
    }

    @Test
    fun `discovery candidates follow the launcher rule`() {
        val home = "/root/agents/external-muse/member-a"
        assertEquals(
            listOf("/usr/local/bin/mused", "/usr/bin/mused", "/root/.local/bin/mused", "$home/.local/bin/mused"),
            MusedPaths.discoveryCandidates(home),
        )
        assertEquals(listOf("/opt/mused"), MusedPaths.discoveryCandidates(home, "/opt/mused"))
    }

    // --- Escaping paths and ids ------------------------------------------

    @Test
    fun `member ids that could escape the home root are rejected`() {
        val escaping = listOf("../etc", "a/b", "a\\b", "", "   ", ".hidden", "a..b", "a b", "..", "a/b/c", "-lead")
        escaping.forEach { memberId ->
            assertNull("id '$memberId' must be rejected", MusedPaths.memberSegment(memberId))
            assertNull(MusedInstallPlan.forMember(memberId))
        }
        assertEquals("member-a_1.2", MusedPaths.memberSegment("Member-A_1.2"))
    }

    @Test
    fun `guest paths that could escape the rootfs are rejected`() {
        val escaping =
            listOf(
                "/../etc/passwd",
                "/usr/../etc/mused",
                "/usr//bin/mused",
                "/usr/./bin/mused",
                "usr/local/bin/mused",
                "/usr/local/bin/mused/",
                "/usr/bin/mused; rm -rf /",
                "/usr/bin/mused\\evil",
                "/",
                "",
            )
        escaping.forEach { path ->
            assertFalse("path '$path' must be rejected", MusedPaths.isSafeGuestPath(path))
        }
        assertTrue(MusedPaths.isSafeGuestPath("/usr/local/bin/mused"))
        assertTrue(MusedPaths.isSafeGuestPath("/root/agents/external-muse/member-a/.config/mused"))
    }

    @Test
    fun `rootfs resolution contains the target and rejects traversal`() {
        val rootfs = Files.createTempDirectory("mused-rootfs").toFile()
        try {
            val inside = MusedPaths.resolveInsideRootfs(rootfs, "/usr/local/bin/mused")
            assertEquals(File(rootfs.canonicalFile, "usr/local/bin/mused"), inside)
            assertNull(MusedPaths.resolveInsideRootfs(rootfs, "/../../etc/passwd"))
            assertNull(MusedPaths.resolveInsideRootfs(rootfs, "/usr/../../etc/passwd"))

            // A symlinked parent pointing outside must not redirect a write.
            val outside = Files.createTempDirectory("mused-outside").toFile()
            try {
                val linkParent = File(rootfs, "usr").apply { mkdirs() }
                Files.createSymbolicLink(File(linkParent, "escape").toPath(), outside.toPath())
                assertNull(MusedPaths.resolveInsideRootfs(rootfs, "/usr/escape/mused"))
            } finally {
                outside.deleteRecursively()
            }
        } finally {
            rootfs.deleteRecursively()
        }
    }

    // --- Checksum and ELF --------------------------------------------------

    @Test
    fun `sha256 verification accepts only the exact digest`() {
        val bytes = "abc".toByteArray()
        val known = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertEquals(known, MusedChecksum.sha256Hex(bytes))
        assertTrue(MusedChecksum.verify(bytes, known))
        assertFalse(MusedChecksum.verify("abd".toByteArray(), known))
        // Malformed pins fail closed instead of being normalized.
        assertFalse(MusedChecksum.verify(bytes, known.uppercase()))
        assertFalse(MusedChecksum.verify(bytes, known.dropLast(2)))
        assertFalse(MusedChecksum.verify(bytes, "not-a-digest"))
        assertFalse(MusedChecksum.verify(bytes, ""))
    }

    @Test
    fun `elf check accepts aarch64 and rejects other machines`() {
        assertTrue(MusedElf.isAarch64Executable(elfHeader()))
        assertFalse(MusedElf.isAarch64Executable(elfHeader(machine = 0x3E)))
        assertFalse(MusedElf.isAarch64Executable(elfHeader().copyOf(10)))
        assertFalse(MusedElf.isAarch64Executable("not an elf at all, plain text".toByteArray()))
        assertFalse(MusedElf.isAarch64Executable(ByteArray(0)))
    }

    // --- Install flow ------------------------------------------------------

    @Test
    fun `install downloads verifies extracts and writes the binary`() {
        val archive = "fake-archive".toByteArray()
        val binary = elfHeader()
        val fileSystem = FakeGuestFileSystem()
        var downloadedUrl: String? = null
        val installer =
            MusedInstaller(
                fileSystem = fileSystem,
                downloader = { url ->
                    downloadedUrl = url
                    archive
                },
                extractor = { _, entryName ->
                    assertEquals(MusedReleasePin.ARCHIVE_BINARY_ENTRY, entryName)
                    binary
                },
            )

        val result = installer.install(planFor(archive))

        assertTrue(result is MusedInstallResult.Installed)
        assertEquals("https://example.invalid/mused.tar.gz", downloadedUrl)
        assertArrayEquals(binary, fileSystem.files[MUSED_DEFAULT_GUEST_BINARY_PATH] ?: error("written"))
        assertTrue("/root/agents/external-muse/member-a/.config/mused" in fileSystem.directories)
    }

    @Test
    fun `checksum mismatch discards the archive and writes nothing`() {
        val fileSystem = FakeGuestFileSystem()
        val installer =
            MusedInstaller(
                fileSystem = fileSystem,
                downloader = { "tampered-archive".toByteArray() },
                extractor = { _, _ -> elfHeader() },
            )

        val result = installer.install(planFor("expected-archive".toByteArray()))

        assertTrue(result is MusedInstallResult.Failure)
        assertEquals(
            MusedInstallFailure.CHECKSUM_MISMATCH,
            (result as MusedInstallResult.Failure).kind,
        )
        assertTrue(fileSystem.files.isEmpty())
    }

    @Test
    fun `already installed aarch64 mused is discovered without downloading`() {
        val fileSystem = FakeGuestFileSystem()
        fileSystem.files["/root/.local/bin/mused"] = elfHeader()
        var downloads = 0
        val installer =
            MusedInstaller(
                fileSystem = fileSystem,
                downloader = {
                    downloads++
                    ByteArray(0)
                },
                extractor = { _, _ -> null },
            )

        val result = installer.install("member-a")

        assertTrue(result is MusedInstallResult.AlreadyPresent)
        assertEquals(
            "/root/.local/bin/mused",
            (result as MusedInstallResult.AlreadyPresent).guestBinaryPath,
        )
        assertEquals(0, downloads)
    }

    @Test
    fun `wrong architecture binary at the target is replaced not trusted`() {
        val archive = "fake-archive".toByteArray()
        val fileSystem = FakeGuestFileSystem()
        fileSystem.files[MUSED_DEFAULT_GUEST_BINARY_PATH] = elfHeader(machine = 0x3E)
        val installer =
            MusedInstaller(
                fileSystem = fileSystem,
                downloader = { archive },
                extractor = { _, _ -> elfHeader() },
            )

        val result = installer.install(planFor(archive))

        assertTrue(result is MusedInstallResult.Installed)
        assertTrue(MusedElf.isAarch64Executable(fileSystem.files.getValue(MUSED_DEFAULT_GUEST_BINARY_PATH)))
    }

    @Test
    fun `install failures are classified`() {
        val archive = "fake-archive".toByteArray()
        val plan = planFor(archive)

        val downloadFails =
            MusedInstaller(FakeGuestFileSystem(), { throw IOException("offline") }, { _, _ -> elfHeader() })
        assertEquals(
            MusedInstallFailure.DOWNLOAD_FAILED,
            (downloadFails.install(plan) as MusedInstallResult.Failure).kind,
        )

        val archiveInvalid =
            MusedInstaller(FakeGuestFileSystem(), { archive }, { _, _ -> null })
        assertEquals(
            MusedInstallFailure.ARCHIVE_INVALID,
            (archiveInvalid.install(plan) as MusedInstallResult.Failure).kind,
        )

        val wrongArch =
            MusedInstaller(FakeGuestFileSystem(), { archive }, { _, _ -> elfHeader(machine = 0x3E) })
        assertEquals(
            MusedInstallFailure.BINARY_NOT_AARCH64,
            (wrongArch.install(plan) as MusedInstallResult.Failure).kind,
        )

        val writeFails =
            MusedInstaller(
                FakeGuestFileSystem().apply { failWrites = true },
                { archive },
                { _, _ -> elfHeader() },
            )
        assertEquals(
            MusedInstallFailure.WRITE_FAILED,
            (writeFails.install(plan) as MusedInstallResult.Failure).kind,
        )
    }

    @Test
    fun `invalid member id and configured path fail before any download`() {
        var downloads = 0
        val installer =
            MusedInstaller(
                FakeGuestFileSystem(),
                {
                    downloads++
                    ByteArray(0)
                },
                { _, _ -> null },
            )

        assertEquals(
            MusedInstallFailure.INVALID_MEMBER_ID,
            (installer.install("../escape") as MusedInstallResult.Failure).kind,
        )
        assertEquals(
            MusedInstallFailure.INVALID_GUEST_PATH,
            (installer.install("member-a", "/usr/../etc/mused") as MusedInstallResult.Failure).kind,
        )
        assertEquals(0, downloads)
    }

    @Test
    fun `configured guest path becomes the install target`() {
        val archive = "fake-archive".toByteArray()
        val fileSystem = FakeGuestFileSystem()
        val installer =
            MusedInstaller(fileSystem, { archive }, { _, _ -> elfHeader() })

        val result = installer.install(planFor(archive, configuredGuestPath = "/opt/tools/mused"))

        assertTrue(result is MusedInstallResult.Installed)
        assertEquals(
            "/opt/tools/mused",
            (result as MusedInstallResult.Installed).guestBinaryPath,
        )
        assertTrue("/opt/tools/mused" in fileSystem.files)
    }

    // --- Real extractor and rootfs filesystem ------------------------------

    private fun tarGzip(entries: Map<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        GzipCompressorOutputStream(output).use { gzip ->
            TarArchiveOutputStream(gzip).use { tar ->
                entries.forEach { (name, bytes) ->
                    val entry = TarArchiveEntry(name)
                    entry.size = bytes.size.toLong()
                    tar.putArchiveEntry(entry)
                    tar.write(bytes)
                    tar.closeArchiveEntry()
                }
            }
        }
        return output.toByteArray()
    }

    @Test
    fun `tar extractor takes only the exact mused entry`() {
        val extractor = TarGzipMusedArchiveExtractor()
        val binary = elfHeader()

        assertArrayEquals(binary, extractor.extractBinary(tarGzip(mapOf("mused" to binary)), "mused") ?: error("extract"))
        assertNull(extractor.extractBinary(tarGzip(mapOf("../mused" to binary)), "mused"))
        assertNull(extractor.extractBinary(tarGzip(mapOf("bin/mused" to binary)), "mused"))
        assertNull(extractor.extractBinary(tarGzip(mapOf("other" to binary)), "mused"))
        assertNull(extractor.extractBinary("not a gzip".toByteArray(), "mused"))
    }

    @Test
    fun `rootfs filesystem writes an executable inside and refuses escapes`() {
        val rootfs = Files.createTempDirectory("mused-rootfs").toFile()
        try {
            val fileSystem = RootfsMusedGuestFileSystem(rootfs)
            val binary = elfHeader() + ByteArray(1024)

            assertTrue(fileSystem.ensureDirectory("/root/agents/external-muse/member-a/.config/mused"))
            assertTrue(fileSystem.writeExecutableAtomically(MUSED_DEFAULT_GUEST_BINARY_PATH, binary))
            assertTrue(fileSystem.isExecutableFile(MUSED_DEFAULT_GUEST_BINARY_PATH))
            assertArrayEquals(
                binary.copyOf(64),
                fileSystem.readHeader(MUSED_DEFAULT_GUEST_BINARY_PATH, 64) ?: error("header"),
            )

            assertFalse(fileSystem.writeExecutableAtomically("/../escape-mused", binary))
            assertFalse(File(rootfs.parentFile, "escape-mused").exists())
            assertFalse(fileSystem.isExecutableFile("/usr/local/bin/missing"))
            assertNull(fileSystem.readHeader("/usr/local/bin/missing", 64))
        } finally {
            rootfs.deleteRecursively()
        }
    }

    // --- Cookie capture and stdin import -----------------------------------

    @Test
    fun `session secret validates and never prints itself`() {
        val secret =
            MusedSessionSecret.fromCookieHeader("hatch_sess=abc123; theme=dark") ?: error("secret")
        assertFalse(secret.toString().contains("abc123"))

        val stdin = ByteArrayOutputStream()
        secret.writeToStdin(stdin)
        assertEquals("hatch_sess=abc123; theme=dark\n", stdin.toString(Charsets.UTF_8.name()))

        assertTrue(MusedSessionSecret.fromCookieHeader("Cookie: hatch_sess=abc123") != null)
        assertNull(MusedSessionSecret.fromCookieHeader(null))
        assertNull(MusedSessionSecret.fromCookieHeader(""))
        assertNull(MusedSessionSecret.fromCookieHeader("no-equals-here"))
        assertNull(MusedSessionSecret.fromCookieHeader("hatch_sess=abc\r\nInjected: line"))
        assertNull(MusedSessionSecret.fromCookieHeader("hatch_sess=abc\nsecond=line"))
    }

    @Test
    fun `only the known muse session cookie counts as signed in`() {
        // Unknown muse.ai cookies (theme, analytics, pre-login state, or a
        // generically named session cookie) are never a session.
        assertNull(MusedSessionSecret.fromCookieHeader("theme=dark; analytics=on"))
        assertNull(MusedSessionSecret.fromCookieHeader("session=abc123"))
        assertNull(MusedSessionSecret.fromCookieHeader("xhatch_sess=abc123"))
        assertNull(MusedSessionSecret.fromCookieHeader("hatch_sess2=abc123"))
        // Cookie names are case-sensitive.
        assertNull(MusedSessionSecret.fromCookieHeader("HATCH_SESS=abc123"))
        // Empty and duplicate session cookies fail closed.
        assertNull(MusedSessionSecret.fromCookieHeader("hatch_sess="))
        assertNull(MusedSessionSecret.fromCookieHeader("hatch_sess=\"\"; theme=dark"))
        assertNull(MusedSessionSecret.fromCookieHeader("hatch_sess=one; hatch_sess=two"))
        // The known cookie among others is accepted, in any position.
        assertTrue(MusedSessionSecret.fromCookieHeader("theme=dark; hatch_sess=abc123") != null)
        assertEquals("hatch_sess", MusedSessionSecret.SESSION_COOKIE_NAME)
    }

    @Test
    fun `capture refuses non muse ai urls without consulting the source`() {
        var consulted = 0
        val source =
            MusedCookieHeaderSource {
                consulted++
                "hatch_sess=abc123"
            }

        assertNull(MusedLoginCapture.capture(source, "https://evil.example/"))
        assertNull(MusedLoginCapture.capture(source, "https://muse.ai.evil.example/"))
        assertNull(MusedLoginCapture.capture(source, "https://evilmuse.ai/"))
        assertNull(MusedLoginCapture.capture(source, "http://muse.ai/"))
        assertNull(MusedLoginCapture.capture(source, "not a url"))
        assertEquals(0, consulted)

        // muse.ai itself and its subdomains are captured from.
        assertTrue(MusedLoginCapture.capture(source, "https://muse.ai/") != null)
        assertTrue(MusedLoginCapture.capture(source, "https://auth.muse.ai/login") != null)
        assertEquals(2, consulted)
    }

    @Test
    fun `no default global cookie manager source exists`() {
        // The process-wide CookieManager is shared between members, so the
        // cookie source is injection-only; a default implementation must
        // not come back under this name.
        val failure =
            runCatching {
                Class.forName(
                    "com.yugahashimoto.andcode.feature.room.bridge.CookieManagerMusedCookieHeaderSource",
                )
            }.exceptionOrNull()
        assertTrue(failure is ClassNotFoundException)
    }

    @Test
    fun `capture reads the cookie header from the login source`() {
        val urls = mutableListOf<String>()
        val captured =
            MusedLoginCapture.capture(
                source = { url ->
                    urls += url
                    "hatch_sess=abc123"
                },
            )
        assertTrue(captured != null)
        assertEquals(listOf(MusedLoginCapture.LOGIN_URL), urls)
        assertNull(MusedLoginCapture.capture(source = { null }))
    }

    @Test
    fun `login import passes the cookie on stdin only`() {
        val plan = MusedInstallPlan.forMember("member-a") ?: error("plan")
        val secret = MusedSessionSecret.fromCookieHeader("hatch_sess=topsecret") ?: error("secret")
        val fileSystem = FakeGuestFileSystem()
        var seenSpec: MusedCommandSpec? = null
        val stdin = ByteArrayOutputStream()
        val importer =
            MusedLoginImporter(fileSystem) { spec, writeStdin ->
                seenSpec = spec
                writeStdin(stdin)
                0
            }

        val result = importer.importSession(plan, secret)

        assertEquals(MusedLoginResult.Success, result)
        assertEquals("hatch_sess=topsecret\n", stdin.toString(Charsets.UTF_8.name()))
        val spec = seenSpec ?: error("runner must be called")
        assertEquals(listOf("/usr/local/bin/mused", "login", "--manual"), spec.command)
        assertFalse(spec.command.any { it.contains("topsecret") })
        assertFalse(spec.environment.values.any { it.contains("topsecret") })
        assertEquals(plan.guestConfigDir, spec.environment["MUSED_CONFIG_DIR"])
        assertTrue(plan.guestConfigDir in fileSystem.directories)
    }

    @Test
    fun `login failures are classified without leaking the cookie`() {
        val plan = MusedInstallPlan.forMember("member-a") ?: error("plan")
        val secret = MusedSessionSecret.fromCookieHeader("hatch_sess=topsecret") ?: error("secret")

        val rejected =
            MusedLoginImporter(FakeGuestFileSystem()) { _, _ -> 3 }
                .importSession(plan, secret)
        assertTrue(rejected is MusedLoginResult.Failure)
        rejected as MusedLoginResult.Failure
        assertEquals(MusedLoginFailure.PROCESS_FAILED, rejected.kind)
        assertEquals(3, rejected.exitCode)
        assertFalse(rejected.message.contains("topsecret"))

        val runnerFails =
            MusedLoginImporter(FakeGuestFileSystem()) { _, _ -> throw IOException("no proot") }
                .importSession(plan, secret)
        assertEquals(
            MusedLoginFailure.RUNNER_FAILED,
            (runnerFails as MusedLoginResult.Failure).kind,
        )

        val configFails =
            MusedLoginImporter(FakeGuestFileSystem().apply { failWrites = true }) { _, _ -> 0 }
                .importSession(plan, secret)
        assertEquals(
            MusedLoginFailure.CONFIG_DIR_FAILED,
            (configFails as MusedLoginResult.Failure).kind,
        )
    }
}
