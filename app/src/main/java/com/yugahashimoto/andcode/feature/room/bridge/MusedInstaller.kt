package com.yugahashimoto.andcode.feature.room.bridge

import com.yugahashimoto.andcode.feature.room.MUSED_DISCOVERY_PATHS
import com.yugahashimoto.andcode.feature.room.vault.HomeWipeRootfsState
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/*
 * In-app install + sign-in layer for the external:muse member (mused).
 *
 * Why this exists: mused is the only bridge that gives the owner's personal
 * Muse an aarch64 native binary, ACP over stdio, and local tools, but it has
 * no multi-account support of its own (one account per config directory) and
 * until now Sōd expected the owner to install and sign it in by hand inside
 * PRoot. This layer removes that manual step as far as code alone can:
 *
 *  1. Discovery: an already-installed mused is found in the well-known PRoot
 *     locations (the same list the launcher uses) and accepted only when it
 *     is an aarch64 ELF whose full SHA-256 equals the pinned binary digest
 *     ([MusedReleasePin.BINARY_SHA256]). An executable with the right header
 *     but any other bytes — planted by a compromised member in the shared
 *     rootfs, or a different version — is never trusted and never receives
 *     the session cookie.
 *  2. Install: otherwise a pinned upstream release archive is downloaded,
 *     verified against its published SHA-256, and the single `mused` binary
 *     inside (itself verified against the pinned binary digest) is written
 *     into the rootfs through [MusedGuestFileSystem], together with a
 *     version sidecar ([MusedSidecar]) recording what Sōd installed, so a
 *     later pin bump upgrades the old binary instead of freezing it and a
 *     newer-than-pin binary is refused rather than silently downgraded.
 *  3. Per-account isolation: every dedicated account profile gets its own
 *     HOME and its own `MUSED_CONFIG_DIR` derived from the profile id — the
 *     one home key install, sign-in, launch, and deletion all share — so
 *     two Muse accounts can run as two members without sharing a session.
 *  4. Sign-in: the session cookie captured from the member's isolated
 *     WebView login is handed to `mused login --manual` over stdin only.
 *     The cookie never appears in process arguments, environment, result
 *     messages, or logs; [MusedSessionSecret] cannot even print itself.
 *     There is deliberately no default cookie source: Android's global
 *     CookieManager is process-wide and shared between members, so the
 *     caller must inject a source bound to the member's own WebView
 *     profile (see [MusedCookieHeaderSource]).
 *
 * Honest limits: nothing here has run on a device or against a dedicated
 * Muse account yet. The PRoot command wrapping (proot flags, binds) stays
 * with the runtime layer behind [MusedCommandRunner], WebView profile
 * isolation stays with the UI that owns the login WebView, and mused itself
 * is an unofficial bridge using the account's web session cookies, which
 * upstream warns may violate Muse's terms and risk restriction or ban.
 * Dedicated accounts only, never the owner's main account.
 *
 * Isolation limit (explicit): per-member homes and the launcher's bind
 * masking are organizational isolation, not a security boundary against a
 * compromised member. Every PRoot process runs under the app's single
 * Android UID with fake root on a shared rootfs; a member with code
 * execution can still read `/proc/PID/environ` of sibling processes, write
 * shared rootfs locations, and read anything not masked by a bind. The
 * binary-hash gate above is what keeps a planted `mused` from receiving a
 * cookie or being launched; it does not make the rootfs safe. See
 * docs/UNIFIED_MEMBERS.md.
 */

/**
 * The pinned upstream release. Verified 2026-12-26 against GitHub: v0.2.2
 * (published 2026-12-23) is the latest release of yodeput/mused; the
 * aarch64 Linux asset below carries this digest both in the release's
 * SHA256SUMS.txt and in the GitHub API asset record, and a downloaded copy
 * hashed to the same value. The archive contains exactly one entry, the
 * `mused` binary (statically linked aarch64 musl ELF). Bump version, asset
 * name, and digest together, from the published SHA256SUMS.txt of the new
 * release — never from a locally computed hash alone.
 */
object MusedReleasePin {
    const val VERSION = "0.2.2"
    const val TAG = "v0.2.2"
    const val ASSET_NAME = "mused-0.2.2-aarch64-unknown-linux-musl.tar.gz"
    const val DOWNLOAD_URL =
        "https://github.com/yodeput/mused/releases/download/v0.2.2/" +
            "mused-0.2.2-aarch64-unknown-linux-musl.tar.gz"
    const val SHA256SUMS_URL =
        "https://github.com/yodeput/mused/releases/download/v0.2.2/SHA256SUMS.txt"
    const val ARCHIVE_SHA256 = "2879228d7382de3f2673e994bd443e751ac8d1ffec1e4b15a7e3ddb2b91be388"

    /**
     * SHA-256 of the `mused` binary inside the pinned archive, computed
     * 2026-12-26 from a downloaded copy whose archive digest matched
     * [ARCHIVE_SHA256] above (so the binary digest is anchored in the
     * published archive digest, not in a local build). This is the trust
     * anchor for discovery, cookie import, and launch: a binary whose bytes
     * hash to anything else is not mused as far as Sōd is concerned, however
     * it got into the rootfs. Bump together with [VERSION]/[ARCHIVE_SHA256].
     */
    const val BINARY_SHA256 = "3b9b2865931559395dae7dbba644c8c6ae0d9556b9ccfa984c95a8799dc9c647"

    /** Exact size of the pinned binary; a cheap pre-check before hashing. */
    const val BINARY_SIZE_BYTES = 8_922_056L

    /** The only entry inside the release archive. */
    const val ARCHIVE_BINARY_ENTRY = "mused"
}

/** Where an installed-by-Sōd mused lives in the guest; first discovery path. */
const val MUSED_DEFAULT_GUEST_BINARY_PATH = "/usr/local/bin/mused"

/**
 * Pure path/environment derivation for one mused member. No I/O: every rule
 * here is unit-tested, including rejection of ids and guest paths that try
 * to escape their root.
 */
object MusedPaths {
    /**
     * Guest root of the isolated external-muse homes. This mirrors the
     * runtime layer's layout (`AgentPaths.guestHome("external-muse", id)`,
     * used by MusedProotLauncher) so the HOME the launcher already creates
     * is the HOME this layer derives; keep the two in sync.
     */
    const val GUEST_HOME_ROOT = "/root/agents/external-muse"

    private const val MAX_MEMBER_SEGMENT_LENGTH = 64
    private const val MAX_GUEST_PATH_LENGTH = 512
    private val MEMBER_SEGMENT = Regex("^[a-z0-9][a-z0-9._-]*$")
    private val GUEST_PATH = Regex("^/[A-Za-z0-9._\\-/]+$")

    /**
     * The filesystem-safe segment for [profileId], or null when the id cannot
     * be used safely. Unlike a sanitizer, this rejects instead of rewriting:
     * an id containing `/`, `..`, spaces, or a leading dot names no member
     * home at all, so a crafted id can neither escape [GUEST_HOME_ROOT] nor
     * silently collide with another account's home. Lowercasing matches the
     * runtime layer's account-id handling (profile ids are UUIDs).
     */
    fun homeSegment(profileId: String): String? {
        val segment = profileId.trim().lowercase()
        if (segment.length !in 1..MAX_MEMBER_SEGMENT_LENGTH || !MEMBER_SEGMENT.matches(segment)) {
            return null
        }
        if (".." in segment || segment.endsWith(".")) return null
        return segment
    }

    /**
     * The home key for [profileId]: the one derivation the installer, the
     * login importer, the PRoot launcher, and deletion must all share. The
     * key is the dedicated account's profile id — never the member id,
     * which names a room row, not the account holding the session (keying
     * launch by profile and deletion by member once left the real session
     * home alive after the member was deleted). Never derive through the
     * runtime layer's rewriting sanitizer, which could map two ids onto
     * one home or one id onto a different home. A null key means no home
     * exists for the id and every layer must refuse, not improvise.
     */
    fun homeKey(profileId: String): String? = homeSegment(profileId)

    /** Guest HOME of [profileId]'s dedicated Muse account, or null if invalid. */
    fun guestHome(profileId: String): String? = homeSegment(profileId)?.let { "$GUEST_HOME_ROOT/$it" }

    /** Sidecar guest path recording what Sōd installed at [guestBinaryPath]. */
    fun sidecarGuestPath(guestBinaryPath: String): String = "$guestBinaryPath.sod-pin"

    /**
     * True only for a per-member guest home of the exact shape
     * `/root/agents/<tool>/<segment>` — the only shape [GuestHomeWipe] may
     * delete. `/root`, `/root/agents`, a tool root, or anything deeper or
     * shallower is refused, so a wiring mistake cannot turn member deletion
     * into a rootfs wipe.
     */
    fun isMemberGuestHome(guestHome: String): Boolean {
        if (!isSafeGuestPath(guestHome)) return false
        val segments = guestHome.split('/').drop(1)
        return segments.size == 4 &&
            segments[0] == "root" &&
            segments[1] == "agents" &&
            homeSegment(segments[2]) == segments[2] &&
            homeSegment(segments[3]) == segments[3]
    }

    /**
     * Guest `MUSED_CONFIG_DIR` of [profileId]: inside that account's own HOME,
     * so the session mused stores there is per-member by construction.
     */
    fun guestConfigDir(profileId: String): String? = guestHome(profileId)?.let(::configDirForHome)

    /** `MUSED_CONFIG_DIR` inside an already-derived [guestHome]. */
    internal fun configDirForHome(guestHome: String): String = "$guestHome/.config/mused"

    /**
     * Environment for every mused process of [profileId] (login, doctor, ACP
     * turn). `MUSED_CONFIG_DIR` is set explicitly rather than relying on the
     * `~/.config/mused` default, so isolation holds even if HOME handling
     * changes. No cookie or token ever belongs in this map.
     */
    fun environment(profileId: String): Map<String, String>? = guestHome(profileId)?.let(::environmentForHome)

    /** Environment rooted at an already-derived [home]; see [environment]. */
    internal fun environmentForHome(home: String): Map<String, String> =
        mapOf(
            "HOME" to home,
            "MUSED_CONFIG_DIR" to configDirForHome(home),
            "XDG_CONFIG_HOME" to "$home/.config",
            "XDG_CACHE_HOME" to "$home/.cache",
            "XDG_DATA_HOME" to "$home/.local/share",
            "XDG_STATE_HOME" to "$home/.local/state",
        )

    /**
     * True only for a plain absolute guest path: no traversal, no empty or
     * dot segments, no backslash, no shell syntax, no trailing slash. The
     * path is only ever used as an argv element and a rootfs-relative file,
     * never through a shell, but the strict shape keeps both uses safe.
     */
    fun isSafeGuestPath(path: String): Boolean {
        if (path.length !in 2..MAX_GUEST_PATH_LENGTH) return false
        if (!GUEST_PATH.matches(path) || path.endsWith("/")) return false
        return path.split('/').drop(1).none { it.isEmpty() || it == "." || it == ".." }
    }

    /**
     * Host file for [guestPath] inside [rootfs], or null when the path is
     * unsafe or resolves outside the rootfs (including through a symlinked
     * parent). This is the containment check every rootfs write must pass.
     */
    fun resolveInsideRootfs(
        rootfs: File,
        guestPath: String,
    ): File? {
        if (!isSafeGuestPath(guestPath)) return null
        val root = rootfs.canonicalFile
        val target = File(root, guestPath.removePrefix("/")).canonicalFile
        val inside = target.path == root.path || target.path.startsWith(root.path + File.separator)
        return if (inside) target else null
    }

    /**
     * Guest paths discovery checks, in order. A configured path is the only
     * candidate (mirroring the launcher's rule); otherwise the install
     * target, the well-known locations, and the member's own `~/.local/bin`.
     */
    fun discoveryCandidates(
        guestHome: String,
        configuredGuestPath: String = "",
    ): List<String> =
        if (configuredGuestPath.isNotBlank()) {
            listOf(configuredGuestPath.trim())
        } else {
            (listOf(MUSED_DEFAULT_GUEST_BINARY_PATH) + MUSED_DISCOVERY_PATHS + "$guestHome/.local/bin/mused")
                .distinct()
        }
}

/** ELF header check: is this really a 64-bit little-endian aarch64 binary? */
object MusedElf {
    private const val HEADER_BYTES_NEEDED = 20
    private const val ELFCLASS64 = 2
    private const val ELFDATA2LSB = 1

    /** e_machine value for AArch64. */
    private const val EM_AARCH64 = 0xB7

    fun isAarch64Executable(header: ByteArray): Boolean {
        if (header.size < HEADER_BYTES_NEEDED) return false
        val magicPrefix = header[0] == 0x7F.toByte() && header[1] == 'E'.code.toByte()
        val magic = magicPrefix && header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte()
        if (!magic) return false
        if (header[4].toInt() != ELFCLASS64 || header[5].toInt() != ELFDATA2LSB) return false
        val machine = (header[18].toInt() and 0xFF) or ((header[19].toInt() and 0xFF) shl 8)
        return machine == EM_AARCH64
    }
}

/** SHA-256 helpers for the pinned-archive check. */
object MusedChecksum {
    private val HEX_SHA256 = Regex("^[0-9a-f]{64}$")

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { byte -> "%02x".format(byte) }

    /**
     * True only when [bytes] hash to [expectedHex]. A malformed expected
     * value (wrong length, uppercase, non-hex) never verifies: a broken pin
     * must fail closed, not be normalized into acceptance.
     */
    fun verify(
        bytes: ByteArray,
        expectedHex: String,
    ): Boolean {
        if (!HEX_SHA256.matches(expectedHex)) return false
        val actual = MessageDigest.getInstance("SHA-256").digest(bytes)
        val expected =
            ByteArray(expectedHex.length / 2) { index ->
                expectedHex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
        return MessageDigest.isEqual(actual, expected)
    }
}

/** One guest command for one member: argv, environment, working directory. */
data class MusedCommandSpec(
    val command: List<String>,
    val environment: Map<String, String>,
    val guestWorkingDirectory: String,
)

/**
 * Everything needed to install and run mused for one dedicated account,
 * derived purely from its profile id (and an optional configured guest
 * path). Build with [forProfile]; a null result means the id or configured
 * path was rejected.
 */
data class MusedInstallPlan(
    val profileId: String,
    val guestHome: String,
    val guestConfigDir: String,
    val guestBinaryPath: String,
    val discoveryCandidates: List<String>,
    val downloadUrl: String,
    val assetName: String,
    val expectedArchiveSha256: String,
    val environment: Map<String, String>,
    /** SHA-256 the installed binary's bytes must hash to; see [MusedReleasePin.BINARY_SHA256]. */
    val expectedBinarySha256: String = MusedReleasePin.BINARY_SHA256,
) {
    /** Sidecar recording the Sōd-installed version beside [guestBinaryPath]. */
    val sidecarGuestPath: String get() = MusedPaths.sidecarGuestPath(guestBinaryPath)

    /**
     * ACP server for a room turn. Note the `acp` subcommand: bare `mused`
     * does not speak ACP, so the launcher must pass this argv (and
     * [environment]) instead of launching the binary with no arguments.
     * [binaryPath] is the hash-verified discovery result when it differs
     * from the install target; never pass an unverified path here.
     */
    fun acpSpec(binaryPath: String = guestBinaryPath): MusedCommandSpec =
        MusedCommandSpec(
            command = listOf(binaryPath, "acp"),
            environment = environment,
            guestWorkingDirectory = guestHome,
        )

    /**
     * Manual cookie import. The cookie itself is never part of this spec;
     * [MusedLoginImporter] writes it to the process's stdin, which upstream
     * `login --manual` reads to EOF when stdin is not a terminal.
     * [binaryPath] must be the hash-verified binary; the importer enforces
     * that itself and refuses to hand the cookie to anything else.
     */
    fun loginSpec(binaryPath: String = guestBinaryPath): MusedCommandSpec =
        MusedCommandSpec(
            command = listOf(binaryPath, "login", "--manual"),
            environment = environment,
            guestWorkingDirectory = guestHome,
        )

    /** Health/auth check that carries no secret; safe to run after login. */
    fun doctorSpec(binaryPath: String = guestBinaryPath): MusedCommandSpec =
        MusedCommandSpec(
            command = listOf(binaryPath, "doctor"),
            environment = environment,
            guestWorkingDirectory = guestHome,
        )

    companion object {
        fun forProfile(
            profileId: String,
            configuredGuestPath: String = "",
            downloadUrl: String = MusedReleasePin.DOWNLOAD_URL,
            assetName: String = MusedReleasePin.ASSET_NAME,
            expectedArchiveSha256: String = MusedReleasePin.ARCHIVE_SHA256,
            expectedBinarySha256: String = MusedReleasePin.BINARY_SHA256,
        ): MusedInstallPlan? {
            val segment = MusedPaths.homeSegment(profileId) ?: return null
            val configured = configuredGuestPath.trim()
            if (configured.isNotEmpty() && !MusedPaths.isSafeGuestPath(configured)) return null
            // The segment is already validated, so the home derivation is
            // the last rejection point; config dir and environment derive
            // from that home directly instead of re-validating the id.
            val home = MusedPaths.guestHome(segment) ?: return null
            return MusedInstallPlan(
                profileId = segment,
                guestHome = home,
                guestConfigDir = MusedPaths.configDirForHome(home),
                guestBinaryPath = configured.ifEmpty { MUSED_DEFAULT_GUEST_BINARY_PATH },
                discoveryCandidates = MusedPaths.discoveryCandidates(home, configured),
                downloadUrl = downloadUrl,
                assetName = assetName,
                expectedArchiveSha256 = expectedArchiveSha256,
                environment = MusedPaths.environmentForHome(home),
                expectedBinarySha256 = expectedBinarySha256,
            )
        }
    }
}

/**
 * Version sidecar written beside a Sōd-installed binary
 * (`<binary>.sod-pin`): which pinned release Sōd placed there and the
 * digests it verified. The sidecar is bookkeeping, never a trust anchor —
 * trust comes only from [MusedReleasePin.BINARY_SHA256]. Its jobs are to
 * let a later pin bump recognize (and upgrade) an older Sōd install
 * instead of freezing it forever, and to let the installer refuse a
 * newer-than-pin binary instead of silently downgrading it. A planted
 * sidecar gains nothing: a binary is trusted only when its own bytes hash
 * to the pin, sidecar or not.
 */
data class MusedSidecar(
    val version: String,
    val binarySha256: String,
    val archiveSha256: String,
) {
    fun format(): String = "version=$version\nbinary_sha256=$binarySha256\narchive_sha256=$archiveSha256\n"

    /** True when this sidecar records a release newer than [pinVersion]. */
    fun isNewerThan(pinVersion: String): Boolean = compareVersions(version, pinVersion) > 0

    companion object {
        private val VERSION = Regex("^\\d+(\\.\\d+){0,3}$")
        private val HEX_SHA256 = Regex("^[0-9a-f]{64}$")

        /** The sidecar for the current pin, as written after a verified install. */
        fun forPin(plan: MusedInstallPlan): MusedSidecar =
            MusedSidecar(
                version = MusedReleasePin.VERSION,
                binarySha256 = plan.expectedBinarySha256,
                archiveSha256 = plan.expectedArchiveSha256,
            )

        /** Strict parse; any malformed line or digest means no sidecar. */
        @Suppress("ReturnCount") // Guard clauses: each malformed field refuses the sidecar.
        fun parse(text: String?): MusedSidecar? {
            if (text.isNullOrBlank() || text.length > MAX_SIDECAR_CHARS) return null
            val fields =
                text.lines().map { it.trim() }.filter { it.isNotEmpty() }.associate { line ->
                    line.substringBefore('=') to line.substringAfter('=', "")
                }
            val version = fields["version"] ?: return null
            val binarySha = fields["binary_sha256"] ?: return null
            val archiveSha = fields["archive_sha256"] ?: return null
            if (!VERSION.matches(version)) return null
            if (!HEX_SHA256.matches(binarySha) || !HEX_SHA256.matches(archiveSha)) return null
            return MusedSidecar(version, binarySha, archiveSha)
        }

        /** Numeric dotted-version comparison; malformed parts compare as 0. */
        fun compareVersions(
            left: String,
            right: String,
        ): Int {
            val leftParts = left.split('.').map { it.toIntOrNull() ?: 0 }
            val rightParts = right.split('.').map { it.toIntOrNull() ?: 0 }
            for (index in 0 until maxOf(leftParts.size, rightParts.size)) {
                val diff = (leftParts.getOrElse(index) { 0 }) - (rightParts.getOrElse(index) { 0 })
                if (diff != 0) return diff
            }
            return 0
        }

        private const val MAX_SIDECAR_CHARS = 1024
    }
}

/** Why an install did not happen; each kind maps to one honest UI message. */
enum class MusedInstallFailure {
    INVALID_PROFILE_ID,
    INVALID_GUEST_PATH,
    DOWNLOAD_FAILED,
    CHECKSUM_MISMATCH,
    ARCHIVE_INVALID,
    BINARY_NOT_AARCH64,

    /** Extracted/installed binary bytes do not hash to the pinned digest. */
    BINARY_HASH_MISMATCH,

    /** A newer-than-pin mused is present; refused rather than downgraded or trusted. */
    BINARY_NEWER_THAN_PIN,
    WRITE_FAILED,
    VERIFY_FAILED,
}

/** Outcome of [MusedInstaller.install]. Messages never carry secret material. */
sealed interface MusedInstallResult {
    data class Installed(val plan: MusedInstallPlan, val guestBinaryPath: String) : MusedInstallResult

    data class AlreadyPresent(val plan: MusedInstallPlan, val guestBinaryPath: String) : MusedInstallResult

    data class Failure(val kind: MusedInstallFailure, val message: String) : MusedInstallResult
}

/**
 * The guest filesystem, injected so install logic is testable without a
 * rootfs. Implementations must refuse paths outside their root. Methods
 * report failure by returning false/null or throwing [IOException]; the
 * installer classifies both.
 */
interface MusedGuestFileSystem {
    fun isExecutableFile(guestPath: String): Boolean

    /** First [maxBytes] of the file at [guestPath], or null if unreadable. */
    fun readHeader(
        guestPath: String,
        maxBytes: Int,
    ): ByteArray?

    /**
     * Whole file at [guestPath], or null when unreadable or larger than
     * [maxBytes] (an oversized binary is a hash mismatch by definition, so
     * it is never loaded). Used for the pinned-digest check; the default
     * refuses, so an implementation that cannot read whole files can never
     * verify — and therefore never trust — a binary.
     */
    fun readFile(
        guestPath: String,
        maxBytes: Int,
    ): ByteArray? = null

    fun ensureDirectory(guestPath: String): Boolean

    /**
     * Like [ensureDirectory], but the directory itself is owner-only
     * (mode 700) afterwards: member homes and config dirs hold live
     * sessions and must not be group/other-readable in the shared rootfs.
     * The default only ensures existence; the rootfs implementation chmods.
     */
    fun ensurePrivateDirectory(guestPath: String): Boolean = ensureDirectory(guestPath)

    /**
     * Write [bytes] to [guestPath] as an executable, atomically: a crash or
     * cancellation mid-write must not leave a truncated binary that later
     * discovery would mistake for an installed mused.
     */
    fun writeExecutableAtomically(
        guestPath: String,
        bytes: ByteArray,
    ): Boolean

    /**
     * Atomically write [bytes] to [guestPath], owner-only (700 when
     * [executable], else 600). Used for the version sidecar. The default
     * refuses so a minimal fake cannot silently drop the sidecar contract.
     */
    fun writeFileAtomically(
        guestPath: String,
        bytes: ByteArray,
        executable: Boolean,
    ): Boolean = false

    /**
     * Recursively delete [guestPath] inside the root without following
     * symlinks (a symlink is deleted itself, never its target). True when
     * the path is gone afterwards, including when it never existed. The
     * default refuses; see [GuestHomeWipe] for the only sanctioned caller
     * shape. Implementations must refuse paths outside their root and the
     * root itself.
     */
    fun deleteRecursively(guestPath: String): Boolean = false
}

/** [MusedGuestFileSystem] over the PRoot rootfs directory on the host. */
class RootfsMusedGuestFileSystem(private val rootfs: File) : MusedGuestFileSystem {
    override fun isExecutableFile(guestPath: String): Boolean {
        val file = MusedPaths.resolveInsideRootfs(rootfs, guestPath) ?: return false
        return file.isFile && file.canExecute()
    }

    override fun readHeader(
        guestPath: String,
        maxBytes: Int,
    ): ByteArray? {
        val file = MusedPaths.resolveInsideRootfs(rootfs, guestPath) ?: return null
        if (!file.isFile) return null
        return file.inputStream().buffered().use { input ->
            val buffer = ByteArray(maxBytes)
            var total = 0
            while (total < maxBytes) {
                val read = input.read(buffer, total, maxBytes - total)
                if (read < 0) break
                total += read
            }
            buffer.copyOf(total)
        }
    }

    override fun readFile(
        guestPath: String,
        maxBytes: Int,
    ): ByteArray? {
        val file = MusedPaths.resolveInsideRootfs(rootfs, guestPath) ?: return null
        if (!file.isFile || file.length() > maxBytes) return null
        val bytes = file.readBytes()
        return if (bytes.size <= maxBytes) bytes else null
    }

    override fun ensureDirectory(guestPath: String): Boolean {
        val dir = MusedPaths.resolveInsideRootfs(rootfs, guestPath) ?: return false
        if (!dir.isDirectory) dir.mkdirs()
        // Re-resolve after creation: a parent swapped for a symlink between
        // the check and mkdirs must not redirect the directory outside.
        return dir.isDirectory && MusedPaths.resolveInsideRootfs(rootfs, guestPath) != null
    }

    override fun ensurePrivateDirectory(guestPath: String): Boolean {
        if (!ensureDirectory(guestPath)) return false
        val dir = MusedPaths.resolveInsideRootfs(rootfs, guestPath) ?: return false
        // Owner-only (700): the home/config dir holds a live session. This
        // is hygiene inside one Android UID, not a boundary — see the file
        // header's isolation limit.
        return chmodOwnerOnly(dir, executable = true) && dir.isDirectory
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
        val destination = MusedPaths.resolveInsideRootfs(rootfs, guestPath) ?: return false
        val parent = prepareParentDirectory(destination, guestPath) ?: return false
        val temporary = File.createTempFile(".mused-install-", ".tmp", parent)
        return try {
            FileOutputStream(temporary).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            chmodOwnerOnly(temporary, executable)
            try {
                Files.move(
                    temporary.toPath(),
                    destination.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (atomicUnsupported: IOException) {
                Files.move(
                    temporary.toPath(),
                    destination.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            chmodOwnerOnly(destination, executable)
            destination.isFile && (!executable || destination.canExecute())
        } finally {
            temporary.delete()
        }
    }

    /**
     * Deletes [guestPath] without ever following a symlink. The path is
     * deliberately NOT canonicalized first: canonicalizing resolved a
     * home that was itself a symlink into wherever it pointed — a
     * sibling member's live session home inside the same rootfs passed
     * the containment check and was deleted instead of the link.
     *
     * - The target itself a symlink: only the link is unlinked, its
     *   target (inside or outside the rootfs) is untouched.
     * - A symlinked intermediate component: refuse (false) outright —
     *   following it could delete another account's home, and unlinking
     *   it would break every sibling home under it.
     * - Symlinks inside the target tree: deleted as links; the walk
     *   never follows them.
     * - Absent target (or absent intermediate): true, nothing to delete.
     * - The rootfs itself / an unsafe guest path: refuse.
     */
    @Suppress("ReturnCount") // Guard clauses: each symlink/absent case answers directly.
    override fun deleteRecursively(guestPath: String): Boolean {
        if (!MusedPaths.isSafeGuestPath(guestPath)) return false
        return runCatching {
            val components = guestPath.trim('/').split('/')
            var current = rootfs
            for (component in components.dropLast(1)) {
                current = File(current, component)
                if (Files.isSymbolicLink(current.toPath())) return@runCatching false
                if (!Files.exists(current.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    return@runCatching true
                }
            }
            val target = File(current, components.last())
            if (!Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) return@runCatching true
            if (Files.isSymbolicLink(target.toPath())) {
                return@runCatching Files.deleteIfExists(target.toPath()) &&
                    !Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)
            }
            val paths = mutableListOf<Path>()
            Files.walk(target.toPath()).use { stream -> stream.forEach { paths.add(it) } }
            var deletedAll = true
            for (path in paths.sortedByDescending { it.nameCount }) {
                if (!Files.deleteIfExists(path)) deletedAll = false
            }
            deletedAll && !Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)
        }.getOrDefault(false)
    }

    /**
     * Owner-only permissions (700 with [executable], else 600). The
     * clear-then-set order matters: `setReadable(true, ownerOnly = true)`
     * alone does not remove group/other bits that already exist.
     */
    private fun chmodOwnerOnly(
        file: File,
        executable: Boolean,
    ): Boolean {
        file.setReadable(false, false)
        file.setWritable(false, false)
        file.setExecutable(false, false)
        val readable = file.setReadable(true, true)
        val writable = file.setWritable(true, true)
        val executableSet = !executable || file.setExecutable(true, true)
        return readable && writable && executableSet
    }

    /**
     * Creates [destination]'s parent directory and returns it, or null when
     * it cannot be created or no longer resolves inside the rootfs. The
     * parent may have been a symlink created after the first containment
     * check; the destination must still resolve inside before writing.
     */
    private fun prepareParentDirectory(
        destination: File,
        guestPath: String,
    ): File? {
        val parent = destination.parentFile ?: return null
        if (!parent.isDirectory) parent.mkdirs()
        if (!parent.isDirectory) return null
        if (MusedPaths.resolveInsideRootfs(rootfs, guestPath) == null) return null
        return parent
    }
}

/**
 * Fetches the release archive. Blocking; callers run it off the main thread.
 * Implementations throw [IOException] on any failure and must cap the size
 * they are willing to hold in memory.
 */
fun interface MusedArchiveDownloader {
    fun download(url: String): ByteArray
}

/** HTTPS-only [MusedArchiveDownloader] with a hard size cap. */
class OkHttpMusedArchiveDownloader(
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val maxBytes: Int = MAX_ARCHIVE_BYTES,
) : MusedArchiveDownloader {
    override fun download(url: String): ByteArray {
        require(url.startsWith("https://")) { "mused download URL must be HTTPS" }
        val request = Request.Builder().url(url).header("User-Agent", "Sod").get().build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("mused download failed with HTTP ${response.code}")
            }
            val body = checkNotNull(response.body) { "mused download response had no body" }
            val bytes =
                if (body.contentLength() > maxBytes) {
                    null
                } else {
                    readCapped(body.byteStream(), maxBytes)
                }
            return bytes ?: throw IOException("mused download is larger than the $maxBytes byte cap")
        }
    }

    companion object {
        /** The pinned archive is ~4.5 MB; the cap only guards against abuse. */
        const val MAX_ARCHIVE_BYTES = 32 * 1024 * 1024
    }
}

/**
 * Extracts the single named binary from the release archive, or returns
 * null when the archive does not contain exactly that entry. Entries are
 * matched by exact name and never written by name, so a traversal entry
 * (`../mused`) is simply not the binary and is ignored.
 */
fun interface MusedArchiveExtractor {
    fun extractBinary(
        archive: ByteArray,
        entryName: String,
    ): ByteArray?
}

/** tar.gz [MusedArchiveExtractor] with a hard cap on the binary size. */
class TarGzipMusedArchiveExtractor(
    private val maxBinaryBytes: Int = MAX_BINARY_BYTES,
) : MusedArchiveExtractor {
    override fun extractBinary(
        archive: ByteArray,
        entryName: String,
    ): ByteArray? {
        return try {
            GzipCompressorInputStream(BufferedInputStream(ByteArrayInputStream(archive))).use { gzip ->
                TarArchiveInputStream(gzip).use { tar -> scanEntries(tar, entryName) }
            }
        } catch (invalid: IOException) {
            null
        }
    }

    /** The single matching entry's bytes; null when absent, oversized, or ambiguous. */
    private fun scanEntries(
        tar: TarArchiveInputStream,
        entryName: String,
    ): ByteArray? {
        var found: ByteArray? = null
        var entry = tar.nextEntry
        while (entry != null) {
            if (entry.isFile && entry.name == entryName) {
                if (found != null) return null // ambiguous archive: fail closed
                found = readCapped(tar, maxBinaryBytes) ?: return null
            }
            entry = tar.nextEntry
        }
        return found
    }

    companion object {
        /** The pinned binary is ~8.9 MB; the cap only guards against abuse. */
        const val MAX_BINARY_BYTES = 64 * 1024 * 1024
    }
}

/** Reads [input] fully, or returns null as soon as it exceeds [maxBytes]. */
private fun readCapped(
    input: InputStream,
    maxBytes: Int,
): ByteArray? {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        total += read
        if (total > maxBytes) return null
        output.write(buffer, 0, read)
    }
    return output.toByteArray()
}

/**
 * Discovers or installs mused for one member. All side effects go through
 * the injected filesystem, downloader, and extractor. Blocking; callers run
 * [install] off the main thread. Nothing here touches an account: install
 * only places the binary and creates the member's empty config directory.
 */
class MusedInstaller(
    private val fileSystem: MusedGuestFileSystem,
    private val downloader: MusedArchiveDownloader,
    private val extractor: MusedArchiveExtractor,
) {
    /**
     * First discovery candidate that is a *trusted* mused for [plan]:
     * executable, aarch64 ELF, and its full bytes hash to
     * [MusedInstallPlan.expectedBinarySha256]. Anything else at a candidate
     * path — wrong architecture, a planted ELF, a different mused version —
     * is skipped, not trusted, and must never receive the session cookie.
     * Null when no trusted mused is installed.
     */
    fun discover(plan: MusedInstallPlan): String? = trustedMusedBinary(fileSystem, plan)

    /** True only when the file at [guestPath] is the pinned binary, byte for byte. */
    fun isTrustedBinary(
        plan: MusedInstallPlan,
        guestPath: String,
    ): Boolean = isTrustedMusedBinary(fileSystem, plan, guestPath)

    fun install(
        profileId: String,
        configuredGuestPath: String = "",
    ): MusedInstallResult {
        if (MusedPaths.homeSegment(profileId) == null) {
            return failure(
                MusedInstallFailure.INVALID_PROFILE_ID,
                "The account profile id cannot be used for an isolated mused home. Nothing was installed.",
            )
        }
        val configured = configuredGuestPath.trim()
        if (configured.isNotEmpty() && !MusedPaths.isSafeGuestPath(configured)) {
            return failure(
                MusedInstallFailure.INVALID_GUEST_PATH,
                "The configured mused path must be a plain absolute guest path inside PRoot, " +
                    "e.g. /usr/local/bin/mused. Nothing was installed.",
            )
        }
        val plan =
            MusedInstallPlan.forProfile(profileId, configured)
                ?: return failure(
                    MusedInstallFailure.INVALID_PROFILE_ID,
                    "The account profile id cannot be used for an isolated mused home. Nothing was installed.",
                )
        return install(plan)
    }

    @Suppress("ReturnCount") // Guard clauses: each refusal has its own reason.
    fun install(plan: MusedInstallPlan): MusedInstallResult {
        discover(plan)?.let { existing ->
            ensureMemberDirectories(plan)?.let { return it }
            // Refresh the sidecar beside the trusted binary so upgrade
            // bookkeeping survives a lost sidecar. Non-fatal: trust comes
            // from the hash, and a missing sidecar only means the next pin
            // bump re-downloads instead of recognizing this install.
            writeSidecar(plan, existing)
            return MusedInstallResult.AlreadyPresent(plan, existing)
        }
        newerThanPinFailure(plan)?.let { return it }
        val archive =
            when (val stage = downloadVerifiedArchive(plan)) {
                is InstallStage.Failed -> return stage.failure
                is InstallStage.Ready -> stage.value
            }
        val binary =
            when (val stage = extractVerifiedBinary(plan, archive)) {
                is InstallStage.Failed -> return stage.failure
                is InstallStage.Ready -> stage.value
            }
        return placeVerifiedBinary(plan, binary)
    }

    /**
     * Refusal when the install target holds a binary whose sidecar records
     * a release newer than the pin and whose bytes match that sidecar:
     * Sōd neither trusts it (only the pin is trusted) nor downgrades it
     * silently — the owner updates Sōd's pin first. An older/equal sidecar,
     * a missing sidecar, or bytes that do not match the sidecar (planted
     * or corrupt) fall through to a pinned reinstall that replaces them.
     */
    @Suppress("ReturnCount") // Guard clauses: each version case checked in order.
    private fun newerThanPinFailure(plan: MusedInstallPlan): MusedInstallResult.Failure? {
        val sidecar = readSidecar(plan.sidecarGuestPath) ?: return null
        if (!sidecar.isNewerThan(MusedReleasePin.VERSION)) return null
        val bytes =
            try {
                fileSystem.readFile(plan.guestBinaryPath, TarGzipMusedArchiveExtractor.MAX_BINARY_BYTES)
            } catch (error: Exception) {
                null
            } ?: return null
        if (!MusedChecksum.verify(bytes, sidecar.binarySha256)) return null
        return failure(
            MusedInstallFailure.BINARY_NEWER_THAN_PIN,
            "mused ${sidecar.version} is installed at ${plan.guestBinaryPath}, newer than the " +
                "pinned ${MusedReleasePin.VERSION}. It was not trusted, downgraded, or given " +
                "any session; update Sōd's mused pin first. Nothing was installed.",
        )
    }

    private fun readSidecar(sidecarGuestPath: String): MusedSidecar? {
        val bytes =
            try {
                fileSystem.readFile(sidecarGuestPath, MAX_SIDECAR_BYTES)
            } catch (error: Exception) {
                null
            } ?: return null
        return MusedSidecar.parse(bytes.toString(Charsets.UTF_8))
    }

    /** Writes the pin sidecar beside [guestBinaryPath]; true on success. */
    private fun writeSidecar(
        plan: MusedInstallPlan,
        guestBinaryPath: String,
    ): Boolean =
        try {
            fileSystem.writeFileAtomically(
                MusedPaths.sidecarGuestPath(guestBinaryPath),
                MusedSidecar.forPin(plan).format().toByteArray(Charsets.UTF_8),
                executable = false,
            )
        } catch (error: Exception) {
            false
        }

    /** One install stage's outcome: the value it produced, or why it stopped. */
    private sealed interface InstallStage<out T> {
        data class Ready<T>(val value: T) : InstallStage<T>

        data class Failed(val failure: MusedInstallResult.Failure) : InstallStage<Nothing>
    }

    /** Downloads the pinned archive and verifies it against the plan's SHA-256. */
    private fun downloadVerifiedArchive(plan: MusedInstallPlan): InstallStage<ByteArray> {
        val archive =
            try {
                downloader.download(plan.downloadUrl)
            } catch (error: Exception) {
                return InstallStage.Failed(
                    failure(
                        MusedInstallFailure.DOWNLOAD_FAILED,
                        "Downloading mused ${MusedReleasePin.VERSION} failed " +
                            "(${error.javaClass.simpleName}). Nothing was installed.",
                    ),
                )
            }
        if (!MusedChecksum.verify(archive, plan.expectedArchiveSha256)) {
            return InstallStage.Failed(
                failure(
                    MusedInstallFailure.CHECKSUM_MISMATCH,
                    "The downloaded mused archive does not match the pinned SHA-256 for " +
                        "${plan.assetName}; it was discarded. Nothing was installed.",
                ),
            )
        }
        return InstallStage.Ready(archive)
    }

    /**
     * Extracts the single binary from [archive] and checks it is aarch64
     * and hashes to the pinned binary digest, so what gets written is the
     * exact binary discovery and cookie import will later trust.
     */
    private fun extractVerifiedBinary(
        plan: MusedInstallPlan,
        archive: ByteArray,
    ): InstallStage<ByteArray> {
        val binary =
            try {
                extractor.extractBinary(archive, MusedReleasePin.ARCHIVE_BINARY_ENTRY)
            } catch (error: Exception) {
                null
            } ?: return InstallStage.Failed(
                failure(
                    MusedInstallFailure.ARCHIVE_INVALID,
                    "The mused archive does not contain the expected " +
                        "'${MusedReleasePin.ARCHIVE_BINARY_ENTRY}' binary. Nothing was installed.",
                ),
            )
        if (!MusedElf.isAarch64Executable(binary)) {
            return InstallStage.Failed(
                failure(
                    MusedInstallFailure.BINARY_NOT_AARCH64,
                    "The mused binary in the archive is not an aarch64 executable. Nothing was installed.",
                ),
            )
        }
        if (!MusedChecksum.verify(binary, plan.expectedBinarySha256)) {
            return InstallStage.Failed(
                failure(
                    MusedInstallFailure.BINARY_HASH_MISMATCH,
                    "The mused binary in the archive does not match the pinned binary SHA-256 " +
                        "for ${MusedReleasePin.VERSION}; it was discarded. Nothing was installed.",
                ),
            )
        }
        return InstallStage.Ready(binary)
    }

    /**
     * Creates the member directories, writes the verified [binary] to the
     * plan's target, and re-runs discovery so success means the installed
     * file is really found as an executable aarch64 binary.
     */
    @Suppress("ReturnCount") // Guard clauses: each placement refusal has its own reason.
    private fun placeVerifiedBinary(
        plan: MusedInstallPlan,
        binary: ByteArray,
    ): MusedInstallResult {
        ensureMemberDirectories(plan)?.let { return it }
        val written =
            try {
                fileSystem.writeExecutableAtomically(plan.guestBinaryPath, binary)
            } catch (error: Exception) {
                false
            }
        if (!written) {
            return failure(
                MusedInstallFailure.WRITE_FAILED,
                "Writing mused to ${plan.guestBinaryPath} inside PRoot failed. Nothing was installed.",
            )
        }
        if (discover(plan) != plan.guestBinaryPath) {
            return failure(
                MusedInstallFailure.VERIFY_FAILED,
                "mused was written to ${plan.guestBinaryPath} but discovery cannot verify it " +
                    "as the pinned aarch64 binary (SHA-256 mismatch).",
            )
        }
        if (!writeSidecar(plan, plan.guestBinaryPath)) {
            return failure(
                MusedInstallFailure.WRITE_FAILED,
                "mused ${MusedReleasePin.VERSION} was written to ${plan.guestBinaryPath} and " +
                    "hash-verified, but its version sidecar could not be written; " +
                    "retry the install so upgrades stay detectable.",
            )
        }
        return MusedInstallResult.Installed(plan, plan.guestBinaryPath)
    }

    /** Creates the account's owner-only HOME/config dirs; failure or null. */
    private fun ensureMemberDirectories(plan: MusedInstallPlan): MusedInstallResult.Failure? {
        val ok =
            try {
                fileSystem.ensurePrivateDirectory(plan.guestHome) &&
                    fileSystem.ensurePrivateDirectory(plan.guestConfigDir)
            } catch (error: Exception) {
                false
            }
        return if (ok) {
            null
        } else {
            failure(
                MusedInstallFailure.WRITE_FAILED,
                "Creating the account's isolated mused home inside PRoot failed. Nothing was installed.",
            )
        }
    }

    private fun failure(
        kind: MusedInstallFailure,
        message: String,
    ): MusedInstallResult.Failure = MusedInstallResult.Failure(kind, message)

    private companion object {
        const val MAX_SIDECAR_BYTES = 4096
    }
}

/**
 * A captured Muse session cookie header. The value is write-only: it can be
 * written to a process's stdin and nothing else — no getter, redacted
 * [toString], and it is never part of a command, environment, or message.
 */
class MusedSessionSecret private constructor(private val cookieHeader: String) {
    /** Writes the cookie header plus a newline to [output] (process stdin). */
    fun writeToStdin(output: OutputStream) {
        output.write(cookieHeader.toByteArray(Charsets.UTF_8))
        output.write('\n'.code)
        output.flush()
    }

    override fun toString(): String = "MusedSessionSecret(redacted)"

    companion object {
        /**
         * The muse.ai web session cookie. A header without exactly one
         * non-empty cookie of this name is not a signed-in session, however
         * many other muse.ai cookies it carries (theme, analytics, or
         * pre-login state must never be imported as a session).
         */
        const val SESSION_COOKIE_NAME = "hatch_sess"

        private const val MAX_COOKIE_HEADER_LENGTH = 64 * 1024

        /**
         * Validates a raw `Cookie` header value (as a WebView profile's
         * cookie store returns it), or null when it cannot be a session
         * cookie header: blank, oversized, containing CR/LF or other
         * control characters (which could smuggle extra stdin lines into
         * the import), not made of `name=value` pairs, or lacking exactly
         * one non-empty [SESSION_COOKIE_NAME] cookie. A leading `Cookie:`
         * prefix is stripped.
         */
        fun fromCookieHeader(raw: String?): MusedSessionSecret? {
            var header = raw?.trim().orEmpty()
            if (header.startsWith("cookie:", ignoreCase = true)) {
                header = header.substringAfter(':').trim()
            }
            if (header.isEmpty() || header.length > MAX_COOKIE_HEADER_LENGTH) return null
            if (header.any { char -> char.code < 0x20 || char.code == 0x7F }) return null
            val pairs = header.split(';').map { it.trim() }.filter { it.isNotEmpty() }
            if (pairs.isEmpty()) return null
            val wellFormed =
                pairs.all { pair ->
                    val separator = pair.indexOf('=')
                    separator > 0 && pair.substring(0, separator).none { it.isWhitespace() }
                }
            // Cookie names are case-sensitive; a duplicate session cookie is
            // ambiguous about which account it names, so it fails closed too.
            val sessionValues =
                pairs
                    .filter { pair -> pair.substringBefore('=') == SESSION_COOKIE_NAME }
                    .map { pair -> pair.substringAfter('=').trim().trim('"') }
            val hasUsableSession = sessionValues.singleOrNull()?.isNotEmpty() == true
            return if (wellFormed && hasUsableSession) MusedSessionSecret(header) else null
        }
    }
}

/**
 * Source of the login WebView's cookie header for a URL, injected by the
 * caller. There is deliberately no default implementation: Android's
 * `CookieManager.getInstance()` is a process-wide singleton shared by
 * every WebView and every member, so reading through it could hand one
 * member another member's (or the owner's) session. The injected source
 * must be bound to the member's own isolated WebView profile — explicitly
 * profile-scoped, never the global cookie store — and a caller that
 * cannot provide that isolation must not capture a session at all.
 */
fun interface MusedCookieHeaderSource {
    fun cookieHeader(url: String): String?
}

/** Captures the session cookie after the member signs in in the WebView. */
object MusedLoginCapture {
    const val LOGIN_URL = "https://muse.ai/"

    /**
     * The captured secret, or null when the WebView holds no usable session
     * cookie yet (not signed in, or cookies were cleared). The caller polls
     * this after navigation until it succeeds or the owner cancels; the
     * secret goes straight to [MusedLoginImporter] and is never stored by
     * this layer. Only HTTPS muse.ai URLs are captured from: any other URL
     * returns null without consulting [source], so a same-named cookie set
     * by another site can never be imported as a Muse session.
     */
    fun capture(
        source: MusedCookieHeaderSource,
        url: String = LOGIN_URL,
    ): MusedSessionSecret? {
        if (!isMuseAiUrl(url)) return null
        return MusedSessionSecret.fromCookieHeader(source.cookieHeader(url))
    }

    private fun isMuseAiUrl(url: String): Boolean {
        val uri =
            try {
                URI(url)
            } catch (invalid: URISyntaxException) {
                return false
            }
        val host = uri.host?.lowercase() ?: return false
        return uri.scheme.equals("https", ignoreCase = true) &&
            (host == "muse.ai" || host.endsWith(".muse.ai"))
    }
}

/**
 * Runs one guest command inside PRoot and returns its exit code. The
 * runtime layer owns the PRoot wrapping, binds, and timeout; it must apply
 * [MusedCommandSpec.environment], feed [writeStdin] to the process's stdin
 * and close it, and discard stdout/stderr rather than logging them (they
 * may carry account material). Throws [IOException] when the process
 * cannot start.
 */
fun interface MusedCommandRunner {
    fun run(
        spec: MusedCommandSpec,
        writeStdin: (OutputStream) -> Unit,
    ): Int
}

/** Why a cookie import did not complete. Messages never carry the cookie. */
enum class MusedLoginFailure {
    CONFIG_DIR_FAILED,

    /** No hash-verified pinned mused exists; the cookie was not handed to anything. */
    UNTRUSTED_BINARY,
    PROCESS_FAILED,
    RUNNER_FAILED,
}

/** Outcome of [MusedLoginImporter.importSession]. */
sealed interface MusedLoginResult {
    object Success : MusedLoginResult

    data class Failure(
        val kind: MusedLoginFailure,
        val message: String,
        val exitCode: Int? = null,
    ) : MusedLoginResult
}

/**
 * Imports a captured session cookie into the member's own
 * `MUSED_CONFIG_DIR` via `mused login --manual`, cookie on stdin only.
 * Upstream verifies the session against muse.ai during import by default,
 * so [MusedLoginResult.Success] means mused accepted and stored the
 * session for this member; it is not, by itself, proof a room turn works —
 * that still needs a device trial on a dedicated account.
 */
class MusedLoginImporter(
    private val fileSystem: MusedGuestFileSystem,
    private val runner: MusedCommandRunner,
) {
    fun importSession(
        plan: MusedInstallPlan,
        secret: MusedSessionSecret,
    ): MusedLoginResult {
        // Trust gate first, before any directory or process work: the cookie
        // is handed only to a binary whose bytes hash to the pin. A planted
        // or replaced mused in the shared rootfs gets nothing.
        val trustedBinary =
            trustedMusedBinary(fileSystem, plan)
                ?: return MusedLoginResult.Failure(
                    MusedLoginFailure.UNTRUSTED_BINARY,
                    "No hash-verified mused ${MusedReleasePin.VERSION} was found in PRoot, so " +
                        "the session cookie was not handed to any binary. Install mused from " +
                        "Sōd first, then retry the sign-in. Nothing was imported.",
                )
        val configReady =
            try {
                fileSystem.ensurePrivateDirectory(plan.guestHome) &&
                    fileSystem.ensurePrivateDirectory(plan.guestConfigDir)
            } catch (error: Exception) {
                false
            }
        if (!configReady) {
            return MusedLoginResult.Failure(
                MusedLoginFailure.CONFIG_DIR_FAILED,
                "The member's isolated mused config directory could not be created inside PRoot. " +
                    "Nothing was imported.",
            )
        }
        val exitCode =
            try {
                runner.run(plan.loginSpec(trustedBinary)) { stdin -> secret.writeToStdin(stdin) }
            } catch (error: Exception) {
                return MusedLoginResult.Failure(
                    MusedLoginFailure.RUNNER_FAILED,
                    "mused login could not start (${error.javaClass.simpleName}). Nothing was imported.",
                )
            }
        return if (exitCode == 0) {
            MusedLoginResult.Success
        } else {
            MusedLoginResult.Failure(
                MusedLoginFailure.PROCESS_FAILED,
                "mused login rejected the captured session (exit $exitCode). " +
                    "Sign in again in the member's login window and retry.",
                exitCode = exitCode,
            )
        }
    }
}

/**
 * True only when the file at [guestPath] is the pinned mused binary, byte
 * for byte: safe guest path, executable, aarch64 ELF, full SHA-256 equal
 * to [MusedInstallPlan.expectedBinarySha256]. This is the single trust
 * check shared by install discovery and cookie import; the PRoot launcher
 * applies the same digest check host-side before starting a turn.
 */
fun isTrustedMusedBinary(
    fileSystem: MusedGuestFileSystem,
    plan: MusedInstallPlan,
    guestPath: String,
): Boolean {
    if (!MusedPaths.isSafeGuestPath(guestPath)) return false
    if (!fileSystem.isExecutableFile(guestPath)) return false
    val bytes =
        try {
            fileSystem.readFile(guestPath, TarGzipMusedArchiveExtractor.MAX_BINARY_BYTES)
        } catch (error: Exception) {
            null
        } ?: return false
    return MusedElf.isAarch64Executable(bytes) &&
        MusedChecksum.verify(bytes, plan.expectedBinarySha256)
}

/** First trusted mused among [plan]'s discovery candidates, or null. */
fun trustedMusedBinary(
    fileSystem: MusedGuestFileSystem,
    plan: MusedInstallPlan,
): String? = plan.discoveryCandidates.firstOrNull { guestPath -> isTrustedMusedBinary(fileSystem, plan, guestPath) }

/** Outcome of a [GuestHomeWipe] call; messages never carry secret material. */
sealed interface GuestHomeWipeResult {
    /** The home is gone (or never existed); no session files remain. */
    data class Wiped(val guestHome: String) : GuestHomeWipeResult

    /** The id/home shape was refused; nothing was deleted. */
    data class Refused(val message: String) : GuestHomeWipeResult

    /** Deletion was attempted but the home may not be fully gone. */
    data class Failed(val guestHome: String, val message: String) : GuestHomeWipeResult
}

/**
 * Member-home deletion for external members: when a member (or its room)
 * is deleted, or its account changes, the caller wipes the account's guest
 * homes through here so the mused session cookie / Telethon session file
 * inside them does not stay live in the shared rootfs after the member is
 * gone. Blocking; call off the main thread.
 *
 * Only the exact per-account home shape `/root/agents/<tool>/<segment>`
 * ([MusedPaths.isMemberGuestHome]) is ever deleted, recursively and
 * without following symlinks; anything else is [GuestHomeWipeResult.Refused]
 * with nothing touched.
 */
object GuestHomeWipe {
    /** Wipe the mused home of [profileId] (the install/launch home key). */
    fun wipeMusedProfileHome(
        fileSystem: MusedGuestFileSystem,
        profileId: String,
    ): GuestHomeWipeResult {
        val guestHome =
            MusedPaths.guestHome(profileId)
                ?: return GuestHomeWipeResult.Refused(
                    "The account profile id cannot name an isolated mused home; nothing was deleted.",
                )
        return wipeGuestHome(fileSystem, guestHome)
    }

    /** Wipe the Telethon home of [profileId] (script + session file). */
    fun wipeTelethonProfileHome(
        fileSystem: MusedGuestFileSystem,
        profileId: String,
    ): GuestHomeWipeResult {
        val guestHome =
            InstinctTelethonScript.guestHome(profileId)
                ?: return GuestHomeWipeResult.Refused(
                    "The account profile id cannot name an isolated Telethon home; nothing was deleted.",
                )
        return wipeGuestHome(fileSystem, guestHome)
    }

    /**
     * Wipe one per-account guest home (mused, Instinct/Telethon, or any
     * external member using the `/root/agents/<tool>/<segment>` layout).
     */
    fun wipeGuestHome(
        fileSystem: MusedGuestFileSystem,
        guestHome: String,
    ): GuestHomeWipeResult {
        if (!MusedPaths.isMemberGuestHome(guestHome)) {
            return GuestHomeWipeResult.Refused(
                "Refusing to delete '$guestHome': only a per-account home " +
                    "(/root/agents/<tool>/<profile>) may be wiped. Nothing was deleted.",
            )
        }
        val wiped =
            try {
                fileSystem.deleteRecursively(guestHome)
            } catch (error: Exception) {
                false
            }
        return if (wiped) {
            GuestHomeWipeResult.Wiped(guestHome)
        } else {
            GuestHomeWipeResult.Failed(
                guestHome,
                "Deleting the member home $guestHome inside PRoot did not complete; " +
                    "session files may remain. Retry the deletion.",
            )
        }
    }
}

/**
 * What one external-member cleanup must remove. [memberId] names the room
 * row (legacy homes and token claims were keyed by it); [profileId] names
 * the dedicated account (the unified home/config key). The coordinator
 * clears [wipeProfileHomes]/[removeExternalConfig] when another member
 * still uses the same profile, so deleting one member never kills a
 * session another member is still signed in with.
 */
data class ExternalCleanupTarget(
    val memberId: String,
    val profileId: String,
    val wipeProfileHomes: Boolean = true,
    val removeExternalConfig: Boolean = true,
    /**
     * Release token claims keyed by [profileId] as well as [memberId].
     * The coordinator counts profile users first and clears this while
     * another member still uses the profile: those claims belong to
     * the shared profile setup, and releasing them under a sibling
     * would let a second member claim the same Secretary token and
     * race the sibling's poller. Defaults to [wipeProfileHomes]'s
     * usual value so older callers keep the counted behavior.
     */
    val releaseProfileClaims: Boolean = true,
)

/**
 * The full external cleanup for member/room deletion and account change:
 * mused + Telethon guest homes (profile-keyed, plus the legacy
 * member-keyed homes older wiring created), the saved external setup, and
 * the Instinct token-registry claims. Every step is attempted even when
 * another fails; the result is true only when everything is gone, so the
 * caller can refuse to report a deletion that left a live session behind.
 * Blocking; call off the main thread.
 */
object ExternalMemberCleanup {
    /**
     * [rootfsState] says why [fileSystem] is null when it is. A null
     * filesystem alone conflates "runtime never installed" (no guest
     * home can exist; skipping the wipe is honest) with "metadata
     * corrupt / rootfs missing" (a live session home may still sit in
     * the rootfs; skipping would report a false successful deletion).
     * Only an explicit [HomeWipeRootfsState.NO_RUNTIME] may skip; the
     * default is fail-closed ([HomeWipeRootfsState.CORRUPT]) so a
     * caller that cannot prove no runtime exists never false-succeeds.
     * Saved setup and token claims are still removed either way.
     */
    fun clean(
        fileSystem: MusedGuestFileSystem?,
        target: ExternalCleanupTarget,
        removeExternalConfig: (String) -> Boolean,
        releaseTokenClaims: (String) -> Unit,
        rootfsState: HomeWipeRootfsState = HomeWipeRootfsState.CORRUPT,
    ): Boolean {
        var allGone = true
        // Token claims were keyed by member id; release the profile key
        // too so a claim made under either identity cannot outlive the
        // member — but only when the coordinator's profile-user count
        // said no sibling remains ([ExternalCleanupTarget.releaseProfileClaims]).
        val claimKeys =
            if (target.releaseProfileClaims) {
                listOf(target.memberId, target.profileId).distinct()
            } else {
                listOf(target.memberId)
            }
        for (claimKey in claimKeys) {
            if (runCatching { releaseTokenClaims(claimKey) }.isFailure) allGone = false
        }
        if (target.removeExternalConfig) {
            val removed =
                runCatching { removeExternalConfig(target.profileId) }.getOrDefault(false)
            if (!removed) allGone = false
        }
        // Null filesystem: skip the home wipe only when the caller
        // proved no runtime was ever installed. Corrupt metadata (or
        // an unproven state) fails explicitly instead of reporting a
        // deletion whose session home may still be live.
        when {
            fileSystem != null -> if (!wipeHomes(fileSystem, target)) allGone = false
            rootfsState != HomeWipeRootfsState.NO_RUNTIME -> allGone = false
        }
        return allGone
    }

    private fun wipeHomes(
        fileSystem: MusedGuestFileSystem,
        target: ExternalCleanupTarget,
    ): Boolean {
        val homes =
            buildList {
                if (target.wipeProfileHomes) {
                    MusedPaths.guestHome(target.profileId)?.let(::add)
                    InstinctTelethonScript.guestHome(target.profileId)?.let(::add)
                }
                // Legacy member-keyed homes: install/wipe once keyed by
                // member id while launch keyed by profile id, so a session
                // may sit under either key. Both go.
                MusedPaths.guestHome(target.memberId)?.let(::add)
                InstinctTelethonScript.guestHome(target.memberId)?.let(::add)
            }.distinct()
        // An id no layer could derive a home from never had a home created
        // under it (install/launch refuse it too), so only an attempted
        // deletion that did not complete counts as failure here.
        return homes.map { GuestHomeWipe.wipeGuestHome(fileSystem, it) }
            .all { it !is GuestHomeWipeResult.Failed }
    }
}
