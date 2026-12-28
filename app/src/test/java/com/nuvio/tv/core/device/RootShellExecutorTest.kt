package com.nuvio.tv.core.device

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RootShellExecutorTest {

    @Before
    fun setUp() {
        RootShellExecutor.resetVerifiedRootCacheForTest()
    }

    @After
    fun tearDown() {
        RootShellExecutor.resetVerifiedRootCacheForTest()
    }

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

    @Test
    fun `candidate paths include magisk, vendor, debug_ramdisk, and local bin`() {
        val expected = listOf(
            "/system/xbin/su",
            "/system/bin/su",
            "/sbin/su",
            "/su/bin/su",
            "/vendor/bin/su",
            "/debug_ramdisk/su",
            "/sbin/.magisk/bin/su",
            "/data/local/bin/su"
        )
        assertEquals(expected, RootShellExecutor.SU_CANDIDATE_PATHS)
    }

    @Test
    fun `resolveSuCommand scans PATH directories in order and skips non-executable or directory entries`() {
        val tempRoot = Files.createTempDirectory("nuvio-su-test").toFile()
        try {
            val dirWithSubdir = File(tempRoot, "dir1").apply { mkdirs() }
            File(dirWithSubdir, "su").mkdirs() // directory named su must be skipped

            val dirNonExec = File(tempRoot, "dir2").apply { mkdirs() }
            File(dirNonExec, "su").apply {
                writeText("#!/bin/sh\n")
                setExecutable(false)
            }

            val dirExec1 = File(tempRoot, "dir3").apply { mkdirs() }
            val suExec1 = File(dirExec1, "su").apply {
                writeText("#!/bin/sh\n")
                setExecutable(true)
            }

            val dirExec2 = File(tempRoot, "dir4").apply { mkdirs() }
            val suExec2 = File(dirExec2, "su").apply {
                writeText("#!/bin/sh\n")
                setExecutable(true)
            }

            val pathEnv = listOf(
                dirWithSubdir.absolutePath,
                dirNonExec.absolutePath,
                dirExec1.absolutePath,
                dirExec2.absolutePath
            ).joinToString(File.pathSeparator)

            val resolved = RootShellExecutor.resolveSuCommandWithCandidates(
                pathEnv = pathEnv,
                candidatePaths = emptyList()
            )
            assertEquals(suExec1.absolutePath, resolved)

            val candidateWins = RootShellExecutor.resolveSuCommandWithCandidates(
                pathEnv = dirExec1.absolutePath,
                candidatePaths = listOf(suExec2.absolutePath)
            )
            assertEquals(suExec2.absolutePath, candidateWins)

            val noneFound = RootShellExecutor.resolveSuCommandWithCandidates(
                pathEnv = listOf(dirWithSubdir.absolutePath, dirNonExec.absolutePath).joinToString(File.pathSeparator),
                candidatePaths = listOf(File(tempRoot, "missing/su").absolutePath)
            )
            assertNull(noneFound)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `hasVerifiedRoot returns false without spawning shell when no su exists`() {
        var invocations = 0
        val verified = RootShellExecutor.hasVerifiedRootInternal(
            forceRefresh = false,
            nowMsProvider = { 1_000L },
            suResolver = { null },
            commandRunner = { _, _ ->
                invocations++
                RootCommandResult(exitCode = 0, output = "0")
            }
        )
        assertFalse(verified)
        assertEquals(0, invocations)
    }

    @Test
    fun `hasVerifiedRoot caches positive result and respects negative cache TTL`() {
        var nowMs = 10_000L
        var invocations = 0
        var grantRoot = false

        val runner: (String, Long) -> RootCommandResult = { cmd, _ ->
            invocations++
            if (grantRoot) {
                if (cmd == "id -u") RootCommandResult(0, "0") else RootCommandResult(0, "uid=0(root)")
            } else {
                if (cmd == "id -u") RootCommandResult(1, "Permission denied") else RootCommandResult(1, "uid=10123")
            }
        }

        // Initial denial runs id -u + id fallback = 2 invocations.
        assertFalse(
            RootShellExecutor.hasVerifiedRootInternal(
                forceRefresh = false,
                nowMsProvider = { nowMs },
                suResolver = { "/sbin/su" },
                commandRunner = runner
            )
        )
        assertEquals(2, invocations)

        // Within negative TTL (15_000ms), cached false is returned without spawning shell.
        nowMs += 10_000L
        grantRoot = true
        assertFalse(
            RootShellExecutor.hasVerifiedRootInternal(
                forceRefresh = false,
                nowMsProvider = { nowMs },
                suResolver = { "/sbin/su" },
                commandRunner = runner
            )
        )
        assertEquals(2, invocations)

        // Once TTL expires, re-probes and caches true.
        nowMs += 5_000L
        assertTrue(
            RootShellExecutor.hasVerifiedRootInternal(
                forceRefresh = false,
                nowMsProvider = { nowMs },
                suResolver = { "/sbin/su" },
                commandRunner = runner
            )
        )
        assertEquals(3, invocations)

        // Positive cache holds until forceRefresh = true.
        grantRoot = false
        assertTrue(
            RootShellExecutor.hasVerifiedRootInternal(
                forceRefresh = false,
                nowMsProvider = { nowMs + 60_000L },
                suResolver = { "/sbin/su" },
                commandRunner = runner
            )
        )
        assertEquals(3, invocations)

        assertFalse(
            RootShellExecutor.hasVerifiedRootInternal(
                forceRefresh = true,
                nowMsProvider = { nowMs + 60_000L },
                suResolver = { "/sbin/su" },
                commandRunner = runner
            )
        )
        assertEquals(5, invocations)
    }

    @Test
    fun `hasVerifiedRoot falls back to id uid=0 check when id -u fails`() {
        val commands = mutableListOf<String>()
        val verified = RootShellExecutor.hasVerifiedRootInternal(
            forceRefresh = true,
            nowMsProvider = { 1_000L },
            suResolver = { "/system/xbin/su" },
            commandRunner = { cmd, _ ->
                commands += cmd
                when (cmd) {
                    "id -u" -> RootCommandResult(exitCode = 127, output = "id: -u: unknown option")
                    "id" -> RootCommandResult(exitCode = 0, output = "uid=0(root) gid=0(root) context=u:r:su:s0")
                    else -> RootCommandResult(exitCode = 1, output = "")
                }
            }
        )
        assertTrue(verified)
        assertEquals(listOf("id -u", "id"), commands)
    }
}
