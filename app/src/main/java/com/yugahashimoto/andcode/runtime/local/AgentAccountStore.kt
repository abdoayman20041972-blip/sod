package com.yugahashimoto.andcode.runtime.local

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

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
 *
 * P0: a persisted pick that is not already a strict sanitized id is never
 * sanitized into some other account's home, and never silently replaced by
 * the default either — [activeAccount] fails explicitly for that tool until
 * the owner makes a fresh pick with [setActive]. A pick that cannot be
 * persisted durably also fails explicitly instead of reverting to the
 * previous account after a restart.
 */
object AgentAccountStore {
    private val lock = Any()
    private val active = mutableMapOf<String, String>()
    private val invalid = mutableSetOf<String>()
    private var storeFile: File? = null

    /** Loads persisted picks from [file] (app-private). Safe to call once at startup. */
    fun init(file: File) {
        synchronized(lock) {
            storeFile = file
            active.clear()
            invalid.clear()
            runCatching {
                if (file.isFile) {
                    file.readLines().forEach { line ->
                        val parts = line.split("=", limit = 2)
                        if (parts.size == 2 && AgentPaths.isOfficialTool(parts[0].trim())) {
                            val toolId = AgentPaths.baseToolId(parts[0].trim())
                            val accountId = parts[1].trim()
                            if (isStrictAccountId(accountId)) {
                                active[toolId] = accountId
                                invalid -= toolId
                            } else {
                                active -= toolId
                                invalid += toolId
                            }
                        }
                    }
                }
            }.onFailure {
                // An unreadable store must not silently revert every tool
                // to the default account.
                if (file.isFile) invalid += AgentPaths.OFFICIAL_TOOLS
            }
        }
    }

    private fun isStrictAccountId(accountId: String): Boolean =
        accountId.isNotBlank() && accountId == AgentPaths.sanitizeAccountId(accountId)

    /**
     * The account id [toolId] processes must launch with right now. Throws
     * when the persisted pick was malformed: launching under a substituted
     * account would consume that account's sign-in and quota silently.
     */
    fun activeAccount(toolId: String): String {
        // Phase 13: ACP and direct doors of one tool share one account pick.
        val baseToolId = AgentPaths.baseToolId(toolId)
        return synchronized(lock) {
            check(baseToolId !in invalid) {
                "persisted account pick for $baseToolId is malformed; pick an account again"
            }
            active[baseToolId] ?: AgentPaths.DEFAULT_ACCOUNT
        }
    }

    /**
     * Records the owner's manual pick for [toolId]. Returns true when the
     * pick changed, which is the caller's signal that the tool's running
     * process must restart before its next turn — a live process keeps the
     * HOME it was launched with. Throws on a malformed id or when the pick
     * cannot be persisted, so no caller proceeds on a switch that a restart
     * would silently undo.
     */
    fun setActive(
        toolId: String,
        accountId: String,
    ): Boolean {
        require(AgentPaths.isOfficialTool(toolId)) { "not an official tool: $toolId" }
        require(isStrictAccountId(accountId)) { "malformed account id for $toolId" }
        val baseToolId = AgentPaths.baseToolId(toolId)
        synchronized(lock) {
            val changed = baseToolId in invalid || active[baseToolId] != accountId
            if (changed) {
                // Persist first, mutate memory only on success: if the
                // write fails the turn is rejected AND memory still names
                // the previous account, so the next turn cannot connect
                // under the new account while a restart would revert to
                // the old one.
                val next = active.toMutableMap()
                next[baseToolId] = accountId
                persistLocked(next)
                active.clear()
                active.putAll(next)
                invalid -= baseToolId
            }
            return changed
        }
    }

    private fun persistLocked(picks: Map<String, String> = active) {
        val file = storeFile ?: return
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(picks.entries.sortedBy { it.key }.joinToString("\n") { "${it.key}=${it.value}" })
        FileChannel.open(tmp.toPath(), StandardOpenOption.WRITE).use { it.force(true) }
        check(tmp.renameTo(file)) { "could not persist account pick" }
        file.parentFile?.let { dir ->
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
        }
    }

    /** Test hook: forget picks and persistence. */
    internal fun resetForTest() {
        synchronized(lock) {
            active.clear()
            invalid.clear()
            storeFile = null
        }
    }
}
