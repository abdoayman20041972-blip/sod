package com.yugahashimoto.andcode.runtime.local

import java.io.File

/**
 * Phase 8: which account of each official tool is currently active.
 *
 * Switching is manual only: the owner picks an account profile (in the room
 * wizard or by running a member bound to that profile), and that pick is
 * what [setActive] records. There is deliberately no rotation, no quota-based
 * fallback, and no automatic switch on failure — a member whose account is
 * exhausted fails honestly under its own name.
 *
 * The store holds account ids only, never credential material. It persists
 * to a small plain file in app-private storage so a process restart keeps
 * the owner's last manual pick; before [init] (unit tests, early startup)
 * every tool answers [AgentPaths.DEFAULT_ACCOUNT].
 */
object AgentAccountStore {
    private val lock = Any()
    private val active = mutableMapOf<String, String>()
    private var storeFile: File? = null

    /** Loads persisted picks from [file] (app-private). Safe to call once at startup. */
    fun init(file: File) {
        synchronized(lock) {
            storeFile = file
            active.clear()
            runCatching {
                if (file.isFile) {
                    file.readLines().forEach { line ->
                        val parts = line.split("=", limit = 2)
                        if (parts.size == 2 && AgentPaths.isOfficialTool(parts[0].trim())) {
                            active[parts[0].trim()] = AgentPaths.sanitizeAccountId(parts[1])
                        }
                    }
                }
            }
        }
    }

    /** The account id [toolId] processes must launch with right now. */
    fun activeAccount(toolId: String): String =
        synchronized(lock) { active[toolId] ?: AgentPaths.DEFAULT_ACCOUNT }

    /**
     * Records the owner's manual pick for [toolId]. Returns true when the
     * pick changed, which is the caller's signal that the tool's running
     * process must restart before its next turn — a live process keeps the
     * HOME it was launched with.
     */
    fun setActive(
        toolId: String,
        accountId: String,
    ): Boolean {
        if (!AgentPaths.isOfficialTool(toolId)) return false
        val sanitized = AgentPaths.sanitizeAccountId(accountId)
        synchronized(lock) {
            val changed = activeAccount(toolId) != sanitized
            active[toolId] = sanitized
            if (changed) persistLocked()
            return changed
        }
    }

    private fun persistLocked() {
        val file = storeFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(active.entries.sortedBy { it.key }.joinToString("\n") { "${it.key}=${it.value}" })
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }

    /** Test hook: forget picks and persistence. */
    internal fun resetForTest() {
        synchronized(lock) {
            active.clear()
            storeFile = null
        }
    }
}
