package com.yugahashimoto.andcode.core.storage

import java.io.File

/**
 * Sōd phase 7: scoped folders.
 *
 * By default an agent sees no device storage at all. The user may pick individual folders with
 * the Storage Access Framework (persistable grant); each picked folder that can be resolved to a
 * real host path the app itself may open is bound live into the PRoot guest at `/mnt/<name>`.
 * New folders are read-only; write access is a conscious per-folder opt-in. All-files access
 * stays a separately labelled opt-in and is never the default.
 *
 * Honest limits, stated in the UI as well:
 * - A SAF grant alone does not give PRoot a raw filesystem path. On Android 11+ scoped storage
 *   still blocks raw `File` access to most shared-storage folders unless all-files access is
 *   granted (or the folder is app-owned). Such a folder is reported unavailable and is NOT
 *   bound; it is never silently replaced by a copy or by broader access.
 * - PRoot has no read-only bind option. Read-only is therefore enforced at the approval layer
 *   (writes to a read-only mount classify as dangerous, never auto-approved, never remembered),
 *   not by the kernel. A shell command the user approves for another reason could still write.
 */
data class ScopedFolder(
    /** Persistable SAF tree URI, as a string. */
    val treeUri: String,
    val displayName: String,
    /** Single path segment under `/mnt`, unique among scoped folders. */
    val guestName: String,
    val readOnly: Boolean = true,
) {
    val guestPath: String get() = "$GUEST_MNT_ROOT/$guestName"

    companion object {
        const val GUEST_MNT_ROOT = "/mnt"
    }
}

enum class ScopedFolderStatus {
    /** Derived host path exists and the app may open it in the folder's mode; bound live. */
    AVAILABLE,

    /** No real host path could be derived from the SAF document id. Not bound. */
    NO_REAL_PATH,

    /** Path derived, but the app cannot open it raw (scoped storage / grant revoked). Not bound. */
    NO_RAW_ACCESS,

    /** Folder is writable by choice, but the host path is not writable. Not bound. */
    NOT_WRITABLE,

    /** The picked tree is a whole volume root: that is all-files access in disguise. Refused. */
    WHOLE_VOLUME,
}

object ScopedFolders {
    /**
     * Derives a host path from an external-storage document id (`primary:Download/repo`,
     * `1A2B-3C4D:notes`, `raw:/storage/...`), or null when it cannot be derived safely.
     * Whole-volume roots derive to the volume path; [statusOf] refuses those separately.
     */
    fun hostPathForDocumentId(documentId: String): String? {
        val separator = documentId.indexOf(':')
        if (separator <= 0) return null
        val volume = documentId.substring(0, separator)
        val relative = documentId.substring(separator + 1).trim('/')
        if (relative.split('/').any { it == ".." }) return null
        return when {
            volume.equals("primary", ignoreCase = true) ->
                if (relative.isEmpty()) "/storage/emulated/0" else "/storage/emulated/0/$relative"
            volume.equals("raw", ignoreCase = true) ->
                relative.takeIf { it.startsWith("storage/") }?.let { "/$it" }
            VOLUME_ID.matches(volume) ->
                if (relative.isEmpty()) "/storage/$volume" else "/storage/$volume/$relative"
            else -> null
        }
    }

    private val VOLUME_ID = Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}")

    fun isWholeVolumePath(hostPath: String): Boolean {
        val normalized = hostPath.trimEnd('/')
        return normalized == "/storage/emulated/0" ||
            normalized == "/storage" ||
            Regex("/storage/[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}").matches(normalized)
    }

    /** Availability of one folder, given its derived host path (null = underivable). */
    fun statusOf(
        folder: ScopedFolder,
        hostPath: String?,
        probe: (File) -> Pair<Boolean, Boolean> = { (it.isDirectory && it.canRead()) to it.canWrite() },
    ): ScopedFolderStatus {
        val (readable, writable) = hostPath?.let { probe(File(it)) } ?: (false to false)
        return when {
            hostPath == null -> ScopedFolderStatus.NO_REAL_PATH
            isWholeVolumePath(hostPath) -> ScopedFolderStatus.WHOLE_VOLUME
            !readable -> ScopedFolderStatus.NO_RAW_ACCESS
            !folder.readOnly && !writable -> ScopedFolderStatus.NOT_WRITABLE
            else -> ScopedFolderStatus.AVAILABLE
        }
    }

    /** A safe, unique `/mnt/<name>` segment derived from the picked folder's display name. */
    fun guestNameFor(
        displayName: String,
        taken: Set<String>,
    ): String {
        val base =
            displayName.lowercase()
                .replace(Regex("[^a-z0-9._-]+"), "-")
                .trim('-', '.')
                .take(40)
                .ifBlank { "folder" }
        if (base !in taken) return base
        var suffix = 2
        while ("$base-$suffix" in taken) suffix++
        return "$base-$suffix"
    }

    // Persistence codec: one folder per line, tab-separated, backslash-escaped. Kept pure and
    // dependency-free so it is unit-testable without Android.
    fun encode(folders: List<ScopedFolder>): String =
        folders.joinToString("\n") { folder ->
            listOf(folder.treeUri, folder.displayName, folder.guestName, if (folder.readOnly) "ro" else "rw")
                .joinToString("\t") { it.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n") }
        }

    fun decode(raw: String?): List<ScopedFolder> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.lines().mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size != 4) return@mapNotNull null
            val fields = parts.map { it.replace("\\t", "\t").replace("\\n", "\n").replace("\\\\", "\\") }
            if (fields[0].isBlank() || fields[2].isBlank() || fields[2].contains('/')) return@mapNotNull null
            ScopedFolder(
                treeUri = fields[0],
                displayName = fields[1],
                guestName = fields[2],
                // Anything not an explicit conscious "rw" decodes read-only.
                readOnly = fields[3] != "rw",
            )
        }
    }
}
