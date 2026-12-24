package com.yugahashimoto.andcode.runtime.local

import java.io.File

/**
 * Phase 8: moves a tool's pre-phase-8 sign-in/config out of the shared
 * `/root` home into its isolated default-account home
 * ([AgentPaths.relativeHome]).
 *
 * Rules that protect the only copy of a sign-in:
 * - Move, never copy-and-keep: after migration the legacy location is gone,
 *   so no second readable copy of the credentials remains in the shared home.
 * - A temporary backup copy is taken before each move and removed only after
 *   the moved entry is verified in place; on any failure the entry is
 *   restored from the backup and reported, never left half-moved.
 * - An entry whose destination already exists is left untouched (the
 *   isolated home wins; a stale legacy copy is reported, not merged).
 * - Idempotent: a marker file in the new home records completion, and a
 *   second run with nothing legacy left is a no-op.
 *
 * The app never reads credential contents here — entries move as opaque
 * files/directories, exactly as the official tool wrote them.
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
        clock: () -> Long = System::currentTimeMillis,
    ): Report {
        val home = AgentPaths.hostHome(rootfs, toolId)
        home.mkdirs()
        val moved = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val backupRoot = File(rootfs, "root/.migration-backup-$toolId-${clock()}")

        for ((legacyRelative, homeRelative) in AgentPaths.credentialEntries(toolId)) {
            val legacy = File(rootfs, legacyRelative)
            val destination = File(home, homeRelative)
            if (!legacy.exists() || destination.exists()) {
                if (legacy.exists()) skipped += legacyRelative
            } else {
                val backup = File(backupRoot, homeRelative)
                val ok =
                    runCatching {
                        backup.parentFile?.mkdirs()
                        copyEntry(legacy, backup)
                        destination.parentFile?.mkdirs()
                        moveEntry(legacy, destination)
                        check(destination.exists()) { "destination missing after move" }
                        // Verified in place: the temporary backup has done its job.
                        backup.deleteRecursively()
                    }.isSuccess
                if (ok) {
                    moved += legacyRelative
                } else {
                    failed += legacyRelative
                    // Restore the only copy if the move half-happened.
                    runCatching {
                        if (!legacy.exists() && backup.exists()) {
                            legacy.parentFile?.mkdirs()
                            moveEntry(backup, legacy)
                        }
                    }
                }
            }
        }
        backupRoot.deleteRecursively()
        if (failed.isEmpty()) {
            runCatching { File(home, MARKER_NAME).writeText(toolId) }
        }
        return Report(toolId, moved, skipped, failed)
    }

    /** Migrates every official tool sharing [rootfs] (all but Antigravity's own). */
    fun migrateSharedRootfs(rootfs: File): List<Report> = listOf("opencode", "claude-code", "codex").map { migrate(rootfs, it) }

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
            source.copyTo(destination, overwrite = true)
        }
    }

    private fun moveEntry(
        source: File,
        destination: File,
    ) {
        if (source.renameTo(destination)) return
        copyEntry(source, destination)
        check(destination.exists()) { "copy fallback produced no destination" }
        check(source.deleteRecursively()) { "could not remove legacy entry after copy" }
    }
}
