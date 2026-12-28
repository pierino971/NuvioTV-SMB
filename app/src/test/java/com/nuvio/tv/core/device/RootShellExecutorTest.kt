package com.nuvio.tv.core.device

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootShellExecutorTest {

    private class FakeLegacyProcess(private val finishAfterMs: Long?) : Process() {
        private val startNanos = System.nanoTime()
        var destroyed = false
        var destroyedForcibly = false

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun waitFor(): Int = 0

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            throw NoSuchMethodError("API 26+ waitFor(long, TimeUnit) must not be called on API 24-25")
        }

        override fun exitValue(): Int {
            val target = finishAfterMs ?: throw IllegalThreadStateException("still running")
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
            if (elapsedMs < target) throw IllegalThreadStateException("still running")
            return 0
        }

        override fun destroy() {
            destroyed = true
        }

        override fun destroyForcibly(): Process {
            destroyedForcibly = true
            throw NoSuchMethodError("API 26+ destroyForcibly() must not be called on API 24-25")
        }
    }

    @Test
    fun `api 24-25 polling waits for exit and destroys without calling api 26 methods`() {
        val finishing = FakeLegacyProcess(finishAfterMs = 40L)
        assertTrue(RootShellExecutor.awaitProcess(finishing, timeoutMs = 500L, apiLevel = 25))
        assertFalse(finishing.destroyed)

        val hanging = FakeLegacyProcess(finishAfterMs = null)
        assertFalse(RootShellExecutor.awaitProcess(hanging, timeoutMs = 80L, apiLevel = 25))
        RootShellExecutor.destroyProcess(hanging, apiLevel = 25)
        assertTrue(hanging.destroyed)
        assertFalse(hanging.destroyedForcibly)
    }
}
