package com.yugahashimoto.andcode.core.diagnostics

import android.content.Context

/**
 * No-op analytics reporter.
 *
 * Sōd ships no analytics SDK in any flavor, so the `standard` flavor collects no usage
 * analytics at all rather than sending them anywhere else.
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
