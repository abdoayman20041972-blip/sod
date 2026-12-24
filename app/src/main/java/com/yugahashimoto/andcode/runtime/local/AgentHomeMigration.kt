package com.yugahashimoto.andcode.runtime.local

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/**
 * Phase 8: moves a tool's pre-phase-8 sign-in/config out of the shared
 * `/root` home into its isolated default-account home
 * ([AgentPaths.relativeHome]).
 *
 * Rules that protect the only copy of a sign-in (P0-hardened):
 * - The legacy entry is the backup until the destination is verified: it is
 *   copied to a staging sibling, the staging tree is content-verified
 *   against the legacy tree (names, sizes, SHA-256 of every file), fsynced,
 *   renamed into place, and verified again. Only then is the legacy entry
 *   deleted. At no point is the sole complete copy deleted or overwritten.
 * - A journal file names the entry being installed, so a crash mid-install
 *   is distinguishable from a legitimately pre-existing isolated home: a
 *   journalled destination may be partial and is replaced from the intact
 *   legacy entry; an unjournalled existing destination is left untouched
 *   (the isolated home wins; a stale legacy copy is reported, not merged).
 *   Once the destination is verified, the journal flips to an `installed:`
 *   state before the source is deleted, so a crash during that deletion
 *   (source left partial) resumes by cleaning the source up — never by
 *   reinstalling the partial source over the complete destination. A plain
 *   journal with a source that is already a subset of the destination is
 *   the same state from the older scheme and is cleaned up the same way.
 * - Leftover backups from a crashed run are never installed over an
 *   unjournalled destination: that destination may be newer than the
 *   backup, so the disagreement is reported as a conflict and both copies
 *   are kept. A backup is deleted only after the destination is verified
 *   to hold the same content, and any backup that disagrees keeps the
 *   report unclean.
 * - Symlinks are never followed: a symlinked entry or child is copied as a
 *   link with the same target, deletion removes the link itself, and a
 *   symlinked parent component, journal, marker, or backup root fails the
 *   entry instead of writing through it into another account's home.
 * - Failures and conflicts are reported, never swallowed, and the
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
        val conflicts: List<String> = emptyList(),
    ) {
        // skippedExisting is not clean: a legacy copy left beside an
        // existing destination is an unresolved duplicate credential, so
        // no completion marker is written and the next run re-reports it
        // instead of blessing it silently.
        val isClean: Boolean get() = failed.isEmpty() && conflicts.isEmpty() && skippedExisting.isEmpty()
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
        val entries = AgentPaths.credentialEntries(toolId)
        val home = AgentPaths.hostHome(rootfs, toolId)
        if (!prepareHome(rootfs, home)) {
            return Report(toolId, emptyList(), emptyList(), entries.map { it.first })
        }
        val moved = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val conflicts = mutableListOf<String>()
        val journal = File(home, ".migration-journal-$toolId")

        for ((legacyRelative, homeRelative) in entries) {
            val result = migrateEntry(rootfs, toolId, home, journal, legacyRelative, homeRelative)
            when (result.outcome) {
                Outcome.MOVED -> moved += legacyRelative
                Outcome.SKIPPED -> skipped += legacyRelative
                Outcome.FAILED -> failed += legacyRelative
                Outcome.NONE -> Unit
            }
            if (result.conflict) conflicts += legacyRelative
        }
        val report = Report(toolId, moved, skipped, failed, conflicts)
        if (report.isClean) writeMarker(home, toolId)
        return report
    }

    /** Home must be a real directory: a symlinked component points elsewhere. */
    private fun prepareHome(
        rootfs: File,
        home: File,
    ): Boolean {
        val components =
            listOf(
                File(rootfs, "root/agents"),
                home.parentFile,
                home,
            )
        if (components.any { it != null && Files.isSymbolicLink(it.toPath()) }) return false
        home.mkdirs()
        return home.isDirectory && !Files.isSymbolicLink(home.toPath())
    }

    private fun writeMarker(
        home: File,
        toolId: String,
    ) {
        runCatching {
            val marker = File(home, MARKER_NAME)
            if (Files.isSymbolicLink(marker.toPath())) marker.delete()
            marker.writeText(toolId)
            MigrationTree.syncFile(marker)
            MigrationTree.syncDir(home)
        }
    }

    private enum class Outcome { MOVED, SKIPPED, FAILED, NONE }

    private data class EntryResult(
        val outcome: Outcome,
        val conflict: Boolean = false,
    )

    /** One credential entry; failures keep legacy/backup copies for recovery. */
    private fun migrateEntry(
        rootfs: File,
        toolId: String,
        home: File,
        journal: File,
        legacyRelative: String,
        homeRelative: String,
    ): EntryResult {
        val legacy = File(rootfs, legacyRelative)
        val destination = File(home, homeRelative)
        val staging = File(destination.parentFile, ".migration-staging-${destination.name}")
        if (hasSymlinkedParent(rootfs, legacy) || hasSymlinkedParent(home, destination)) {
            return EntryResult(Outcome.FAILED)
        }
        val journalState = readJournal(journal)
        val journalled = journalState == homeRelative
        val installed = journalState == "installed:$homeRelative"
        val backups = leftoverBackups(rootfs, toolId, homeRelative)
        val entry = Entry(legacy, destination, staging, journal, homeRelative, backups)
        return runCatching {
            when {
                MigrationTree.lexists(legacy) && MigrationTree.lexists(destination) && installed ->
                    finishInstalled(entry)
                MigrationTree.lexists(legacy) && MigrationTree.lexists(destination) && journalled &&
                    MigrationTree.isSubset(legacy, destination) ->
                    // Crash while deleting the source after a verified
                    // install: the destination is complete, the source is
                    // the partial remainder. Clean up, never reinstall.
                    finishInstalled(entry)
                MigrationTree.lexists(legacy) && MigrationTree.lexists(destination) && !journalled ->
                    // A real pre-existing isolated home wins.
                    EntryResult(Outcome.SKIPPED, cleanupBackups(entry))
                MigrationTree.lexists(legacy) -> installFrom(entry, legacy)
                MigrationTree.lexists(destination) -> recoverDestination(entry, journalled, installed)
                backups.isNotEmpty() -> installFromBackups(entry)
                else -> {
                    MigrationTree.deleteTree(staging)
                    if (journalled || installed) clearJournal(journal)
                    EntryResult(Outcome.NONE)
                }
            }
        }.getOrElse { EntryResult(Outcome.FAILED) }
    }

    private data class Entry(
        val legacy: File,
        val destination: File,
        val staging: File,
        val journal: File,
        val homeRelative: String,
        val backups: List<File>,
    )

    /** Destination already verified complete: remove the source remainder. */
    private fun finishInstalled(entry: Entry): EntryResult {
        check(MigrationTree.deleteTree(entry.legacy)) { "could not remove migrated source remainder" }
        entry.legacy.parentFile?.let(MigrationTree::syncDir)
        MigrationTree.deleteTree(entry.staging)
        clearJournal(entry.journal)
        return EntryResult(Outcome.MOVED, cleanupBackups(entry))
    }

    private fun installFrom(
        entry: Entry,
        source: File,
    ): EntryResult {
        installVerified(source, entry.staging, entry.destination, entry.journal, entry.homeRelative)
        return EntryResult(Outcome.MOVED, cleanupBackups(entry))
    }

    /** No legacy, no destination: backups are the only copies left. */
    private fun installFromBackups(entry: Entry): EntryResult {
        val first = entry.backups.first()
        if (entry.backups.any { !MigrationTree.sameContent(it, first) }) {
            // Backups disagree and nothing proves which is newest: keep
            // every copy and report the conflict instead of guessing.
            return EntryResult(Outcome.NONE, conflict = true)
        }
        return installFrom(entry, first)
    }

    /**
     * Legacy gone, destination present. A disagreeing backup may replace
     * the destination only when a journal proves the destination is our
     * own partial install; an unjournalled destination may be newer than
     * the backup, so replacing it could destroy the current sign-in.
     */
    private fun recoverDestination(
        entry: Entry,
        journalled: Boolean,
        installed: Boolean,
    ): EntryResult {
        val disagreeing = entry.backups.filter { !MigrationTree.sameContent(it, entry.destination) }
        val result =
            when {
                disagreeing.isEmpty() -> EntryResult(Outcome.NONE, cleanupBackups(entry))
                !journalled -> EntryResult(Outcome.NONE, conflict = true)
                disagreeing.any { !MigrationTree.sameContent(it, disagreeing.first()) } ->
                    EntryResult(Outcome.NONE, conflict = true)
                else -> installFrom(entry, disagreeing.first())
            }
        MigrationTree.deleteTree(entry.staging)
        if (journalled || installed) clearJournal(entry.journal)
        return result
    }

    /** Migrates every official tool sharing [rootfs] (all but Antigravity's own). */
    fun migrateSharedRootfs(rootfs: File): List<Report> = listOf("opencode", "claude-code", "codex").map { migrate(rootfs, it) }

    /**
     * Installs [source] at [destination] without ever destroying the only
     * complete copy: stage beside the destination, content-verify and
     * fsync the staging tree, journal the install, rename into place
     * (replacing a journalled partial destination), verify again, flip the
     * journal to `installed:`, and only then delete [source].
     */
    private fun installVerified(
        source: File,
        staging: File,
        destination: File,
        journal: File,
        homeRelative: String,
    ) {
        check(MigrationTree.deleteTree(staging)) { "could not clear staging" }
        staging.parentFile?.mkdirs()
        MigrationTree.copyEntry(source, staging)
        check(MigrationTree.sameContent(source, staging)) { "staging copy differs from source" }
        MigrationTree.syncTree(staging)
        writeJournal(journal, homeRelative)
        destination.parentFile?.mkdirs()
        if (MigrationTree.lexists(destination)) {
            // Journalled partial from a crashed install: the verified
            // staging tree and the intact source make replacing it safe.
            check(MigrationTree.deleteTree(destination)) { "could not clear partial destination" }
        }
        if (!staging.renameTo(destination)) {
            MigrationTree.copyEntry(staging, destination)
            check(MigrationTree.sameContent(source, destination)) { "installed copy differs from source" }
            MigrationTree.syncTree(destination)
            check(MigrationTree.deleteTree(staging)) { "could not clear staging after copy" }
        }
        check(MigrationTree.sameContent(source, destination)) { "destination differs from source after install" }
        destination.parentFile?.let(MigrationTree::syncDir)
        // Destination verified complete and durable: record that before
        // deleting the source, so a crash mid-deletion cannot reinstall
        // a partial source over it.
        writeJournal(journal, "installed:$homeRelative")
        check(MigrationTree.deleteTree(source)) { "could not remove source after verified install" }
        source.parentFile?.let(MigrationTree::syncDir)
        clearJournal(journal)
    }

    private fun readJournal(journal: File): String? {
        if (Files.isSymbolicLink(journal.toPath())) {
            // A planted link could fake a journal state or redirect the
            // journal write into another file: remove the link, trust none.
            journal.delete()
            return null
        }
        return if (journal.isFile) journal.readText().trim() else null
    }

    private fun writeJournal(
        journal: File,
        state: String,
    ) {
        if (Files.isSymbolicLink(journal.toPath())) journal.delete()
        journal.parentFile?.mkdirs()
        journal.writeText(state)
        MigrationTree.syncFile(journal)
        journal.parentFile?.let(MigrationTree::syncDir)
    }

    private fun clearJournal(journal: File) {
        if (MigrationTree.lexists(journal)) journal.delete()
        journal.parentFile?.let(MigrationTree::syncDir)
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
            .filter { dir ->
                dir.isDirectory && !Files.isSymbolicLink(dir.toPath()) &&
                    prefixes.any { dir.name.startsWith(it) }
            }
            .map { File(it, homeRelative) }
            .filter { MigrationTree.lexists(it) && !hasSymlinkedParent(it.parentFile?.parentFile ?: root, it) }
            .sortedBy { it.path }
    }

    /**
     * Deletes leftover backups only where the destination is verified to
     * hold the same content. Returns true when a disagreeing backup had to
     * be kept — a conflict the report must not call clean.
     */
    private fun cleanupBackups(entry: Entry): Boolean {
        entry.backups.forEach { backup ->
            if (!MigrationTree.lexists(backup) ||
                (MigrationTree.lexists(entry.destination) && MigrationTree.sameContent(backup, entry.destination))
            ) {
                MigrationTree.deleteTree(backup)
                removeEmptyBackupParents(backup)
            }
        }
        return entry.backups.any { MigrationTree.lexists(it) }
    }

    /** Removes now-empty `.migration-backup-*` ancestors of [backup]. */
    private fun removeEmptyBackupParents(backup: File) {
        var parent = backup.parentFile
        while (parent != null && isRemovableBackupParent(parent)) {
            parent = parent.parentFile
        }
    }

    private fun isRemovableBackupParent(parent: File): Boolean =
        parent.name.startsWith(".migration-backup-") &&
            !Files.isSymbolicLink(parent.toPath()) && parent.delete()

    /** True when a component between [base] and [file] (exclusive) is a link. */
    private fun hasSymlinkedParent(
        base: File,
        file: File,
    ): Boolean {
        var current = file.parentFile
        while (current != null && current.path != base.path) {
            if (Files.isSymbolicLink(current.toPath())) return true
            if (!current.path.startsWith(base.path)) break
            current = current.parentFile
        }
        return false
    }
}

/** Tree copy/compare/delete/fsync helpers that never follow symlinks. */
private object MigrationTree {
    fun lexists(file: File): Boolean = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    /** Deletes a tree without following symlinks: a link deletes as a link. */
    fun deleteTree(file: File): Boolean =
        when {
            !lexists(file) -> true
            Files.isSymbolicLink(file.toPath()) || !file.isDirectory -> file.delete()
            else -> {
                val childrenGone = file.listFiles().orEmpty().all { deleteTree(it) }
                childrenGone && file.delete()
            }
        }

    /** True when every part of [a] is present identically in [b]. */
    fun isSubset(
        a: File,
        b: File,
    ): Boolean =
        when {
            Files.isSymbolicLink(a.toPath()) ->
                Files.isSymbolicLink(b.toPath()) &&
                    Files.readSymbolicLink(a.toPath()) == Files.readSymbolicLink(b.toPath())
            !a.isDirectory -> b.isFile && !Files.isSymbolicLink(b.toPath()) && sameContent(a, b)
            else ->
                b.isDirectory && !Files.isSymbolicLink(b.toPath()) &&
                    a.listFiles().orEmpty().all { isSubset(it, File(b, it.name)) }
        }

    /** True when both trees hold the same relative paths with identical bytes. */
    fun sameContent(
        a: File,
        b: File,
    ): Boolean =
        when {
            !lexists(a) || !lexists(b) -> false
            Files.isSymbolicLink(a.toPath()) || Files.isSymbolicLink(b.toPath()) ->
                Files.isSymbolicLink(a.toPath()) && Files.isSymbolicLink(b.toPath()) &&
                    Files.readSymbolicLink(a.toPath()) == Files.readSymbolicLink(b.toPath())
            a.isDirectory != b.isDirectory -> false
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

    fun copyEntry(
        source: File,
        destination: File,
    ) {
        when {
            Files.isSymbolicLink(source.toPath()) -> {
                destination.parentFile?.mkdirs()
                Files.createSymbolicLink(
                    destination.toPath(),
                    Files.readSymbolicLink(source.toPath()),
                )
            }
            source.isDirectory -> {
                destination.mkdirs()
                source.listFiles().orEmpty().forEach { child ->
                    copyEntry(child, File(destination, child.name))
                }
                copyPermissions(source, destination)
            }
            else -> {
                destination.parentFile?.mkdirs()
                source.copyTo(destination, overwrite = true)
                copyPermissions(source, destination)
            }
        }
    }

    /** Best effort: credential files keep the mode the tool wrote them with. */
    private fun copyPermissions(
        source: File,
        destination: File,
    ) {
        runCatching {
            Files.setPosixFilePermissions(
                destination.toPath(),
                Files.getPosixFilePermissions(source.toPath()),
            )
        }
    }

    /** Fsyncs every file and directory so a power loss cannot unwrite it. */
    fun syncTree(file: File) {
        when {
            Files.isSymbolicLink(file.toPath()) -> Unit
            file.isDirectory -> {
                file.listFiles().orEmpty().forEach(::syncTree)
                syncDir(file)
            }
            file.isFile -> syncFile(file)
        }
    }

    fun syncFile(file: File) {
        FileChannel.open(file.toPath(), StandardOpenOption.WRITE).use { it.force(true) }
    }

    fun syncDir(dir: File) {
        FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
    }
}
