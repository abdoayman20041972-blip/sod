package com.yugahashimoto.andcode.runtime.local

import java.util.concurrent.TimeUnit

/**
 * P0 account switching: a disconnect that only *signals* the previous
 * account's process is not a disconnect. `destroyForcibly()` without
 * `waitFor`, a swallowed destroy exception, or an ignored wait timeout all
 * let the next connect reuse (or race) a process still running under the
 * previous account's HOME, spending that account's sign-in and quota.
 *
 * [ensureProcessDead] is the strict form every tool's awaited disconnect
 * uses: force-kill, wait, then verify `!isAlive` — and throw explicitly
 * when the process refuses to die, so the caller rejects the turn instead
 * of substituting the previous account silently.
 */
internal fun ensureProcessDead(
    process: Process,
    label: String,
    timeoutSeconds: Long = 5,
) {
    if (!process.isAlive) return
    process.destroyForcibly()
    val exited =
        try {
            process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Interrupted while stopping the previous $label process", error)
        }
    check(exited && !process.isAlive) {
        "the previous $label process is still alive after destroyForcibly; " +
            "refusing to run under a substituted account"
    }
}
