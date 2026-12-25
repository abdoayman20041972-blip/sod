package com.yugahashimoto.andcode.core.storage

import java.io.File

/**
 * Where the phone's own files sit, on the host and inside the PRoot sandbox.
 *
 * The sandbox used to see two directories, both app-private: the Linux rootfs and the `/workspace`
 * mount. Everything the user actually keeps on the device — a repository cloned from another
 * terminal app into `Download`, notes under `Documents`, a folder synced from a PC — was invisible.
 * The only way in was the SAF importer, which *copies* a tree into app storage, so the agent then
 * worked on a detached duplicate while the original sat untouched.
 *
 * Binding shared storage into every sandbox makes those paths first-class instead: the folder
 * picker walks them, a workspace can point straight at one, and the agent reads and writes the real
 * files. Reaching them at all needs the user to grant all-files access, which is why every accessor
 * here answers null until [install] is handed a provider that says the permission is held.
 */
object DeviceStorage {
    /** Guest path for the primary shared volume, matching the alias Android itself uses. */
    const val GUEST_SHARED_ROOT = "/sdcard"

    /**
     * Guest path for the volume list, so an SD card or a USB drive is reachable too. Bound at the
     * host's own path: a secondary volume is named by a per-device id (`/storage/1A2B-3C4D`) that
     * only means anything spelled exactly as the platform spells it.
     */
    const val GUEST_VOLUMES_ROOT = "/storage"

    /** One user-picked scoped folder bound live at [guestPath] (`/mnt/<name>`). */
    data class FolderMount(
        val hostDir: File,
        val guestPath: String,
        val readOnly: Boolean = true,
    )

    /**
     * The host directories the sandbox may reach. [sharedStorage]/[volumes] are the labelled
     * all-files opt-in only; [folders] are the phase-7 scoped folders. Default: nothing.
     */
    data class Mounts(
        val sharedStorage: File? = null,
        val volumes: File? = null,
        val folders: List<FolderMount> = emptyList(),
    ) {
        val isEmpty: Boolean
            get() = sharedStorage == null && volumes == null && folders.isEmpty()

        companion object {
            val None = Mounts()
        }
    }

    /**
     * Read through a provider rather than stored, because the answer changes without the process
     * restarting: the user grants all-files access in system settings and comes straight back.
     *
     * A process-wide hook is what the callers need. PRoot invocations are assembled by objects
     * ([com.yugahashimoto.andcode.runtime.local.ClaudeSandboxLauncher] and its siblings) reached
     * from a dozen call sites, none of which hold a `Context` to ask the permission about.
     */
    @Volatile
    private var provider: () -> Mounts = { Mounts.None }

    fun install(provider: () -> Mounts) {
        this.provider = provider
    }

    fun mounts(): Mounts = provider()

    /** PRoot `-b` arguments for whatever storage is reachable right now. */
    fun bindArguments(): List<String> = bindArguments(mounts())

    fun bindArguments(mounts: Mounts): List<String> =
        buildList {
            mounts.volumes?.let {
                add("-b")
                add("${it.absolutePath}:$GUEST_VOLUMES_ROOT")
            }
            mounts.sharedStorage?.let {
                add("-b")
                add("${it.absolutePath}:$GUEST_SHARED_ROOT")
            }
            // Scoped folders bind last, each at its own /mnt/<name>. PRoot has no read-only
            // bind; read-only folders are guarded at the approval layer (see ScopedFolders).
            mounts.folders.forEach { folder ->
                add("-b")
                add("${folder.hostDir.absolutePath}:${folder.guestPath}")
            }
        }

    /** The guest roots to offer as browsable entries, ordered as they should be shown. */
    fun guestRoots(mounts: Mounts): List<String> =
        buildList {
            mounts.sharedStorage?.let { add(GUEST_SHARED_ROOT) }
            mounts.volumes?.let { add(GUEST_VOLUMES_ROOT) }
            mounts.folders.forEach { add(it.guestPath) }
        }

    /** True when [path] names device storage rather than something inside the Linux rootfs. */
    fun isDeviceStoragePath(path: String): Boolean = guestRootOf(path) != null

    /**
     * The host directory behind a device-storage guest path, or null when the path is not device
     * storage, the permission is not held, or the path climbs back out of the mount.
     */
    fun hostDirectory(
        mounts: Mounts,
        path: String,
    ): File? {
        val root = guestRootOf(path, mounts) ?: return null
        val host =
            when (root) {
                GUEST_SHARED_ROOT -> mounts.sharedStorage
                GUEST_VOLUMES_ROOT -> mounts.volumes
                else -> mounts.folders.firstOrNull { it.guestPath == root }?.hostDir
            } ?: return null
        val relative = path.removePrefix(root).trim('/')
        val base = host.absoluteFile.normalize()
        if (relative.isEmpty()) return base
        val resolved = File(base, relative).absoluteFile.normalize()
        return resolved.takeIf { it.path.startsWith(base.path + File.separator) }
    }

    private fun guestRootOf(
        path: String,
        mounts: Mounts? = null,
    ): String? {
        // /mnt is reserved for scoped folders; with no mounts at hand any /mnt/<name> counts as
        // device storage so it never falls through to a rootfs directory of the same name.
        val folderRoots = mounts?.folders?.map { it.guestPath } ?: emptyList()
        val roots = listOf(GUEST_SHARED_ROOT, GUEST_VOLUMES_ROOT) + folderRoots
        roots.firstOrNull { path == it || path.startsWith("$it/") }?.let { return it }
        if (mounts == null && path.startsWith("${ScopedFolder.GUEST_MNT_ROOT}/")) {
            val name = path.removePrefix("${ScopedFolder.GUEST_MNT_ROOT}/").substringBefore('/')
            if (name.isNotEmpty()) return "${ScopedFolder.GUEST_MNT_ROOT}/$name"
        }
        return null
    }
}
