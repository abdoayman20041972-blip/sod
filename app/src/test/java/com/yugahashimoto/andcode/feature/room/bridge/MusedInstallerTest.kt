package com.yugahashimoto.andcode.feature.room.bridge

import com.yugahashimoto.andcode.feature.room.vault.HomeWipeRootfsState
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
import java.nio.file.LinkOption

/**
 * Mused install/sign-in layer: derivation, checksum, escaping-path
 * rejection, install classification, and cookie-over-stdin handling.
 * Everything runs against fakes; no device, network, or account involved.
 */
@Suppress("LargeClass") // Installer cases kept together: pin, archive, and placement.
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
        val privateDirectories = mutableSetOf<String>()
        var failWrites = false
        var failDeletes = false

        override fun isExecutableFile(guestPath: String): Boolean = guestPath in files

        override fun readHeader(
            guestPath: String,
            maxBytes: Int,
        ): ByteArray? = files[guestPath]?.copyOf(minOf(maxBytes, files.getValue(guestPath).size))

        override fun readFile(
            guestPath: String,
            maxBytes: Int,
        ): ByteArray? = files[guestPath]?.takeIf { it.size <= maxBytes }?.copyOf()

        override fun ensureDirectory(guestPath: String): Boolean {
            if (failWrites) return false
            directories += guestPath
            return true
        }

        override fun ensurePrivateDirectory(guestPath: String): Boolean {
            if (failWrites) return false
            directories += guestPath
            privateDirectories += guestPath
            return true
        }

        override fun writeExecutableAtomically(
            guestPath: String,
            bytes: ByteArray,
        ): Boolean = writeFileAtomically(guestPath, bytes, executable = true)

        override fun writeFileAtomically(
            guestPath: String,
            bytes: ByteArray,
            executable: Boolean,
        ): Boolean {
            if (failWrites) return false
            files[guestPath] = bytes
            return true
        }

        override fun deleteRecursively(guestPath: String): Boolean {
            if (failDeletes) return false
            files.keys.removeIf { it == guestPath || it.startsWith("$guestPath/") }
            directories.removeIf { it == guestPath || it.startsWith("$guestPath/") }
            privateDirectories.removeIf { it == guestPath || it.startsWith("$guestPath/") }
            return true
        }
    }

    private fun planFor(
        archive: ByteArray,
        memberId: String = "member-a",
        configuredGuestPath: String = "",
    ): MusedInstallPlan =
        MusedInstallPlan.forProfile(
            profileId = memberId,
            configuredGuestPath = configuredGuestPath,
            downloadUrl = "https://example.invalid/mused.tar.gz",
            assetName = "mused.tar.gz",
            expectedArchiveSha256 = MusedChecksum.sha256Hex(archive),
            expectedBinarySha256 = MusedChecksum.sha256Hex(elfHeader()),
        ) ?: error("test plan must build")

    /** Plan whose pinned binary is the fake ELF, with that binary installed. */
    private fun verifiedSetup(): Pair<MusedInstallPlan, FakeGuestFileSystem> {
        val plan = planFor("fake-archive".toByteArray())
        val fileSystem = FakeGuestFileSystem()
        fileSystem.files[MUSED_DEFAULT_GUEST_BINARY_PATH] = elfHeader()
        return plan to fileSystem
    }

    // --- Derivation -------------------------------------------------------

    @Test
    fun `each account profile gets its own home config dir and environment`() {
        val planA = MusedInstallPlan.forProfile("member-a") ?: error("plan a")
        val planB = MusedInstallPlan.forProfile("member-b") ?: error("plan b")

        assertEquals("/root/agents/external-muse/member-a", planA.guestHome)
        assertEquals("/root/agents/external-muse/member-a/.config/mused", planA.guestConfigDir)
        assertEquals(planA.guestConfigDir, planA.environment["MUSED_CONFIG_DIR"])
        assertEquals(planA.guestHome, planA.environment["HOME"])
        assertNotEquals(planA.guestConfigDir, planB.guestConfigDir)
        assertNotEquals(planA.environment, planB.environment)
        assertEquals(MUSED_DEFAULT_GUEST_BINARY_PATH, planA.guestBinaryPath)
        assertEquals(MusedReleasePin.DOWNLOAD_URL, planA.downloadUrl)
        assertEquals(MusedReleasePin.ARCHIVE_SHA256, planA.expectedArchiveSha256)
        assertEquals(MusedReleasePin.BINARY_SHA256, planA.expectedBinarySha256)
        assertEquals("/usr/local/bin/mused.sod-pin", planA.sidecarGuestPath)
    }

    @Test
    fun `command specs carry subcommands and no secret`() {
        val plan = MusedInstallPlan.forProfile("member-a") ?: error("plan")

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
    fun `profile ids that could escape the home root are rejected`() {
        val escaping = listOf("../etc", "a/b", "a\\b", "", "   ", ".hidden", "a..b", "a b", "..", "a/b/c", "-lead")
        escaping.forEach { memberId ->
            assertNull("id '$memberId' must be rejected", MusedPaths.homeSegment(memberId))
            assertNull(MusedInstallPlan.forProfile(memberId))
        }
        assertEquals("member-a_1.2", MusedPaths.homeSegment("Member-A_1.2"))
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
        val sidecar =
            MusedSidecar.parse(
                fileSystem.files["/usr/local/bin/mused.sod-pin"]?.toString(Charsets.UTF_8),
            ) ?: error("sidecar written")
        assertEquals(MusedReleasePin.VERSION, sidecar.version)
        assertEquals(MusedChecksum.sha256Hex(binary), sidecar.binarySha256)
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
    fun `already installed hash-verified mused is discovered without downloading`() {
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

        val result = installer.install(planFor("fake-archive".toByteArray()))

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
    fun `invalid profile id and configured path fail before any download`() {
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
            MusedInstallFailure.INVALID_PROFILE_ID,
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
        val (plan, fileSystem) = verifiedSetup()
        val secret = MusedSessionSecret.fromCookieHeader("hatch_sess=topsecret") ?: error("secret")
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
        assertTrue(plan.guestHome in fileSystem.privateDirectories)
        assertTrue(plan.guestConfigDir in fileSystem.privateDirectories)
    }

    @Test
    fun `login failures are classified without leaking the cookie`() {
        val (plan, verifiedFileSystem) = verifiedSetup()
        val secret = MusedSessionSecret.fromCookieHeader("hatch_sess=topsecret") ?: error("secret")

        val rejected =
            MusedLoginImporter(verifiedFileSystem) { _, _ -> 3 }
                .importSession(plan, secret)
        assertTrue(rejected is MusedLoginResult.Failure)
        rejected as MusedLoginResult.Failure
        assertEquals(MusedLoginFailure.PROCESS_FAILED, rejected.kind)
        assertEquals(3, rejected.exitCode)
        assertFalse(rejected.message.contains("topsecret"))

        val runnerFails =
            MusedLoginImporter(verifiedFileSystem) { _, _ -> throw IOException("no proot") }
                .importSession(plan, secret)
        assertEquals(
            MusedLoginFailure.RUNNER_FAILED,
            (runnerFails as MusedLoginResult.Failure).kind,
        )

        val configFails =
            MusedLoginImporter(verifiedFileSystem.apply { failWrites = true }) { _, _ -> 0 }
                .importSession(plan, secret)
        assertEquals(
            MusedLoginFailure.CONFIG_DIR_FAILED,
            (configFails as MusedLoginResult.Failure).kind,
        )
    }

    // --- Binary trust gate, sidecar, wipe (blockers 16, 19, 20) -----------

    @Test
    fun `planted aarch64 elf with wrong hash is never discovered or given the cookie`() {
        val plan = planFor("fake-archive".toByteArray())
        val planted = elfHeader() + byteArrayOf(0x42) // right header, wrong bytes
        val fileSystem = FakeGuestFileSystem()
        fileSystem.files[MUSED_DEFAULT_GUEST_BINARY_PATH] = planted
        val installer = MusedInstaller(fileSystem, { ByteArray(0) }, { _, _ -> null })

        assertNull(installer.discover(plan))
        assertFalse(installer.isTrustedBinary(plan, MUSED_DEFAULT_GUEST_BINARY_PATH))

        var runnerCalled = false
        val secret = MusedSessionSecret.fromCookieHeader("hatch_sess=topsecret") ?: error("secret")
        val result =
            MusedLoginImporter(fileSystem) { _, _ ->
                runnerCalled = true
                0
            }.importSession(plan, secret)
        assertFalse("cookie must not reach an unverified binary", runnerCalled)
        assertEquals(
            MusedLoginFailure.UNTRUSTED_BINARY,
            (result as MusedLoginResult.Failure).kind,
        )
        assertFalse(result.message.contains("topsecret"))
    }

    @Test
    fun `planted binary at the target is replaced by the pinned install`() {
        val archive = "fake-archive".toByteArray()
        val fileSystem = FakeGuestFileSystem()
        fileSystem.files[MUSED_DEFAULT_GUEST_BINARY_PATH] = elfHeader() + byteArrayOf(0x42)
        val installer = MusedInstaller(fileSystem, { archive }, { _, _ -> elfHeader() })

        val result = installer.install(planFor(archive))

        assertTrue(result is MusedInstallResult.Installed)
        assertArrayEquals(elfHeader(), fileSystem.files.getValue(MUSED_DEFAULT_GUEST_BINARY_PATH))
    }

    @Test
    fun `extracted binary with wrong hash is discarded`() {
        val archive = "fake-archive".toByteArray()
        val fileSystem = FakeGuestFileSystem()
        val installer =
            MusedInstaller(fileSystem, { archive }, { _, _ -> elfHeader() + byteArrayOf(0x42) })

        val result = installer.install(planFor(archive))

        assertEquals(
            MusedInstallFailure.BINARY_HASH_MISMATCH,
            (result as MusedInstallResult.Failure).kind,
        )
        assertTrue(fileSystem.files.isEmpty())
    }

    @Test
    fun `newer than pin binary with matching sidecar is refused not downgraded`() {
        val archive = "fake-archive".toByteArray()
        val newerBinary = elfHeader() + byteArrayOf(0x43)
        val fileSystem = FakeGuestFileSystem()
        fileSystem.files[MUSED_DEFAULT_GUEST_BINARY_PATH] = newerBinary
        fileSystem.files["/usr/local/bin/mused.sod-pin"] =
            MusedSidecar(
                version = "99.0.0",
                binarySha256 = MusedChecksum.sha256Hex(newerBinary),
                archiveSha256 = MusedChecksum.sha256Hex(archive),
            ).format().toByteArray(Charsets.UTF_8)
        var downloads = 0
        val installer =
            MusedInstaller(
                fileSystem,
                {
                    downloads++
                    archive
                },
                { _, _ -> elfHeader() },
            )

        val result = installer.install(planFor(archive))

        assertEquals(
            MusedInstallFailure.BINARY_NEWER_THAN_PIN,
            (result as MusedInstallResult.Failure).kind,
        )
        assertEquals(0, downloads)
        assertArrayEquals(newerBinary, fileSystem.files.getValue(MUSED_DEFAULT_GUEST_BINARY_PATH))
    }

    @Test
    fun `older sidecar install is upgraded instead of frozen`() {
        val archive = "fake-archive".toByteArray()
        val oldBinary = elfHeader() + byteArrayOf(0x44)
        val fileSystem = FakeGuestFileSystem()
        fileSystem.files[MUSED_DEFAULT_GUEST_BINARY_PATH] = oldBinary
        fileSystem.files["/usr/local/bin/mused.sod-pin"] =
            MusedSidecar(
                version = "0.1.0",
                binarySha256 = MusedChecksum.sha256Hex(oldBinary),
                archiveSha256 = MusedChecksum.sha256Hex(archive),
            ).format().toByteArray(Charsets.UTF_8)
        val installer = MusedInstaller(fileSystem, { archive }, { _, _ -> elfHeader() })

        val result = installer.install(planFor(archive))

        assertTrue(result is MusedInstallResult.Installed)
        assertArrayEquals(elfHeader(), fileSystem.files.getValue(MUSED_DEFAULT_GUEST_BINARY_PATH))
        val sidecar =
            MusedSidecar.parse(fileSystem.files["/usr/local/bin/mused.sod-pin"]?.toString(Charsets.UTF_8))
                ?: error("sidecar refreshed")
        assertEquals(MusedReleasePin.VERSION, sidecar.version)
    }

    @Test
    fun `sidecar parse is strict and version comparison is numeric`() {
        val sidecar =
            MusedSidecar("0.2.2", "a".repeat(64), "b".repeat(64))
        assertEquals(sidecar, MusedSidecar.parse(sidecar.format()))
        assertNull(MusedSidecar.parse(null))
        assertNull(MusedSidecar.parse("version=0.2.2\nbinary_sha256=xyz\narchive_sha256=" + "b".repeat(64)))
        assertNull(MusedSidecar.parse("version=v0.2.2\nbinary_sha256=" + "a".repeat(64) + "\narchive_sha256=" + "b".repeat(64)))
        assertTrue(MusedSidecar.compareVersions("0.10.0", "0.2.2") > 0)
        assertTrue(MusedSidecar.compareVersions("0.2.2", "0.2.10") < 0)
        assertEquals(0, MusedSidecar.compareVersions("1.0", "1.0.0"))
        assertTrue(sidecar.isNewerThan("0.2.1"))
        assertFalse(sidecar.isNewerThan("0.2.2"))
    }

    @Test
    fun `home key derivation is the single shared rule`() {
        // Installer plan, MusedPaths, and (by construction) the launcher all
        // derive from this key; a UUID profile id maps to itself lowercased.
        val uuid = "123E4567-E89B-12D3-A456-426614174000"
        assertEquals(uuid.lowercase(), MusedPaths.homeKey(uuid))
        assertEquals(
            "/root/agents/external-muse/${uuid.lowercase()}",
            MusedPaths.guestHome(uuid),
        )
        assertEquals(
            MusedPaths.guestHome(uuid),
            (MusedInstallPlan.forProfile(uuid) ?: error("plan")).guestHome,
        )
        // Ids a rewriting sanitizer would map onto another home are refused.
        assertNull(MusedPaths.homeKey("a b"))
        assertNull(MusedPaths.homeKey(""))
        assertNull(MusedPaths.guestHome("../member-a"))
    }

    @Test
    fun `guest home wipe deletes only the per-account home shape`() {
        val fileSystem = FakeGuestFileSystem()
        val home = "/root/agents/external-muse/member-a"
        fileSystem.files["$home/.config/mused/session"] = "cookie".toByteArray()
        fileSystem.files["/root/agents/external-muse/member-b/.config/mused/session"] =
            "other".toByteArray()
        fileSystem.directories += home

        val result = GuestHomeWipe.wipeMusedProfileHome(fileSystem, "member-a")

        assertEquals(GuestHomeWipeResult.Wiped(home), result)
        assertFalse(fileSystem.files.keys.any { it.startsWith("$home/") })
        assertTrue(fileSystem.files.keys.any { it.contains("member-b") })

        // Anything that is not exactly a per-member home is refused untouched.
        for (refused in listOf("/root", "/root/agents", "/root/agents/external-muse", "/usr/local/bin", "$home/.config")) {
            val outcome = GuestHomeWipe.wipeGuestHome(fileSystem, refused)
            assertTrue("$refused must be refused", outcome is GuestHomeWipeResult.Refused)
        }
        assertTrue(GuestHomeWipe.wipeMusedProfileHome(fileSystem, "../escape") is GuestHomeWipeResult.Refused)
        assertTrue(MusedPaths.isMemberGuestHome("/root/agents/instinct-telegram/member-a"))
        assertFalse(MusedPaths.isMemberGuestHome("/root/agents/external-muse"))
    }

    @Test
    fun `rootfs wipe removes session files but not symlink targets`() {
        val rootfs = Files.createTempDirectory("mused-rootfs").toFile()
        val outside = Files.createTempDirectory("mused-outside").toFile()
        try {
            val fileSystem = RootfsMusedGuestFileSystem(rootfs)
            val home = "/root/agents/external-muse/member-a"
            assertTrue(fileSystem.ensurePrivateDirectory("$home/.config/mused"))
            assertTrue(
                fileSystem.writeFileAtomically(
                    "$home/.config/mused/session",
                    "cookie".toByteArray(),
                    executable = false,
                ),
            )
            val outsideFile = File(outside, "keep.txt").apply { writeText("keep") }
            Files.createSymbolicLink(
                File(rootfs, "root/agents/external-muse/member-a/link").toPath(),
                outside.toPath(),
            )

            val result = GuestHomeWipe.wipeGuestHome(fileSystem, home)

            assertTrue(result is GuestHomeWipeResult.Wiped)
            assertFalse(File(rootfs, "root/agents/external-muse/member-a").exists())
            assertTrue("symlink target must survive", outsideFile.exists())
        } finally {
            rootfs.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    // --- External cleanup: unified profile key, legacy homes, failure ---

    @Test
    fun `cleanup wipes profile and legacy member homes plus config and token claims`() {
        val fileSystem = FakeGuestFileSystem()
        // The real session lives under the profile key (launch/install);
        // older wiring may also have left one under the member key.
        val homes =
            listOf(
                "/root/agents/external-muse/profile-1/.config/mused/session",
                "/root/agents/external-instinct/profile-1/instinct.session",
                "/root/agents/external-muse/member-1/.config/mused/session",
                "/root/agents/external-instinct/member-1/instinct.session",
                "/root/agents/external-muse/profile-2/.config/mused/session",
            )
        homes.forEach { fileSystem.files[it] = "secret".toByteArray() }
        val removedConfigs = mutableListOf<String>()
        val releasedClaims = mutableListOf<String>()

        val cleaned =
            ExternalMemberCleanup.clean(
                fileSystem = fileSystem,
                target = ExternalCleanupTarget(memberId = "member-1", profileId = "profile-1"),
                removeExternalConfig = {
                    removedConfigs += it
                    true
                },
                releaseTokenClaims = { releasedClaims += it },
            )

        assertTrue(cleaned)
        assertEquals(
            listOf("/root/agents/external-muse/profile-2/.config/mused/session"),
            fileSystem.files.keys.toList(),
        )
        assertEquals(listOf("profile-1"), removedConfigs)
        assertEquals(listOf("member-1", "profile-1"), releasedClaims)
    }

    @Test
    fun `cleanup reports failure when a home wipe or config removal fails`() {
        val fileSystem = FakeGuestFileSystem()
        fileSystem.files["/root/agents/external-muse/profile-1/.config/mused/session"] =
            "cookie".toByteArray()
        fileSystem.failDeletes = true

        val wipeFailed =
            ExternalMemberCleanup.clean(
                fileSystem = fileSystem,
                target = ExternalCleanupTarget(memberId = "member-1", profileId = "profile-1"),
                removeExternalConfig = { true },
                releaseTokenClaims = {},
            )
        assertFalse("a failed wipe must not report success", wipeFailed)
        assertTrue(fileSystem.files.isNotEmpty())

        fileSystem.failDeletes = false
        val configFailed =
            ExternalMemberCleanup.clean(
                fileSystem = fileSystem,
                target = ExternalCleanupTarget(memberId = "member-1", profileId = "profile-1"),
                removeExternalConfig = { false },
                releaseTokenClaims = {},
            )
        assertFalse("a failed config removal must not report success", configFailed)
    }

    @Test
    fun `cleanup keeps a shared profile's homes and config, wipes only legacy member homes`() {
        val fileSystem = FakeGuestFileSystem()
        fileSystem.files["/root/agents/external-muse/profile-1/.config/mused/session"] =
            "shared".toByteArray()
        fileSystem.files["/root/agents/external-muse/member-1/.config/mused/session"] =
            "legacy".toByteArray()
        var configRemovals = 0
        val releasedClaims = mutableListOf<String>()

        val cleaned =
            ExternalMemberCleanup.clean(
                fileSystem = fileSystem,
                target =
                    ExternalCleanupTarget(
                        memberId = "member-1",
                        profileId = "profile-1",
                        wipeProfileHomes = false,
                        removeExternalConfig = false,
                        // Profile-user count said a sibling remains: the
                        // profile-keyed token claims are the sibling's
                        // now and must not be released under it.
                        releaseProfileClaims = false,
                    ),
                removeExternalConfig = {
                    configRemovals++
                    true
                },
                releaseTokenClaims = { releasedClaims += it },
            )

        assertTrue(cleaned)
        assertEquals(
            listOf("/root/agents/external-muse/profile-1/.config/mused/session"),
            fileSystem.files.keys.toList(),
        )
        assertEquals(0, configRemovals)
        assertEquals(listOf("member-1"), releasedClaims)
    }

    @Test
    fun `cleanup with no runtime installed still removes config and token claims`() {
        val removedConfigs = mutableListOf<String>()
        val releasedClaims = mutableListOf<String>()

        val cleaned =
            ExternalMemberCleanup.clean(
                fileSystem = null,
                target = ExternalCleanupTarget(memberId = "member-1", profileId = "profile-1"),
                removeExternalConfig = {
                    removedConfigs += it
                    true
                },
                releaseTokenClaims = { releasedClaims += it },
                rootfsState = HomeWipeRootfsState.NO_RUNTIME,
            )

        assertTrue(cleaned)
        assertEquals(listOf("profile-1"), removedConfigs)
        assertEquals(listOf("member-1", "profile-1"), releasedClaims)
    }

    @Test
    fun `rootfs delete unlinks a symlinked home itself and never its sibling target`() {
        val rootfs = Files.createTempDirectory("mused-rootfs").toFile()
        try {
            val fileSystem = RootfsMusedGuestFileSystem(rootfs)
            // Sibling member's live session home inside the same rootfs:
            // canonicalizing the symlinked home would resolve inside the
            // rootfs and delete the sibling instead of the link.
            val sibling = File(rootfs, "root/agents/external-muse/member-b/.config/mused")
            sibling.mkdirs()
            val siblingSession = File(sibling, "session").apply { writeText("cookie") }
            val homeLink = File(rootfs, "root/agents/external-muse/member-a")
            Files.createSymbolicLink(
                homeLink.toPath(),
                File(rootfs, "root/agents/external-muse/member-b").toPath(),
            )

            assertTrue(fileSystem.deleteRecursively("/root/agents/external-muse/member-a"))

            assertFalse(Files.exists(homeLink.toPath(), LinkOption.NOFOLLOW_LINKS))
            assertTrue("sibling session must survive", siblingSession.exists())
            assertEquals("cookie", siblingSession.readText())
        } finally {
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun `rootfs delete refuses a symlinked intermediate and deletes nothing`() {
        val rootfs = Files.createTempDirectory("mused-rootfs").toFile()
        val outside = Files.createTempDirectory("mused-outside").toFile()
        try {
            val fileSystem = RootfsMusedGuestFileSystem(rootfs)
            val outsideHome = File(outside, "member-a").apply { mkdirs() }
            val outsideSession = File(outsideHome, "session").apply { writeText("cookie") }
            File(rootfs, "root/agents").mkdirs()
            // The tool directory itself is a symlink out of the rootfs.
            Files.createSymbolicLink(
                File(rootfs, "root/agents/external-muse").toPath(),
                outside.toPath(),
            )

            assertFalse(fileSystem.deleteRecursively("/root/agents/external-muse/member-a"))

            assertTrue("nothing behind a symlinked intermediate may be deleted", outsideSession.exists())
            assertTrue(Files.isSymbolicLink(File(rootfs, "root/agents/external-muse").toPath()))
        } finally {
            rootfs.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test
    fun `cleanup with corrupt rootfs state fails instead of false succeeding`() {
        val removedConfigs = mutableListOf<String>()
        val releasedClaims = mutableListOf<String>()

        // Null filesystem + corrupt metadata: a session home may still
        // be live in the rootfs, so the cleanup must answer failure
        // (setup/claims still go), never a false successful deletion.
        val corrupt =
            ExternalMemberCleanup.clean(
                fileSystem = null,
                target = ExternalCleanupTarget(memberId = "member-1", profileId = "profile-1"),
                removeExternalConfig = {
                    removedConfigs += it
                    true
                },
                releaseTokenClaims = { releasedClaims += it },
                rootfsState = HomeWipeRootfsState.CORRUPT,
            )
        assertFalse(corrupt)
        assertEquals(listOf("profile-1"), removedConfigs)
        assertEquals(listOf("member-1", "profile-1"), releasedClaims)

        // The default state is fail-closed too: a caller that cannot
        // prove no runtime exists does not get a silent skip.
        val unproven =
            ExternalMemberCleanup.clean(
                fileSystem = null,
                target = ExternalCleanupTarget(memberId = "member-1", profileId = "profile-1"),
                removeExternalConfig = { true },
                releaseTokenClaims = {},
            )
        assertFalse(unproven)
    }
}
