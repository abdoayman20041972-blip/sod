package com.yugahashimoto.andcode.core.diagnostics

import android.content.Context

/**
 * No-op analytics reporter for the `github` flavor.
 *
 * Sōd carries no Firebase: the SDKs, the Gradle plugins and google-services.json were removed on
 * 25 Dec 2026, so this flavor collects no usage analytics at all rather than sending them anywhere
 * else. The opt-in toggle in Settings stays, and does nothing.
 */
object AnalyticsReporter {
    fun install(
        context: Context,
        enabled: Boolean = false,
    ) = Unit

    fun setEnabled(enabled: Boolean) = Unit

    fun recordRuntimeSessionCompleted() = Unit

    fun recordRuntimeSessionError() = Unit

    fun recordRuntimeSessionStalled(reason: StallReason) = Unit
}
