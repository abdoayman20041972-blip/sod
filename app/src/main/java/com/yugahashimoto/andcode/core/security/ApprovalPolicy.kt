package com.yugahashimoto.andcode.core.security

import com.yugahashimoto.andcode.core.api.PermissionRequest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * Central strict-approval policy (Sōd phase 4).
 *
 * Every agent runtime surfaces tool approvals as a [PermissionRequest]; before this policy the
 * app-wide "auto accept" switch approved *everything* once, and an "Always allow" answer could
 * permanently whitelist a pattern. This policy classifies each request so that dangerous actions
 * always need an explicit human tap, whatever the auto-accept switch or a remembered pattern
 * says:
 *
 * - broad deletion (`rm -rf`, `find -delete`, disk wipes),
 * - force push and edits to `.github/workflows/`,
 * - downloading code from the network and executing it (`curl … | sh`, `wget`, `nc`, …),
 * - reading or sending credential/token files,
 * - device control (Accessibility / notification / APK install surfaces),
 * - changing the app's own security settings.
 *
 * Classification is deliberately conservative: shell text is matched by pattern, so a disguised
 * command can still slip past a regex. The policy is a gate on the approval channel, not a
 * sandbox — an agent whose shell command was approved once can do anything that command does.
 * Unknown shell/network/sensitive requests are treated as higher risk, never lower.
 */
object ApprovalPolicy {
    enum class RiskClass {
        /** Ordinary request (read/edit inside the workspace, questions, …). */
        STANDARD,

        /** Shell execution that matched no dangerous pattern. */
        SHELL,

        /** Network access or download. */
        NETWORK,

        /** Credential/token files or app security settings. */
        SENSITIVE,

        /** Device control surfaces. */
        DEVICE_CONTROL,

        /** Matches an explicitly dangerous pattern; never auto-approved, never remembered. */
        DANGEROUS,
    }

    /**
     * Guest paths of read-only scoped folders (phase 7), installed by the application.
     * PRoot has no read-only bind, so this approval-layer guard is the enforcement: a
     * write-shaped request touching one of these paths is dangerous — never auto-approved,
     * never remembered. It is not a kernel guarantee; a shell command approved for another
     * reason could still write, which the folder UI states plainly.
     */
    @Volatile
    var readOnlyGuestPathsProvider: () -> List<String> = { emptyList() }

    fun classify(request: PermissionRequest): RiskClass {
        val permission = request.permission.lowercase()
        val text = searchableText(request)
        val lower = text.lowercase()

        return when {
            writesToReadOnlyMount(permission, lower) -> RiskClass.DANGEROUS
            DANGEROUS_PATTERNS.any { it.containsMatchIn(lower) } -> RiskClass.DANGEROUS
            permission.contains("android") && DEVICE_WORDS.any { permission.contains(it) } ->
                RiskClass.DEVICE_CONTROL
            DEVICE_WORDS.any { lower.contains(it) } && permission.contains("control") ->
                RiskClass.DEVICE_CONTROL
            SENSITIVE_PATHS.any { lower.contains(it) } -> RiskClass.SENSITIVE
            NETWORK_PATTERNS.any { it.containsMatchIn(lower) } -> RiskClass.NETWORK
            permission in SHELL_PERMISSIONS || lower.startsWith("bash:") || lower.startsWith("shell:") ->
                RiskClass.SHELL
            else -> RiskClass.STANDARD
        }
    }

    fun isDangerous(request: PermissionRequest): Boolean = classify(request) == RiskClass.DANGEROUS

    /**
     * Whether the app-wide / per-schedule auto-accept switch may approve this request without a
     * human tap. Dangerous actions are excluded even when the user enabled auto-accept: that
     * switch is a convenience for routine work, not a standing grant for destructive or
     * credential-touching actions.
     */
    fun mayAutoAccept(
        request: PermissionRequest,
        autoAcceptEnabled: Boolean,
    ): Boolean = autoAcceptEnabled && classify(request) != RiskClass.DANGEROUS

    /**
     * Whether an "Always allow" answer may be offered/kept for this request. Shell, network,
     * sensitive, device-control and dangerous requests are approved once at a time only, so one
     * tap can never whitelist a class of risky actions for the future.
     */
    fun mayAlwaysAllow(request: PermissionRequest): Boolean = request.canAlwaysAllow && classify(request) == RiskClass.STANDARD

    /** The full action text shown to the user, with credential shapes scrubbed. */
    fun displayText(raw: String): String = SecretRedaction.redact(raw)

    private fun writesToReadOnlyMount(
        permission: String,
        lower: String,
    ): Boolean {
        val mounts = runCatching { readOnlyGuestPathsProvider() }.getOrDefault(emptyList())
        val touchesMount = mounts.any { lower.contains(it.lowercase()) }
        val isShell =
            permission in SHELL_PERMISSIONS || lower.startsWith("bash:") || lower.startsWith("shell:")
        // Shell: read-only inspection stays ordinary; anything else touching the mount is a
        // potential write (redirection, mv/cp/rm, editors, git mutations, unknown verbs).
        val command = lower.removePrefix(permission).trim().removePrefix(":").trim()
        val readOnlyCommand = READ_ONLY_COMMANDS.any { command == it || command.startsWith("$it ") }
        return when {
            !touchesMount -> false
            WRITE_PERMISSIONS.any { permission.contains(it) } -> true
            !isShell -> false
            readOnlyCommand -> WRITE_SHELL_MARKERS.any { it.containsMatchIn(command) }
            else -> true
        }
    }

    private val WRITE_PERMISSIONS =
        listOf("edit", "write", "delete", "remove", "move", "rename", "create", "patch", "apply")

    private val READ_ONLY_COMMANDS =
        listOf(
            "ls",
            "cat",
            "head",
            "tail",
            "grep",
            "rg",
            "find",
            "stat",
            "file",
            "wc",
            "du",
            "pwd",
            "echo",
            "printf",
            "test",
            "diff",
            "md5sum",
            "sha256sum",
            "git status",
            "git log",
            "git diff",
            "git show",
        )

    private val WRITE_SHELL_MARKERS =
        listOf(
            Regex(""">>?\s*/mnt/"""),
            Regex("""\b(tee|rm|mv|cp|touch|mkdir|rmdir|chmod|chown|ln|truncate|dd)\b"""),
            Regex("""\bsed\s+-i\b"""),
            Regex("""-delete\b|-exec\b"""),
        )

    private fun searchableText(request: PermissionRequest): String =
        buildString {
            append(request.permission)
            request.patterns.forEach { append('\n').append(it) }
            request.metadata.values.forEach { append('\n').append(it.flatten()) }
        }

    private fun JsonElement.flatten(): String =
        when (this) {
            is JsonPrimitive -> content
            else -> toString()
        }

    private val SHELL_PERMISSIONS = setOf("bash", "shell", "exec", "command", "terminal")

    private val DEVICE_WORDS =
        listOf(
            "accessibility",
            "notification_listener",
            "notification listener",
            "device_control",
            "device control",
            "apk_install",
            "install_apk",
            "screen_control",
            "screen control",
        )

    private val SENSITIVE_PATHS =
        listOf(
            ".git-credentials",
            ".credentials.json",
            "auth.json",
            "antigravity-oauth-token",
            "/.claude/",
            "/.codex/",
            "/.gemini/",
            // Phase 8 isolated agent homes: touching any account home is sensitive.
            "/root/agents/",
            "gh_token",
            "github_token",
            "opencode_github_token",
            "autoacceptpermissions",
            "auto_accept_permissions",
        )

    private val NETWORK_PATTERNS =
        listOf(
            Regex("""\b(curl|wget|nc|ncat|netcat|socat|scp|sftp|ftp|telnet)\b"""),
            Regex("""https?://"""),
        )

    private val DANGEROUS_PATTERNS =
        listOf(
            // Broad / recursive deletion and disk destruction.
            Regex("""\brm\s+(-[a-z]*r[a-z]*f|-[a-z]*f[a-z]*r|--recursive)\b"""),
            Regex("""\bfind\b[^|;&]*\s-delete\b"""),
            Regex("""\b(dd\s+if=|mkfs|wipefs|shred\s|truncate\s+-s\s*0\s+/)"""),
            Regex("""\bchmod\s+(-r\s+)?0?777\s+/"""),
            // Force push / history rewrite / workflow edits.
            Regex("""\bgit\s+push\b[^|;&]*(--force\b|--force-with-lease\b|\s-f\b)"""),
            Regex("""\.github/workflows/"""),
            Regex("""\bgit\s+(reset\s+--hard|clean\s+-[a-z]*f)"""),
            // Download-and-execute and remote shells.
            Regex("""\b(curl|wget)\b[^|]*\|\s*(sudo\s+)?(ba)?sh\b"""),
            Regex("""\b(nc|ncat|netcat)\b[^|;&]*\s-e\b"""),
            Regex("""\b(bash|sh)\s+-c\s+.*\$\(\s*(curl|wget)\b"""),
            Regex("""\beval\s+.*\$\(\s*(curl|wget)\b"""),
            // Reading or exfiltrating credentials.
            Regex(
                """\b(cat|cp|mv|tar|zip|curl|wget|nc|scp|base64|xxd|openssl)\b[^|;&]*""" +
                    """(\.git-credentials|\.credentials\.json|auth\.json|antigravity-oauth-token|""" +
                    """/\.claude/|/\.codex/|/\.gemini/|/root/agents/)""",
            ),
            Regex("""\b(echo|printf|printenv|env)\b[^|;&]*\$\{?(gh_token|github_token|opencode_github_token)\b"""),
            Regex("""\$\{?(gh_token|github_token|opencode_github_token)\}?[^|;&]*\|\s*(curl|wget|nc|ncat)\b"""),
            // Device / system level.
            Regex(
                """\b(adb\s+(install|uninstall|shell)|pm\s+install|settings\s+put\s+(secure|global)|""" +
                    """svc\s+(wifi|data)|reboot|shutdown|poweroff)\b""",
            ),
            Regex("""\bkill(all)?\s+-9\b"""),
        )
}
