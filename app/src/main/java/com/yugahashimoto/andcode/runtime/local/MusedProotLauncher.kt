package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.feature.room.ExternalBoundary
import com.yugahashimoto.andcode.feature.room.ExternalMemberConfig
import com.yugahashimoto.andcode.feature.room.ExternalPreset
import com.yugahashimoto.andcode.feature.room.MusedLaunch
import com.yugahashimoto.andcode.feature.room.MusedProcessLauncher
import com.yugahashimoto.andcode.feature.room.discoverMusedGuestPath
import java.io.File

/**
 * Phase 12: launches an owner-installed `mused` inside PRoot for one
 * external:muse turn.
 *
 * The app bundles no mused binary and invents none: discovery looks at the
 * member's configured guest path, or the well-known locations, and reports
 * [MusedLaunch.Unavailable] with guidance when no executable exists. The
 * process runs under the dedicated account profile's isolated HOME
 * (`external-muse/<profile>`), with API keys stripped and no GitHub token,
 * and — unlike official members — with no room-workspace bind and no
 * device-storage binds, so the external agent cannot write the room's files
 * or wander the device behind the single-writer queue. Its stderr is
 * discarded rather than logged: it may carry account material.
 */
class MusedProotLauncher(
    private val runtimeDirectory: File,
    private val installedRuntimeProvider: () -> LocalRuntimeInstaller.InstalledRuntime?,
) : MusedProcessLauncher {
    override fun launch(config: ExternalMemberConfig): MusedLaunch {
        val runtime =
            installedRuntimeProvider()
                ?: return MusedLaunch.Unavailable(
                    "The local PRoot runtime is not installed, so mused cannot start. " +
                        "Install the local runtime first. Nothing was sent.",
                )
        val guestHome = AgentPaths.guestHome(TOOL_ID, config.profileId)
        val guestPath =
            discoverMusedGuestPath(runtime.rootfs, config.endpoint, guestHome)
                ?: return MusedLaunch.Unavailable(
                    if (config.endpoint.isNotBlank()) {
                        "No executable mused at ${config.endpoint} inside PRoot. Install mused on the " +
                            "dedicated Muse account or correct the path on this member. Nothing was sent."
                    } else {
                        ExternalBoundary.unboundGuidance(ExternalPreset.MUSE)
                    },
                )
        // The dedicated account's home must exist before mused starts in it.
        AgentPaths.hostHome(runtime.rootfs, TOOL_ID, config.profileId).mkdirs()
        val prootTmp = File(runtimeDirectory, "proot-tmp").apply { mkdirs() }
        val command =
            buildList {
                add(runtime.commandSuite.proot.absolutePath)
                add("--kill-on-exit")
                add("--link2symlink")
                add("-0")
                add("-r")
                add(runtime.rootfs.absolutePath)
                add("-b")
                add("/dev")
                add("-b")
                add("/proc")
                add("-b")
                add("/sys")
                add("-b")
                add("/system")
                // Deliberately no workspace bind and no device-storage binds:
                // see the class doc. The external agent answers; it does not write.
                add("-w")
                add(guestHome)
                add(guestPath)
                // mused serves ACP only with the explicit subcommand.
                add("acp")
            }
        return try {
            val process =
                ProcessBuilder(command)
                    // Redirect.DISCARD is API 34; minSdk is 26, so discard via /dev/null.
                    .redirectError(ProcessBuilder.Redirect.to(File("/dev/null")))
                    .apply {
                        environment().clear()
                        environment().putAll(
                            localRuntimeEnvironment(
                                runtime.commandSuite.environment(),
                                prootTmp,
                                githubToken = null,
                                toolId = TOOL_ID,
                                accountId = config.profileId,
                            ),
                        )
                        // One config dir per member account, inside its HOME.
                        environment()["MUSED_CONFIG_DIR"] = "$guestHome/.config/mused"
                    }
                    .start()
            MusedLaunch.Started(process, guestHome)
        } catch (error: Exception) {
            MusedLaunch.Unavailable(
                "mused at $guestPath could not start (${error.javaClass.simpleName}). Nothing was sent.",
            )
        }
    }

    private companion object {
        /** Isolated-HOME tool slot for the dedicated Muse account. */
        const val TOOL_ID = "external-muse"
    }
}
