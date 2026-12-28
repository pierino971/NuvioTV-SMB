package com.nuvio.tv.core.device

import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

data class RootCommandResult(
    val exitCode: Int,
    val output: String,
    val timedOut: Boolean = false
) {
    val succeeded: Boolean get() = !timedOut && exitCode == 0
}

/**
 * API-24-safe root shell helper.
 *
 * `Process.waitFor(long, TimeUnit)` and `Process.destroyForcibly()` are API 26+ and throw
 * `NoSuchMethodError` on API 24-25 devices (e.g. BB2 PRO). This helper gates them behind
 * `Build.VERSION_CODES.O` and falls back to polling `exitValue()` + `destroy()`.
 */
object RootShellExecutor {
    private const val POLL_INTERVAL_MS = 25L
    private const val MAX_OUTPUT_BYTES = 64 * 1024
    private const val READER_JOIN_TIMEOUT_MS = 250L
    internal const val NEGATIVE_CACHE_TTL_MS = 15_000L
    private const val ROOT_CHECK_TIMEOUT_MS = 1_500L
    private val UID_ZERO_REGEX = Regex("""\buid=0\b""")

    internal val SU_CANDIDATE_PATHS = listOf(
        "/system/xbin/su",
        "/system/bin/su",
        "/sbin/su",
        "/su/bin/su",
        "/vendor/bin/su",
        "/debug_ramdisk/su",
        "/sbin/.magisk/bin/su",
        "/data/local/bin/su"
    )

    private val rootVerifyLock = Any()

    @Volatile
    private var verifiedRootCached: Boolean? = null

    @Volatile
    private var verifiedRootTimestampMs: Long = 0L

    fun resolveSuCommand(pathEnv: String? = System.getenv("PATH")): String? =
        resolveSuCommandWithCandidates(pathEnv = pathEnv, candidatePaths = SU_CANDIDATE_PATHS)

    internal fun resolveSuCommandWithCandidates(
        pathEnv: String?,
        candidatePaths: List<String>
    ): String? {
        for (path in candidatePaths) {
            val file = File(path)
            if (file.exists() && !file.isDirectory && file.canExecute()) {
                return file.absolutePath
            }
        }
        val dirs = pathEnv?.split(File.pathSeparator).orEmpty()
        for (dir in dirs) {
            val trimmedDir = dir.trim()
            if (trimmedDir.isEmpty()) continue
            val file = File(trimmedDir, "su")
            if (file.exists() && !file.isDirectory && file.canExecute()) {
                return file.absolutePath
            }
        }
        return null
    }

    fun findSuBinary(): File? = resolveSuCommand()?.let(::File)

    fun isSuAvailable(): Boolean = resolveSuCommand() != null

    fun hasVerifiedRoot(
        forceRefresh: Boolean = false,
        nowMsProvider: () -> Long = System::currentTimeMillis
    ): Boolean = hasVerifiedRootInternal(
        forceRefresh = forceRefresh,
        nowMsProvider = nowMsProvider,
        suResolver = { resolveSuCommand() },
        commandRunner = { cmd, timeoutMs -> exec(cmd, timeoutMs) }
    )

    internal fun hasVerifiedRootInternal(
        forceRefresh: Boolean = false,
        nowMsProvider: () -> Long = System::currentTimeMillis,
        suResolver: () -> String?,
        commandRunner: (String, Long) -> RootCommandResult
    ): Boolean {
        if (suResolver() == null) {
            return false
        }
        synchronized(rootVerifyLock) {
            if (!forceRefresh) {
                val cached = verifiedRootCached
                if (cached == true) return true
                if (cached == false && (nowMsProvider() - verifiedRootTimestampMs) < NEGATIVE_CACHE_TTL_MS) {
                    return false
                }
            }
            val idU = commandRunner("id -u", ROOT_CHECK_TIMEOUT_MS)
            var isRoot = idU.succeeded && idU.output.trim() == "0"
            if (!isRoot) {
                val fallback = commandRunner("id", ROOT_CHECK_TIMEOUT_MS)
                if (fallback.succeeded && UID_ZERO_REGEX.containsMatchIn(fallback.output)) {
                    isRoot = true
                }
            }
            verifiedRootCached = isRoot
            verifiedRootTimestampMs = nowMsProvider()
            return isRoot
        }
    }

    internal fun recordVerifiedRoot(
        verified: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ) {
        synchronized(rootVerifyLock) {
            verifiedRootCached = verified
            verifiedRootTimestampMs = nowMs
        }
    }

    internal fun resetVerifiedRootCacheForTest() {
        synchronized(rootVerifyLock) {
            verifiedRootCached = null
            verifiedRootTimestampMs = 0L
        }
    }

    fun exec(command: String, timeoutMs: Long = 2_000L): RootCommandResult {
        val suPath = resolveSuCommand() ?: return RootCommandResult(exitCode = -1, output = "", timedOut = false)
        var proc: Process? = null
        var reader: Thread? = null
        val outputBytes = ByteArrayOutputStream()
        return try {
            val started = ProcessBuilder(suPath, "-c", command)
                .redirectErrorStream(true)
                .start()
            proc = started
            reader = Thread({
                try {
                    started.inputStream.use { input ->
                        val buffer = ByteArray(4096)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            synchronized(outputBytes) {
                                val remaining = MAX_OUTPUT_BYTES - outputBytes.size()
                                if (remaining > 0) {
                                    outputBytes.write(buffer, 0, minOf(read, remaining))
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Process destroyed or stream closed while draining.
                }
            }, "nuvio-su-drain").apply {
                isDaemon = true
                start()
            }

            val finished = awaitProcess(started, timeoutMs.coerceAtLeast(1L))
            if (!finished) {
                destroyProcess(started)
                reader.join(READER_JOIN_TIMEOUT_MS)
                val partial = synchronized(outputBytes) {
                    outputBytes.toString(StandardCharsets.UTF_8.name()).trim()
                }
                RootCommandResult(exitCode = -1, output = partial, timedOut = true)
            } else {
                reader.join(READER_JOIN_TIMEOUT_MS)
                val out = synchronized(outputBytes) {
                    outputBytes.toString(StandardCharsets.UTF_8.name()).trim()
                }
                RootCommandResult(exitCode = started.exitValue(), output = out, timedOut = false)
            }
        } catch (_: Exception) {
            proc?.let { destroyProcess(it) }
            RootCommandResult(exitCode = -1, output = "", timedOut = false)
        } finally {
            proc?.let { p ->
                runCatching { p.outputStream.close() }
                runCatching { p.errorStream.close() }
                runCatching { p.inputStream.close() }
            }
            if (reader != null && reader.isAlive) {
                runCatching { reader.join(READER_JOIN_TIMEOUT_MS) }
            }
        }
    }

    internal fun awaitProcess(
        proc: Process,
        timeoutMs: Long,
        apiLevel: Int = Build.VERSION.SDK_INT
    ): Boolean {
        if (apiLevel >= Build.VERSION_CODES.O) {
            return proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        }
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1L))
        while (true) {
            try {
                proc.exitValue()
                return true
            } catch (_: IllegalThreadStateException) {
                val remainingNanos = deadlineNanos - System.nanoTime()
                if (remainingNanos <= 0L) return false
                val sleepMs = minOf(POLL_INTERVAL_MS, TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L))
                try {
                    Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
    }

    internal fun destroyProcess(
        proc: Process,
        apiLevel: Int = Build.VERSION.SDK_INT
    ) {
        if (apiLevel >= Build.VERSION_CODES.O) {
            try {
                proc.destroyForcibly()
            } catch (_: Exception) {
            }
        } else {
            try {
                proc.destroy()
            } catch (_: Exception) {
            }
        }
    }
}
