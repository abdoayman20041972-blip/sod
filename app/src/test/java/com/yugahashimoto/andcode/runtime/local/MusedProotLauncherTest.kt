package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.feature.room.bridge.MusedChecksum
import com.yugahashimoto.andcode.feature.room.bridge.MusedPaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Mused launcher hardening: installer/launcher home-key equality, pinned
 * binary-hash discovery, and the bind-masking command shape. No PRoot or
 * device involved; nested-bind behavior on device remains unverified.
 */
class MusedProotLauncherTest {
    @Test
    fun `launcher home derivation equals installer derivation`() {
        val uuid = "123E4567-E89B-12D3-A456-426614174000"
        assertEquals(MusedPaths.guestHome(uuid), musedGuestHome(uuid))
        assertEquals("/root/agents/external-muse/${uuid.lowercase()}", musedGuestHome(uuid))
        assertEquals(MusedPaths.guestHome("member-a"), musedGuestHome("member-a"))
        // Ids that cannot name a home refuse instead of being rewritten
        // onto another member's home by a sanitizer.
        assertNull(musedGuestHome("a b"))
        assertNull(musedGuestHome(""))
        assertNull(musedGuestHome("../member-a"))
        assertNull(musedGuestHome("-lead"))
    }

    @Test
    fun `discovery accepts only the pinned binary bytes`() {
        val rootfs = Files.createTempDirectory("mused-launcher-rootfs").toFile()
        try {
            val binary = ByteArray(128) { it.toByte() }
            val planted = ByteArray(128) { (it + 1).toByte() }
            val home = "/root/agents/external-muse/member-a"

            fun place(
                guestPath: String,
                bytes: ByteArray,
            ) {
                val file = File(rootfs, guestPath.removePrefix("/"))
                file.parentFile?.mkdirs()
                file.writeBytes(bytes)
                file.setExecutable(true, true)
            }
            // Planted at the first candidate, genuine later: genuine wins.
            place("/usr/local/bin/mused", planted)
            place("$home/.local/bin/mused", binary)
            assertEquals(
                "$home/.local/bin/mused",
                discoverVerifiedMusedGuestPath(
                    rootfs,
                    configuredPath = "",
                    guestHome = home,
                    expectedSha256 = MusedChecksum.sha256Hex(binary),
                    expectedSizeBytes = binary.size.toLong(),
                ),
            )
            // Configured path is the only candidate, and a planted binary
            // there is refused outright.
            assertNull(
                discoverVerifiedMusedGuestPath(
                    rootfs,
                    configuredPath = "/usr/local/bin/mused",
                    guestHome = home,
                    expectedSha256 = MusedChecksum.sha256Hex(binary),
                    expectedSizeBytes = binary.size.toLong(),
                ),
            )
            // Wrong size never hashes.
            assertNull(
                discoverVerifiedMusedGuestPath(
                    rootfs,
                    configuredPath = "$home/.local/bin/mused",
                    guestHome = home,
                    expectedSha256 = MusedChecksum.sha256Hex(binary),
                    expectedSizeBytes = binary.size.toLong() + 1,
                ),
            )
        } finally {
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun `proot command masks other homes and binds only this member`() {
        val home = "/root/agents/external-muse/member-a"
        val command =
            musedProotCommand(
                prootPath = "/data/proot",
                rootfsPath = "/data/rootfs",
                maskRootPath = "/data/mask/member-a/root",
                maskHomePath = "/data/mask/member-a/home",
                hostHomePath = "/data/rootfs/root/agents/external-muse/member-a",
                guestHome = home,
                privateTmpPath = "/data/mused-tmp/member-a",
                guestBinaryPath = "/usr/local/bin/mused",
                hostBinaryPath = "/data/rootfs/usr/local/bin/mused",
            )
        val binds =
            command.windowed(2).filter { it[0] == "-b" }.map { it[1] }
        // Masks first, then only this member's home and private tmp.
        assertEquals(
            listOf(
                "/dev",
                "/proc",
                "/sys",
                "/system",
                "/data/mask/member-a/root:/root",
                "/data/mask/member-a/home:/home",
                "/data/rootfs/root/agents/external-muse/member-a:$home",
                "/data/mused-tmp/member-a:/tmp",
            ),
            binds,
        )
        assertFalse("no workspace bind", binds.any { it.contains("workspace") })
        assertEquals(listOf("/usr/local/bin/mused", "acp"), command.takeLast(2))
        assertTrue(command.containsAll(listOf("-w", home)))
    }

    @Test
    fun `binary under root outside the home is bound back over the mask`() {
        val home = "/root/agents/external-muse/member-a"
        val command =
            musedProotCommand(
                prootPath = "/data/proot",
                rootfsPath = "/data/rootfs",
                maskRootPath = "/data/mask/member-a/root",
                maskHomePath = "/data/mask/member-a/home",
                hostHomePath = "/data/rootfs/root/agents/external-muse/member-a",
                guestHome = home,
                privateTmpPath = "/data/mused-tmp/member-a",
                guestBinaryPath = "/root/.local/bin/mused",
                hostBinaryPath = "/data/rootfs/root/.local/bin/mused",
            )
        val binds =
            command.windowed(2).filter { it[0] == "-b" }.map { it[1] }
        assertTrue(binds.contains("/data/rootfs/root/.local/bin/mused:/root/.local/bin/mused"))
        // Mask still precedes the binary bind.
        assertTrue(
            binds.indexOf("/data/mask/member-a/root:/root") <
                binds.indexOf("/data/rootfs/root/.local/bin/mused:/root/.local/bin/mused"),
        )
    }
}
