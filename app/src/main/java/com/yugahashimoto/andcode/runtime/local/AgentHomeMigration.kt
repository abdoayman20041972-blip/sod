package com.yugahashimoto.andcode.runtime.local

import java.io.File
import java.security.MessageDigest

/**
 * Phase 8: moves a tool's pre-phase-8 sign-in/config out of the shared
 * `/root` home into its isolated default-account home
 * ([AgentPaths.relativeHome]).
 *
 * Rules that protect the only copy of a sign-in (P0-hardened):
 * - The legacy entry is the backup until the destination is verified: it is
 *   copied to a staging sibling, the staging tree is content-verified
 *   against the legacy tree (names, sizes, SHA-256 of every file), renamed
 *   into place, and verified again. Only then is the legacy entry deleted.
 *   At no point is the sole complete copy deleted or overwritten.
 * - A journal file names the entry being installed, so a crash mid-install
 *   is distinguishable from a legitimately pre-existing isolated home: a
 *   journalled destination may be partial and is replaced from the intact
 *   legacy entry; an unjournalled existing destination is left untouched
 *   (the isolated home wins; a stale legacy copy is reported, not merged).
 * - Leftover staging/backup copies from a crashed run are recovered, not
 *   ignored: if the legacy entry is gone and the destination is missing or
 *   differs from a leftover backup, the backup is installed and verified
 *   before it is removed. A backup is deleted only after the destination
 *   is verified to hold the same content.
 * - Failures are reported in [Report.failed], never swallowed, and the
 *   completion marker is written only on a clean run.
 * - Idempotent: a second run with nothing legacy left is a no-op.
 *
 * The app never reads credential contents for any other purpose here —
 * entries move as opaque files/directories, exactly as the official tool
 * wrote them; hashing is only to prove the copy is complete.
 */
object AgentHomeMigration {
    const val MARKER_NAME = ".andcode-home-migrated"

    data class Report(
        val toolId: String,
        val moved: List<String>,
        val skippedExisting: List<String>,
        val failed: List<String>,
    ) {
        val isClean: Boolean get() = failed.isEmpty()
    }

    /**
     * Migrates [toolId]'s legacy entries inside [rootfs] into the
     * [AgentPaths.DEFAULT_ACCOUNT] home. Antigravity passes its own rootfs;
     * the other tools share the Alpine rootfs.
     */
    fun migrate(
        rootfs: File,
        toolId: String,
    ): Report {
        val home = AgentPaths.hostHome(rootfs, toolId)
        home.mkdirs()
        val moved = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val journal = File(home, ".migration-journal-$toolId")

        for ((legacyRelative, homeRelative) in AgentPaths.credentialEntries(toolId)) {
            when (migrateEntry(rootfs, toolId, home, journal, legacyRelative, homeRelative)) {
                Outcome.MOVED -> moved += legacyRelative
                Outcome.SKIPPED -> skipped += legacyRelative
                Outcome.FAILED -> failed += legacyRelative
                Outcome.NONE -> Unit
            }
        }
        if (failed.isEmpty()) {
            runCatching { File(home, MARKER_NAME).writeText(toolId) }
        }
        return Report(toolId, moved, skipped, failed)
    }

    private enum class Outcome { MOVED, SKIPPED, FAILED, NONE }

    /** One credential entry; failures keep legacy/backup copies for recovery. */
    private fun migrateEntry(
        rootfs: File,
        toolId: String,
        home: File,
        journal: File,
        legacyRelative: String,
        homeRelative: String,
    ): Outcome {
        val legacy = File(rootfs, legacyRelative)
        val destination = File(home, homeRelative)
        val staging = File(destination.parentFile, ".migration-staging-${destination.name}")
        val journalled = journal.isFile && journal.readText().trim() == homeRelative
        val backups = leftoverBackups(rootfs, toolId, homeRelative)
        return runCatching {
            when {
                legacy.exists() && destination.exists() && !journalled -> {
                    // A real pre-existing isolated home wins.
                    cleanupVerifiedBackups(backups, destination)
                    Outcome.SKIPPED
                }
                legacy.exists() -> {
                    installVerified(legacy, staging, destination, journal, homeRelative)
                    cleanupVerifiedBackups(backups, destination)
                    Outcome.MOVED
                }
                destination.exists() -> recoverDestination(backups, staging, destination, journal, homeRelative, journalled)
                backups.isNotEmpty() -> {
                    // Crash after the legacy entry vanished but before the
                    // destination landed: the backup is the only copy.
                    installVerified(backups.first(), staging, destination, journal, homeRelative)
                    cleanupVerifiedBackups(backups, destination)
                    Outcome.MOVED
                }
                else -> {
                    staging.deleteRecursively()
                    if (journalled) journal.delete()
                    Outcome.NONE
                }
            }
        }.getOrElse { Outcome.FAILED }
    }

    /** Legacy gone, destination present: recover only on backup disagreement. */
    private fun recoverDestination(
        backups: List<File>,
        staging: File,
        destination: File,
        journal: File,
        homeRelative: String,
        journalled: Boolean,
    ): Outcome {
        val disagreeing = backups.firstOrNull { !sameContent(it, destination) }
        val outcome =
            if (disagreeing != null) {
                installVerified(disagreeing, staging, destination, journal, homeRelative)
                Outcome.MOVED
            } else {
                Outcome.NONE
            }
        cleanupVerifiedBackups(backups, destination)
        staging.deleteRecursively()
        if (journalled) journal.delete()
        return outcome
    }

    /** Migrates every official tool sharing [rootfs] (all but Antigravity's own). */
    fun migrateSharedRootfs(rootfs: File): List<Report> = listOf("opencode", "claude-code", "codex").map { migrate(rootfs, it) }

    /**
     * Installs [source] at [destination] without ever destroying the only
     * complete copy: stage beside the destination, content-verify the
     * staging tree, journal the install, rename into place (replacing a
     * journalled partial destination), verify again, and only then delete
     * [source] when it is the legacy entry being moved.
     */
    private fun installVerified(
        source: File,
        staging: File,
        destination: File,
        journal: File,
        homeRelative: String,
    ) {
        staging.deleteRecursively()
        staging.parentFile?.mkdirs()
        copyEntry(source, staging)
        check(sameContent(source, staging)) { "staging copy differs from source" }
        journal.writeText(homeRelative)
        destination.parentFile?.mkdirs()
        if (destination.exists()) {
            // Journalled partial from a crashed install, or a destination a
            // leftover backup disagrees with: the verified staging tree and
            // the intact source make replacing it safe.
            check(destination.deleteRecursively()) { "could not clear partial destination" }
        }
        if (!staging.renameTo(destination)) {
            copyEntry(staging, destination)
            check(sameContent(source, destination)) { "installed copy differs from source" }
            staging.deleteRecursively()
        }
        check(sameContent(source, destination)) { "destination differs from source after install" }
        // Destination verified complete: the source copy may now go.
        check(source.deleteRecursively()) { "could not remove source after verified install" }
        journal.delete()
    }

    /** Backup entries left by a crashed run of this or the previous scheme. */
    private fun leftoverBackups(
        rootfs: File,
        toolId: String,
        homeRelative: String,
    ): List<File> {
        val root = File(rootfs, "root")
        val prefixes = listOf(".migration-backup-$toolId-", ".migration-backup-$toolId")
        return root.listFiles().orEmpty()
            .filter { dir -> dir.isDirectory && prefixes.any { dir.name.startsWith(it) } }
            .map { File(it, homeRelative) }
            .filter { it.exists() }
    }

    /**
     * Deletes leftover backups only where [destination] is verified to hold
     * the same content; a backup that disagrees is kept for recovery.
     */
    private fun cleanupVerifiedBackups(
        backups: List<File>,
        destination: File,
    ) {
        backups.forEach { backup ->
            if (!backup.exists() || (destination.exists() && sameContent(backup, destination))) {
                backup.deleteRecursively()
                removeEmptyBackupParents(backup)
            }
        }
    }

    /** Removes now-empty `.migration-backup-*` ancestors of [backup]. */
    private fun removeEmptyBackupParents(backup: File) {
        var parent = backup.parentFile
        while (parent != null && parent.name.startsWith(".migration-backup-") && parent.delete()) {
            parent = parent.parentFile
        }
    }

    /** True when both trees hold the same relative paths with identical bytes. */
    private fun sameContent(
        a: File,
        b: File,
    ): Boolean =
        when {
            !a.exists() || !b.exists() || a.isDirectory != b.isDirectory -> false
            !a.isDirectory -> a.length() == b.length() && digest(a).contentEquals(digest(b))
            else -> {
                val aChildren = a.listFiles().orEmpty().associateBy { it.name }
                val bChildren = b.listFiles().orEmpty().associateBy { it.name }
                aChildren.keys == bChildren.keys &&
                    aChildren.all { (name, child) -> sameContent(child, bChildren.getValue(name)) }
            }
        }

    private fun digest(file: File): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                md.update(buffer, 0, read)
            }
        }
        return md.digest()
    }

    private fun copyEntry(
        source: File,
        destination: File,
    ) {
        if (source.isDirectory) {
            destination.mkdirs()
            source.listFiles().orEmpty().forEach { child ->
                copyEntry(child, File(destination, child.name))
            }
        } else {
            destination.parentFile?.mkdirs()
            source.copyTo(destination, overwrite = true)
        }
    }
}
