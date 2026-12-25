package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.acp.OfficialAcpMember
import com.yugahashimoto.andcode.feature.room.RoomAcpTransport
import com.yugahashimoto.andcode.feature.room.RoomAcpTransportFactory
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * Phase 13: launches an official ACP member's adapter inside the shared
 * PRoot rootfs, under the member account's isolated HOME, pinned to the
 * vendor's own unmodified CLI.
 *
 * Failure is explicit and names what is missing: the adapter binary
 * (`claude-agent-acp` / `codex-acp` / `muse-code-acp`, expected in
 * `/usr/local/bin`) or the official CLI itself. Nothing is downloaded,
 * installed, or substituted here — no `npx -y`, no other tool, no other
 * account. API-key variables are stripped (the ordinary account sign-in in
 * the isolated HOME is the auth route; a stray `META_API_KEY` /
 * `ANTHROPIC_API_KEY` / `OPENAI_API_KEY` must not silently become it).
 *
 * Muse Code note: `acp:muse-code` runs Meta's Muse Code coding agent
 * through a community ACP adapter. It is not the owner's personal Muse and
 * carries none of personal Muse's memory or chats.
 */
class OfficialAcpLauncher(
    private val runtimeDirectory: File,
    private val installedRuntimeProvider: () -> LocalRuntimeInstaller.InstalledRuntime?,
    private val githubToken: () -> String? = { null },
) : RoomAcpTransportFactory {
    override fun launch(
        member: OfficialAcpMember,
        accountId: String,
        workspaceGuestPath: String,
    ): RoomAcpTransport {
        val runtime =
            installedRuntimeProvider()
                ?: throw IllegalStateException(
                    "The local PRoot runtime is not installed, so ${member.displayName} cannot run. " +
                        "No other tool or account was substituted.",
                )
        val missing = missingGuestPaths(member, runtime.rootfs)
        if (missing.isNotEmpty()) {
            throw IllegalStateException(
                "${member.displayName} cannot run: ${missing.joinToString(", ")} " +
                    "not found inside the PRoot runtime. Install the official " +
                    "${member.baseToolId} CLI and the ACP adapter " +
                    "(${member.adapterPackage}, providing ${member.adapterCommand}) " +
                    "inside PRoot, sign in with the member's account, and retry. " +
                    "Nothing was downloaded or substituted.",
            )
        }
        val workspace = File(runtimeDirectory, "workspace").apply { mkdirs() }
        val prootTmp = File(runtimeDirectory, "proot-tmp").apply { mkdirs() }
        val logs = File(runtimeDirectory, "logs").apply { mkdirs() }
        val logFile = File(logs, "acp-${member.baseToolId}.log")
        val command = guestCommand(member, runtime, workspace, workspaceGuestPath)
        val builder =
            ProcessBuilder(command)
                .directory(runtimeDirectory)
                .redirectError(ProcessBuilder.Redirect.appendTo(logFile))
        builder.environment().apply {
            clear()
            putAll(guestEnvironment(member, runtime, prootTmp, accountId, githubToken()))
        }
        val process = builder.start()
        return ProcessRoomAcpTransport(process, member.displayName)
    }

    companion object {
        /** Guest directory the adapter binaries are expected in. */
        const val ADAPTER_BIN_DIR = "/usr/local/bin"

        fun adapterGuestPath(member: OfficialAcpMember): String = "$ADAPTER_BIN_DIR/${member.adapterCommand}"

        /** Required guest paths absent from [rootfs]; empty means launchable. */
        fun missingGuestPaths(
            member: OfficialAcpMember,
            rootfs: File,
        ): List<String> =
            (member.requiredGuestPaths + adapterGuestPath(member))
                .filter { guestPath -> !File(rootfs, guestPath.removePrefix("/")).exists() }

        internal fun guestCommand(
            member: OfficialAcpMember,
            runtime: LocalRuntimeInstaller.InstalledRuntime,
            workspaceHostDir: File,
            workspaceGuestPath: String,
        ): List<String> =
            prootCommandPrefix(runtime.commandSuite, runtime.rootfs, workspaceHostDir) +
                listOf(
                    "-w",
                    workspaceGuestPath,
                    adapterGuestPath(member),
                )

        internal fun guestEnvironment(
            member: OfficialAcpMember,
            runtime: LocalRuntimeInstaller.InstalledRuntime,
            prootTmp: File,
            accountId: String,
            githubToken: String?,
        ): Map<String, String> {
            val base =
                localRuntimeEnvironment(
                    suiteEnvironment = runtime.commandSuite.environment(),
                    prootTmp = prootTmp,
                    githubToken = githubToken,
                    toolId = member.baseToolId,
                    accountId = accountId,
                )
            val toolSpecific =
                when (member.baseToolId) {
                    "claude-code" ->
                        mapOf(
                            "USE_BUILTIN_RIPGREP" to "0",
                            "CLAUDE_CODE_DISABLE_AUTOUPDATER" to "1",
                            "IS_SANDBOX" to "1",
                            "CI" to "1",
                        )
                    else -> emptyMap()
                }
            // Pin the adapter to the vendor's installed, unmodified CLI —
            // never an adapter-bundled copy the room did not choose — and
            // strip API keys last so no layer above can reintroduce one.
            return AgentPaths.stripApiKeys(
                base + toolSpecific +
                    mapOf(
                        member.executableEnvVar to member.officialExecutable,
                        "TERM" to "xterm-256color",
                        "SSL_CERT_FILE" to "/etc/ssl/certs/ca-certificates.crt",
                        "SSL_CERT_DIR" to "/etc/ssl/certs",
                    ),
            )
        }
    }
}

/** [RoomAcpTransport] over a real PRoot child process. */
internal class ProcessRoomAcpTransport(
    private val process: Process,
    private val label: String,
) : RoomAcpTransport {
    override val input: InputStream get() = process.inputStream
    override val output: OutputStream get() = process.outputStream

    override fun isAlive(): Boolean = process.isAlive

    override fun closeStrict() {
        runCatching { process.outputStream.close() }
        // Verified death, not a signal: account switching must never race a
        // process still running under the previous account's HOME.
        ensureProcessDead(process, label)
    }
}
