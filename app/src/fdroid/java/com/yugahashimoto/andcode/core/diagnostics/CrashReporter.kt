package com.yugahashimoto.andcode.core.diagnostics

/**
 * No-op crash reporter.
 *
 * Sōd ships no crash-reporting SDK in any flavor (which also keeps the F-Droid build free
 * of proprietary Google Play services), so this flavor reports crashes nowhere; they are
 * only visible through the device's own logs.
 */
object CrashReporter {
    fun install() = Unit

    fun setEnabled(enabled: Boolean) = Unit

    fun log(message: String) = Unit

    fun recordException(
        error: Throwable,
        message: String? = null,
        customKeys: Map<String, String> = emptyMap(),
    ) = Unit

    fun recordRuntimeSessionError(
        runtimeId: String,
        errorType: String?,
    ) = Unit
}
