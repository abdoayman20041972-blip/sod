package com.yugahashimoto.andcode.core.diagnostics

/**
 * No-op stand-in for the `github` flavor's Firebase Crashlytics reporter.
 *
 * Sōd's `standard` flavor excludes Firebase entirely, so it reports crashes nowhere;
 * they are only visible through the device's own logs.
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
