package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/** P0: an awaited disconnect must prove the previous account's process died. */
class ProcessTerminationTest {
    /** A process that ignores destroyForcibly and never exits. */
    private class ImmortalProcess : Process() {
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()

        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun waitFor(): Int = throw IllegalThreadStateException("still running")

        override fun waitFor(
            timeout: Long,
            unit: TimeUnit,
        ): Boolean = false

        override fun exitValue(): Int = throw IllegalThreadStateException("still running")

        override fun destroy() = Unit

        override fun destroyForcibly(): Process = this

        override fun isAlive(): Boolean = true
    }

    /** A process that dies when force-killed. */
    private class MortalProcess : Process() {
        private var alive = true

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()

        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun waitFor(): Int = 0

        override fun waitFor(
            timeout: Long,
            unit: TimeUnit,
        ): Boolean = !alive

        override fun exitValue(): Int = 0

        override fun destroy() {
            alive = false
        }

        override fun destroyForcibly(): Process {
            alive = false
            return this
        }

        override fun isAlive(): Boolean = alive
    }

    @Test
    fun `a process that refuses to die fails explicitly`() {
        val failure = runCatching { ensureProcessDead(ImmortalProcess(), "Codex", timeoutSeconds = 1) }
        assertTrue(failure.isFailure)
        assertTrue(failure.exceptionOrNull()!!.message!!.contains("still alive"))
    }

    @Test
    fun `a process that dies passes, and an already dead one is a no-op`() {
        ensureProcessDead(MortalProcess(), "Codex", timeoutSeconds = 1)
        val dead = MortalProcess().apply { destroy() }
        ensureProcessDead(dead, "Codex", timeoutSeconds = 1)
    }
}
