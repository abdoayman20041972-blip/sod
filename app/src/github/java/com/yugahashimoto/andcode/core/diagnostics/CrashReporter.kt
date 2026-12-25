package com.yugahashimoto.andcode.core.diagnostics

/**
 * No-op crash reporter for the `github` flavor.
 *
 * Sōd carries no Firebase: the SDKs, the Gradle plugins and google-services.json were removed on
 * 25 Dec 2026, so this flavor reports crashes nowhere; they are only visible through the device's
 * own logs.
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
