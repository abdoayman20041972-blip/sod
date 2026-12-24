package com.yugahashimoto.andcode.core.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import java.io.File

/**
 * Persists the user's scoped folders (phase 7) and the labelled all-files opt-in.
 *
 * The SAF tree URI and its persistable grant are what the user actually approved; the derived
 * host path is recomputed on every read and re-probed, so a revoked grant, a removed SD card or
 * scoped-storage blocking raw access turns the folder unavailable instead of binding something
 * stale. Nothing here ever widens access on its own: all-files needs both the system grant and
 * [allFilesEnabled], which defaults to false.
 */
class ScopedFolderStore(
    private val context: Context,
) {
    private val preferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun folders(): List<ScopedFolder> = ScopedFolders.decode(preferences.getString(KEY_FOLDERS, null))

    var allFilesEnabled: Boolean
        get() = preferences.getBoolean(KEY_ALL_FILES, false)
        set(value) {
            preferences.edit().putBoolean(KEY_ALL_FILES, value).apply()
        }

    /** Adds a picked SAF tree read-only. Returns the stored folder, or null if already present. */
    fun add(treeUri: Uri): ScopedFolder? {
        val existing = folders()
        if (existing.any { it.treeUri == treeUri.toString() }) return null
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        val displayName =
            runCatching { DocumentFile.fromTreeUri(context, treeUri)?.name }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: treeUri.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/')
                ?: "folder"
        val folder =
            ScopedFolder(
                treeUri = treeUri.toString(),
                displayName = displayName,
                guestName = ScopedFolders.guestNameFor(displayName, existing.map { it.guestName }.toSet()),
                readOnly = true,
            )
        save(existing + folder)
        return folder
    }

    fun remove(guestName: String) {
        val existing = folders()
        val removed = existing.firstOrNull { it.guestName == guestName } ?: return
        save(existing - removed)
        runCatching {
            context.contentResolver.releasePersistableUriPermission(
                Uri.parse(removed.treeUri),
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
    }

    /** The conscious per-folder write opt-in (or back to read-only). */
    fun setReadOnly(
        guestName: String,
        readOnly: Boolean,
    ) {
        save(folders().map { if (it.guestName == guestName) it.copy(readOnly = readOnly) else it })
    }

    private fun save(folders: List<ScopedFolder>) {
        preferences.edit().putString(KEY_FOLDERS, ScopedFolders.encode(folders)).apply()
    }

    /** Derived host path for a folder, or null when the SAF id cannot be mapped to one. */
    fun hostPathOf(folder: ScopedFolder): String? {
        val uri = runCatching { Uri.parse(folder.treeUri) }.getOrNull() ?: return null
        val documentId =
            runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
        return ScopedFolders.hostPathForDocumentId(documentId)
    }

    fun statusOf(folder: ScopedFolder): ScopedFolderStatus {
        // A revoked persistable grant means the user withdrew this folder in system settings;
        // report it unavailable even if the raw path happens to be openable.
        val granted =
            runCatching {
                context.contentResolver.persistedUriPermissions.any {
                    it.uri.toString() == folder.treeUri && it.isReadPermission
                }
            }.getOrDefault(false)
        if (!granted) return ScopedFolderStatus.NO_RAW_ACCESS
        return ScopedFolders.statusOf(folder, hostPathOf(folder))
    }

    /** Only AVAILABLE folders become mounts; unavailable ones are never bound. */
    fun folderMounts(): List<DeviceStorage.FolderMount> =
        folders().mapNotNull { folder ->
            if (statusOf(folder) != ScopedFolderStatus.AVAILABLE) return@mapNotNull null
            val hostPath = hostPathOf(folder) ?: return@mapNotNull null
            DeviceStorage.FolderMount(
                hostDir = File(hostPath),
                guestPath = folder.guestPath,
                readOnly = folder.readOnly,
            )
        }

    /** Guest paths of read-only mounts, for the approval layer. */
    fun readOnlyGuestPaths(): List<String> =
        folderMounts().filter { it.readOnly }.map { it.guestPath }

    companion object {
        private const val PREFS_NAME = "sod_scoped_folders"
        private const val KEY_FOLDERS = "folders"
        private const val KEY_ALL_FILES = "all_files_enabled"
    }
}
