package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.acp.OfficialAcpMembers
import java.io.File

/**
 * Phase 8: the single source of truth for where each official tool keeps its
 * account state inside the PRoot rootfs.
 *
 * Design invariants (owner-approved, unchanged): a member is an ordinary
 * consumer account plus its official, unmodified tool inside PRoot; no token
 * is ever read, held, or copied by the app; API keys are not the foundation
 * and are stripped from member environments by default; the owner picks the
 * account manually — nothing rotates or falls back automatically.
 *
 * Layout: every (tool, account) pair gets its own HOME,
 * `/root/agents/<tool>/<account>`, so two accounts of the same tool never
 * share a config directory and one tool's HOME contains no other tool's
 * sign-in. The pre-phase-8 layout (everything under `/root`) is the legacy
 * layout; [AgentHomeMigration] moves it into the `default` account home.
 *
 * Honest limit, stated in the UI as well: this is partial isolation, not a
 * security boundary. Every process runs under the app's single Android UID
 * with PRoot's fake root, so a process that knows another account's path can
 * still read it. The gain is that casual/`~`-relative access finds nothing
 * and deliberate access is a visible, approval-gated act (Phase 4 policy).
 */
object AgentPaths {
    /** Account id of the migrated pre-phase-8 sign-in slot. */
    const val DEFAULT_ACCOUNT = "default"

    /** Guest root under which every isolated agent home lives. */
    const val AGENTS_GUEST_ROOT = "/root/agents"

    /** Rootfs-relative form of [AGENTS_GUEST_ROOT]. */
    const val AGENTS_RELATIVE_ROOT = "root/agents"

    /** Tool ids that get an isolated home. Manual members have no sign-in. */
    val OFFICIAL_TOOLS = listOf("opencode", "claude-code", "codex", "antigravity", "muse-code")

    /**
     * Phase 13: an ACP member (`acp:claude-code`, `acp:codex`,
     * `acp:muse-code`) shares its base tool's account homes and sign-in —
     * the ACP door and the direct door of one account are the same account.
     * Every path/env/ref decision below therefore resolves through the base
     * tool, so `home:claude-code:<account>` names the same HOME whichever
     * door the member uses. Muse Code is Meta's coding agent, not the
     * owner's personal Muse (that stays the manual member).
     */
    fun baseToolId(toolId: String): String = OfficialAcpMembers.baseToolId(toolId)

    fun isOfficialTool(toolId: String): Boolean = baseToolId(toolId) in OFFICIAL_TOOLS

    /**
     * A filesystem-safe account id derived from a profile id. Profile ids are
     * UUIDs today, but the sanitizer is the guard that keeps a crafted id from
     * escaping the agents root (`../`, separators, leading dots).
     */
    fun sanitizeAccountId(raw: String?): String {
        val cleaned =
            raw.orEmpty().trim().lowercase()
                .replace(Regex("[^a-z0-9._-]"), "-")
                .trim('.', '-', '_')
        return cleaned.ifBlank { DEFAULT_ACCOUNT }
    }

    /** Guest HOME of [accountId]'s sign-in for [toolId]. */
    fun guestHome(
        toolId: String,
        accountId: String? = null,
    ): String = "$AGENTS_GUEST_ROOT/${baseToolId(toolId)}/${sanitizeAccountId(accountId)}"

    /** Rootfs-relative HOME of [accountId]'s sign-in for [toolId]. */
    fun relativeHome(
        toolId: String,
        accountId: String? = null,
    ): String = "$AGENTS_RELATIVE_ROOT/${baseToolId(toolId)}/${sanitizeAccountId(accountId)}"

    /** Host directory of [accountId]'s HOME inside [rootfs]. */
    fun hostHome(
        rootfs: File,
        toolId: String,
        accountId: String? = null,
    ): File = File(rootfs, relativeHome(toolId, accountId))

    /**
     * The `configDirRef` persisted on an account profile: a reference to the
     * isolated home, never credential material. `current`/`manual` are the
     * pre-phase-8 refs and keep their old meaning (see [accountIdOf]).
     */
    fun configDirRef(
        toolId: String,
        accountId: String,
    ): String = "home:${baseToolId(toolId)}:${sanitizeAccountId(accountId)}"

    /**
     * The account id a persisted [configDirRef] names for [toolId], or null
     * when the ref names no isolated home (manual member, or a ref for a
     * different tool). The legacy `current` slot is the migrated
     * [DEFAULT_ACCOUNT] home.
     */
    fun accountIdOf(
        toolId: String,
        configDirRef: String?,
    ): String? =
        when {
            configDirRef == null || configDirRef == "manual" -> null
            configDirRef == "current" -> DEFAULT_ACCOUNT
            else -> {
                val parts = configDirRef.split(":")
                // Strict: the account segment must already be the sanitized
                // id. A crafted segment ("../x", "a b", "") that only becomes
                // valid after sanitizing could collide with another account's
                // home, so it names no account at all.
                val account = parts.getOrNull(2)
                val valid =
                    parts.size == 3 && parts[0] == "home" && parts[1] == baseToolId(toolId) &&
                        !account.isNullOrBlank() && account == sanitizeAccountId(account)
                if (valid) account else null
            }
        }

    /**
     * True only when [configDirRef] names an isolated per-account home of
     * [toolId] itself. A `home:` ref for another tool, or a malformed one,
     * is not isolation for this tool.
     */
    fun isIsolatedRef(
        toolId: String,
        configDirRef: String?,
    ): Boolean =
        configDirRef != null && configDirRef != "current" &&
            accountIdOf(toolId, configDirRef) != null

    /**
     * Environment that points [toolId]'s official CLI at [accountId]'s home.
     * Only documented config-dir variables of each tool are used; the tool
     * binary and its auth flow are untouched.
     */
    fun environment(
        toolId: String,
        accountId: String? = null,
    ): Map<String, String> {
        val home = guestHome(toolId, accountId)
        val base =
            mapOf(
                "HOME" to home,
                "XDG_CONFIG_HOME" to "$home/.config",
                "XDG_CACHE_HOME" to "$home/.cache",
                "XDG_DATA_HOME" to "$home/.local/share",
                "XDG_STATE_HOME" to "$home/.local/state",
            )
        return base +
            when (baseToolId(toolId)) {
                "opencode" -> mapOf("OPENCODE_CONFIG_DIR" to "$home/.config/opencode")
                "claude-code" -> mapOf("CLAUDE_CONFIG_DIR" to "$home/.claude")
                "codex" -> mapOf("CODEX_HOME" to "$home/.codex")
                else -> emptyMap()
            }
    }

    /**
     * API-key variables removed from every member environment by default.
     * The foundation is the ordinary account sign-in; a stray key inherited
     * from the suite environment must not silently become the auth route
     * (or a different bill). GitHub's token is governed separately by the
     * Phase 3 gate and is not listed here.
     */
    private val API_KEY_VARIABLES =
        setOf(
            "ANTHROPIC_API_KEY",
            "OPENAI_API_KEY",
            "GEMINI_API_KEY",
            "GOOGLE_API_KEY",
            "GOOGLE_GENERATIVE_AI_API_KEY",
            "OPENROUTER_API_KEY",
            "DEEPSEEK_API_KEY",
            "GROQ_API_KEY",
            "MISTRAL_API_KEY",
            "XAI_API_KEY",
            "AZURE_OPENAI_API_KEY",
        )

    /** [environment] with API-key variables stripped (see [API_KEY_VARIABLES]). */
    fun stripApiKeys(environment: Map<String, String>): Map<String, String> =
        environment.filterKeys { key ->
            key !in API_KEY_VARIABLES && !key.endsWith("_API_KEY")
        }

    /**
     * Home-relative entries that hold [toolId]'s sign-in/config, as
     * (legacy rootfs-relative path, home-relative path) pairs. This is the
     * migration table and the credential-path catalogue in one place: adding
     * a tool entry here is what makes migration, browsing exclusion, and
     * export exclusion cover it.
     */
    fun credentialEntries(toolId: String): List<Pair<String, String>> =
        when (baseToolId(toolId)) {
            "claude-code" ->
                listOf(
                    "root/.claude" to ".claude",
                    "root/.claude.json" to ".claude.json",
                )
            "codex" ->
                listOf(
                    "root/.codex" to ".codex",
                )
            "antigravity" ->
                listOf(
                    "root/.gemini" to ".gemini",
                    "root/.config/antigravity" to ".config/antigravity",
                )
            "opencode" ->
                listOf(
                    "root/.config/opencode" to ".config/opencode",
                    "root/.local/share/opencode" to ".local/share/opencode",
                    "root/.local/state/opencode" to ".local/state/opencode",
                    "root/.cache/opencode" to ".cache/opencode",
                )
            else -> emptyList()
        }

    /** Rootfs-relative [homeRelative] inside [toolId]'s currently active account home. */
    fun activeRelative(
        toolId: String,
        homeRelative: String,
    ): String = relativeCredentialPath(toolId, AgentAccountStore.activeAccount(toolId), homeRelative)

    /** Rootfs-relative credential path of [homeRelative] for an account. */
    fun relativeCredentialPath(
        toolId: String,
        accountId: String?,
        homeRelative: String,
    ): String = "${relativeHome(toolId, accountId)}/$homeRelative"

    /**
     * True when [path] (guest-absolute `/root/...`, rootfs-relative
     * `root/...`, or a host path containing either) points at credential
     * material: any isolated agent home, or a legacy credential location.
     * Used to keep credential folders out of the file browser, sharing, and
     * export. Matching is segment-based so `/root/agents-notes` or a project
     * folder named `.codex-backup` is not caught.
     */
    fun isCredentialPath(path: String): Boolean {
        val normalized = path.replace('\\', '/').trimEnd('/')
        val segments = normalized.split('/').filter { it.isNotEmpty() && it != "." }
        // Traversal, and migration leftovers holding credential copies.
        val suspiciousSegment =
            segments.any {
                it == ".." || it.startsWith(".migration-backup-") ||
                    it.startsWith(".migration-staging-")
            }
        if (suspiciousSegment) return true
        // Any isolated home: .../root/agents/<tool>/<account>/...
        val agentsIndex = segments.windowed(2).indexOfFirst { it == listOf("root", "agents") }
        val isolatedHome =
            (agentsIndex >= 0 && segments.size > agentsIndex + 2) ||
                normalized == AGENTS_GUEST_ROOT || normalized == AGENTS_RELATIVE_ROOT
        if (isolatedHome) return true
        // Legacy locations directly under the shared /root home.
        val legacyTails =
            OFFICIAL_TOOLS.flatMap { credentialEntries(it).map { (legacy, _) -> legacy } } +
                listOf("root/.git-credentials")
        return legacyTails.any { legacy ->
            normalized == legacy ||
                normalized == "/$legacy" ||
                normalized.startsWith("$legacy/") ||
                normalized.startsWith("/$legacy/") ||
                normalized.contains("/$legacy/") ||
                normalized.endsWith("/$legacy")
        }
    }
}
