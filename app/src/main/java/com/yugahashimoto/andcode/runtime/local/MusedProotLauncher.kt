package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.feature.room.ExternalBoundary
import com.yugahashimoto.andcode.feature.room.ExternalMemberConfig
import com.yugahashimoto.andcode.feature.room.ExternalPreset
import com.yugahashimoto.andcode.feature.room.MUSED_DISCOVERY_PATHS
import com.yugahashimoto.andcode.feature.room.MusedLaunch
import com.yugahashimoto.andcode.feature.room.MusedProcessLauncher
import com.yugahashimoto.andcode.feature.room.bridge.MusedChecksum
import com.yugahashimoto.andcode.feature.room.bridge.MusedPaths
import com.yugahashimoto.andcode.feature.room.bridge.MusedReleasePin
import java.io.File

/**
 * Phase 12: launches mused inside PRoot for one external:muse turn.
 *
 * Trust: only the pinned binary ever runs. Discovery checks the configured
 * guest path (or the well-known locations) and accepts a candidate only
 * when its bytes hash to [MusedReleasePin.BINARY_SHA256] — an executable
 * planted in the shared rootfs by a compromised member is refused, never
 * launched with this member's session. Install the pinned release through
 * the in-app installer instead of placing a binary by hand.
 *
 * Home key: the HOME is derived from the profile id through
 * [MusedPaths.guestHome], the exact derivation the installer and login
 * importer use for the member id, so install, sign-in, and launch always
 * name the same home for the same id (wiring must pass the same id to all
 * three). An id that cannot name a home refuses the launch instead of
 * being rewritten onto some other member's home.
 *
 * Isolation, and its explicit limit: the process runs with no
 * room-workspace bind and no device-storage binds, `/root` and `/home` are
 * masked by empty binds with only this member's home (and the verified
 * binary, when it lives under `/root`) bound back in, and `/tmp` is a
 * private per-member directory. Other members' homes — mused sessions,
 * Telethon session files — are therefore not reachable by path. This is
 * still not a security boundary against a compromised member: everything
 * runs under the app's single Android UID with PRoot fake root, `/proc`
 * stays bound (mused needs it) so `/proc/PID/environ` of sibling processes
 * remains readable, and shared rootfs system locations stay writable (the
 * hash gate is what keeps a planted binary from being trusted). API keys
 * are stripped and no GitHub token is passed. Stderr is discarded rather
 * than logged: it may carry account material.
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
        val guestHome =
            musedGuestHome(config.profileId)
                ?: return MusedLaunch.Unavailable(
                    "This member's id cannot name an isolated mused home, so mused cannot " +
                        "start safely. Recreate the member. Nothing was sent.",
                )
        val guestPath =
            discoverVerifiedMusedGuestPath(runtime.rootfs, config.endpoint, guestHome)
                ?: return MusedLaunch.Unavailable(
                    if (config.endpoint.isNotBlank()) {
                        "No hash-verified mused ${MusedReleasePin.VERSION} at ${config.endpoint} " +
                            "inside PRoot. Install mused from Sōd (a hand-placed or replaced " +
                            "binary is never trusted) or correct the path. Nothing was sent."
                    } else {
                        ExternalBoundary.unboundGuidance(ExternalPreset.MUSE)
                    },
                )
        // The dedicated account's home must exist, owner-only, before mused
        // starts in it; the config dir likewise (it holds the session).
        val hostHome = File(runtime.rootfs, guestHome.removePrefix("/"))
        hostHome.mkdirs()
        chmodOwnerOnly(hostHome)
        val hostConfigDir = File(hostHome, ".config/mused")
        hostConfigDir.mkdirs()
        chmodOwnerOnly(hostConfigDir)
        val segment = guestHome.substringAfterLast('/')
        val maskRoot = prepareMask(runtimeDirectory, segment, guestHome, guestPath)
        val privateTmp = File(runtimeDirectory, "mused-tmp/$segment").apply { mkdirs() }
        chmodOwnerOnly(privateTmp)
        val prootTmp = File(runtimeDirectory, "proot-tmp").apply { mkdirs() }
        val command =
            musedProotCommand(
                prootPath = runtime.commandSuite.proot.absolutePath,
                rootfsPath = runtime.rootfs.absolutePath,
                maskRootPath = maskRoot.absolutePath,
                maskHomePath = File(runtimeDirectory, "mused-mask/$segment/home").absolutePath,
                hostHomePath = hostHome.absolutePath,
                guestHome = guestHome,
                privateTmpPath = privateTmp.absolutePath,
                guestBinaryPath = guestPath,
                hostBinaryPath = File(runtime.rootfs, guestPath.removePrefix("/")).absolutePath,
            )
        return startProcess(command, runtime, prootTmp, config, guestHome, guestPath)
    }

    private fun startProcess(
        command: List<String>,
        runtime: LocalRuntimeInstaller.InstalledRuntime,
        prootTmp: File,
        config: ExternalMemberConfig,
        guestHome: String,
        guestPath: String,
    ): MusedLaunch =
        try {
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
                        // Installer/launcher home-key equality: HOME and the
                        // XDG dirs come from the same derivation the login
                        // importer used, overriding the runtime layer's
                        // sanitized account home.
                        MusedPaths.environment(config.profileId)?.let { environment().putAll(it) }
                        environment()["MUSED_CONFIG_DIR"] = "$guestHome/.config/mused"
                        // Never point git at another (masked) home.
                        environment()["GIT_CONFIG_GLOBAL"] = "$guestHome/.gitconfig"
                    }
                    .start()
            MusedLaunch.Started(process, guestHome)
        } catch (error: Exception) {
            MusedLaunch.Unavailable(
                "mused at $guestPath could not start (${error.javaClass.simpleName}). Nothing was sent.",
            )
        }

    /**
     * Empty mask tree bound over `/root` (and `/home`): placeholder dirs for
     * this member's home path and, when the verified binary lives under
     * `/root` outside the home, a placeholder file at its guest path, so the
     * real home/binary binds have a target inside the mask. Everything else
     * under `/root` — other members' homes and sessions — is hidden.
     */
    private fun prepareMask(
        runtimeDirectory: File,
        segment: String,
        guestHome: String,
        guestBinaryPath: String,
    ): File {
        val maskRoot = File(runtimeDirectory, "mused-mask/$segment/root")
        File(maskRoot, guestHome.removePrefix("/root/")).mkdirs()
        if (guestBinaryPath.startsWith("/root/") && !guestBinaryPath.startsWith("$guestHome/")) {
            val placeholder = File(maskRoot, guestBinaryPath.removePrefix("/root/"))
            placeholder.parentFile?.mkdirs()
            if (!placeholder.exists()) placeholder.createNewFile()
        }
        File(runtimeDirectory, "mused-mask/$segment/home").mkdirs()
        // The mask is rebuilt per launch; keep it owner-only like the home.
        chmodOwnerOnly(File(runtimeDirectory, "mused-mask/$segment"))
        return maskRoot
    }

    private companion object {
        /** Isolated-HOME tool slot for the dedicated Muse account. */
        const val TOOL_ID = "external-muse"
    }
}

/**
 * Guest HOME for a mused member profile id, derived exactly as the
 * installer/login importer derive it from the member id
 * ([MusedPaths.guestHome]); null when the id cannot name a home.
 */
internal fun musedGuestHome(profileId: String): String? = MusedPaths.guestHome(profileId)

/**
 * First discovery candidate whose bytes are the pinned mused binary
 * (exact size + SHA-256), as a guest path; null when none is trusted.
 * A configured path is the only candidate, mirroring the installer rule.
 * [expectedSha256]/[expectedSizeBytes] are parameters so the rule is
 * unit-testable without the real 8.9 MB binary.
 */
internal fun discoverVerifiedMusedGuestPath(
    rootfs: File,
    configuredPath: String,
    guestHome: String,
    expectedSha256: String = MusedReleasePin.BINARY_SHA256,
    expectedSizeBytes: Long = MusedReleasePin.BINARY_SIZE_BYTES,
): String? {
    val candidates =
        if (configuredPath.isNotBlank()) {
            listOf(configuredPath.trim())
        } else {
            (listOf("/usr/local/bin/mused") + MUSED_DISCOVERY_PATHS + "$guestHome/.local/bin/mused")
                .distinct()
        }
    return candidates.firstOrNull { guestPath ->
        if (!MusedPaths.isSafeGuestPath(guestPath)) return@firstOrNull false
        val hostFile = MusedPaths.resolveInsideRootfs(rootfs, guestPath) ?: return@firstOrNull false
        hostFile.isFile &&
            hostFile.canExecute() &&
            hostFile.length() == expectedSizeBytes &&
            MusedChecksum.verify(hostFile.readBytes(), expectedSha256)
    }
}

/**
 * PRoot argv for one mused turn: masked `/root` + `/home`, only this
 * member's home bound back in, private `/tmp`, no workspace or
 * device-storage binds. Bind order matters — masks first, then the home
 * (and the verified binary when it lives under `/root` outside the home)
 * over them. Pure so the isolation shape is unit-tested; whether PRoot on
 * the owner's device honors nested binds in this order still needs the
 * device trial.
 */
internal fun musedProotCommand(
    prootPath: String,
    rootfsPath: String,
    maskRootPath: String,
    maskHomePath: String,
    hostHomePath: String,
    guestHome: String,
    privateTmpPath: String,
    guestBinaryPath: String,
    hostBinaryPath: String,
): List<String> =
    buildList {
        add(prootPath)
        add("--kill-on-exit")
        add("--link2symlink")
        add("-0")
        add("-r")
        add(rootfsPath)
        add("-b")
        add("/dev")
        add("-b")
        add("/proc")
        add("-b")
        add("/sys")
        add("-b")
        add("/system")
        // Mask every member home/session under /root and /home; only this
        // member's home is bound back below. Deliberately no workspace bind
        // and no device-storage binds: the external agent answers; it does
        // not write the room's files or wander the device.
        add("-b")
        add("$maskRootPath:/root")
        add("-b")
        add("$maskHomePath:/home")
        add("-b")
        add("$hostHomePath:$guestHome")
        if (guestBinaryPath.startsWith("/root/") && !guestBinaryPath.startsWith("$guestHome/")) {
            add("-b")
            add("$hostBinaryPath:$guestBinaryPath")
        }
        add("-b")
        add("$privateTmpPath:/tmp")
        add("-w")
        add(guestHome)
        add(guestBinaryPath)
        // mused serves ACP only with the explicit subcommand.
        add("acp")
    }

/** Owner-only directory permissions (700); clear-then-set, see installer. */
internal fun chmodOwnerOnly(dir: File) {
    dir.setReadable(false, false)
    dir.setWritable(false, false)
    dir.setExecutable(false, false)
    dir.setReadable(true, true)
    dir.setWritable(true, true)
    dir.setExecutable(true, true)
}
