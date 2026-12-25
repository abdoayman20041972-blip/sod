package com.yugahashimoto.andcode.core.acp

/**
 * Phase 13: official room members reached over the Agent Client Protocol.
 *
 * These are additional doors beside the existing direct members (`claude-code`,
 * `codex`), never a silent replacement for them: a member's tool id names the
 * door the owner picked, and only that door runs.
 *
 * Honest shape of each door: none of Claude Code, Codex, or Muse Code speaks
 * ACP natively today. Each is driven through a separate ACP adapter process
 * ([adapterCommand]) that launches the vendor's own unmodified CLI
 * ([officialExecutable]) signed in with the owner's ordinary account in that
 * account's isolated HOME. The Claude/Codex adapters are maintained by the
 * Agent Client Protocol project; the Muse Code adapter is a community
 * adapter, not a Meta product. Sōd never downloads or installs an adapter
 * implicitly (no `npx -y` download-and-execute): the adapter and the official
 * CLI must already be present inside PRoot, or the turn fails explicitly
 * naming what is missing. No API key is the foundation; API-key variables are
 * stripped from the member environment and the account sign-in is the route.
 *
 * `acp:muse-code` is Meta's Muse Code coding agent. It is not the owner's
 * personal Muse, has none of personal Muse's memory or chats, and is a
 * different member from the manual `manual:muse` experimental member, which
 * stays exactly as it was.
 */
data class OfficialAcpMember(
    /** Room tool id, e.g. `acp:claude-code`. */
    val toolId: String,
    /**
     * The underlying official tool whose account HOME, sign-in, and account
     * switching this member shares: an ACP Claude member and a direct Claude
     * member bound to profiles with the same account id are the same sign-in.
     */
    val baseToolId: String,
    val displayName: String,
    /** ACP adapter binary expected on the guest PATH / in `/usr/local/bin`. */
    val adapterCommand: String,
    /** Package that provides [adapterCommand], named in missing-tool failures. */
    val adapterPackage: String,
    /** The vendor's official, unmodified CLI the adapter drives. */
    val officialExecutable: String,
    /** Guest paths checked before launch; every one must exist. */
    val requiredGuestPaths: List<String>,
    /** Environment variable that pins the official executable for the adapter. */
    val executableEnvVar: String,
)

object OfficialAcpMembers {
    const val PREFIX = "acp:"

    val CLAUDE_CODE =
        OfficialAcpMember(
            toolId = "acp:claude-code",
            baseToolId = "claude-code",
            displayName = "Claude Code (ACP)",
            adapterCommand = "claude-agent-acp",
            adapterPackage = "@agentclientprotocol/claude-agent-acp",
            officialExecutable = "/usr/bin/claude",
            requiredGuestPaths = listOf("/usr/bin/claude"),
            executableEnvVar = "CLAUDE_CODE_EXECUTABLE",
        )

    val CODEX =
        OfficialAcpMember(
            toolId = "acp:codex",
            baseToolId = "codex",
            displayName = "Codex (ACP)",
            adapterCommand = "codex-acp",
            adapterPackage = "@agentclientprotocol/codex-acp",
            officialExecutable = "/usr/local/bin/codex",
            requiredGuestPaths = listOf("/usr/local/bin/codex"),
            executableEnvVar = "CODEX_PATH",
        )

    val MUSE_CODE =
        OfficialAcpMember(
            toolId = "acp:muse-code",
            baseToolId = "muse-code",
            displayName = "Muse Code (ACP)",
            adapterCommand = "muse-code-acp",
            adapterPackage = "@bex-co/muse-code-acp",
            officialExecutable = "/usr/local/bin/muse",
            requiredGuestPaths = listOf("/usr/local/bin/muse"),
            executableEnvVar = "MUSE_CODE_EXECUTABLE",
        )

    val ALL: List<OfficialAcpMember> = listOf(CLAUDE_CODE, CODEX, MUSE_CODE)

    fun isAcpTool(toolId: String): Boolean = fromToolId(toolId) != null

    fun fromToolId(toolId: String): OfficialAcpMember? = ALL.firstOrNull { it.toolId == toolId }

    /**
     * The base official tool behind [toolId]: itself for direct tools, the
     * underlying tool for ACP members. Unknown ids pass through unchanged so
     * callers keep failing explicitly on them instead of guessing.
     */
    fun baseToolId(toolId: String): String = fromToolId(toolId)?.baseToolId ?: toolId
}
