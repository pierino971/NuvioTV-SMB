package com.nuvio.tv.core.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import com.nuvio.tv.data.backup.BackupFilePlatform
import com.nuvio.tv.data.backup.BackupFileResult
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object AppDiagnosticsPlatform {
    private val lock = Any()
    private var appContext: Context? = null
    private var rootDir: File? = null
    private var installedHandler: ManagedUncaughtHandler? = null

    private class ManagedUncaughtHandler(
        val previous: Thread.UncaughtExceptionHandler?,
        private val onUncaught: (threadName: String, throwable: Throwable) -> Unit
    ) : Thread.UncaughtExceptionHandler {
        @Volatile
        var active: Boolean = true

        override fun uncaughtException(thread: Thread, throwable: Throwable) {
            if (active) {
                try {
                    onUncaught(thread.name, throwable)
                } catch (_: Throwable) {
                    // Never mask original crash
                }
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun initialize(context: Context) {
        synchronized(lock) {
            val appCtx = context.applicationContext
            appContext = appCtx
            rootDir = File(appCtx.filesDir, "diagnostics")
        }
    }

    internal fun initializeForDirectory(directory: File?) {
        synchronized(lock) {
            rootDir = directory
        }
    }

    private fun diagFile(name: String): File? {
        val dir = synchronized(lock) { rootDir } ?: return null
        return File(dir, name)
    }

    private fun writeFileAtomicallySynced(file: File, content: String): Boolean {
        val bytes = try {
            content.toByteArray(Charsets.UTF_8)
        } catch (_: Throwable) {
            return false
        }
        return try {
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, "${file.name}.tmp")
            try {
                FileOutputStream(temp).use { fos ->
                    fos.write(bytes)
                    fos.flush()
                    try {
                        fos.fd.sync()
                    } catch (_: Throwable) {
                        // Best-effort fsync
                    }
                }
                if (temp.renameTo(file)) {
                    return true
                }
                // Fallback for filesystems where rename over existing file fails.
                if (file.exists()) {
                    try {
                        file.delete()
                    } catch (_: Throwable) {
                        // Ignore delete failure and try direct write below
                    }
                }
                if (temp.renameTo(file)) {
                    return true
                }
                FileOutputStream(file).use { fos ->
                    fos.write(bytes)
                    fos.flush()
                    try {
                        fos.fd.sync()
                    } catch (_: Throwable) {
                        // Best-effort fsync
                    }
                }
                try {
                    temp.delete()
                } catch (_: Throwable) {
                    // Ignore cleanup failure
                }
                true
            } catch (_: Throwable) {
                try {
                    temp.delete()
                } catch (_: Throwable) {
                    // Ignore cleanup failure
                }
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun readLastCrash(): String? = synchronized(lock) {
        val file = diagFile("last_crash.txt") ?: return@synchronized null
        if (!file.isFile) return@synchronized null
        runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    fun writeLastCrash(content: String?): Boolean {
        synchronized(lock) {
            val file = diagFile("last_crash.txt") ?: return false
            if (content == null) {
                runCatching { file.delete() }
                runCatching { File(file.parentFile, "${file.name}.tmp").delete() }
                return true
            }
            return writeFileAtomicallySynced(file, content)
        }
    }

    fun readSessionState(): String? = synchronized(lock) {
        val file = diagFile("session_state.txt") ?: return@synchronized null
        if (!file.isFile) return@synchronized null
        runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    fun writeSessionState(content: String?): Boolean {
        synchronized(lock) {
            val file = diagFile("session_state.txt") ?: return false
            if (content == null) {
                runCatching { file.delete() }
                runCatching { File(file.parentFile, "${file.name}.tmp").delete() }
                return true
            }
            return writeFileAtomicallySynced(file, content)
        }
    }

    fun readCrashAcknowledgedMarker(): String? = synchronized(lock) {
        val file = diagFile("crash_ack.txt") ?: return@synchronized null
        if (!file.isFile) return@synchronized null
        runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    fun writeCrashAcknowledgedMarker(marker: String?) {
        synchronized(lock) {
            val file = diagFile("crash_ack.txt") ?: return
            if (marker == null) {
                runCatching { file.delete() }
                runCatching { File(file.parentFile, "${file.name}.tmp").delete() }
                return
            }
            writeFileAtomicallySynced(file, marker)
        }
    }

    fun readErrorLog(): String? = synchronized(lock) {
        val file = diagFile("error_log.txt") ?: return@synchronized null
        if (!file.isFile) return@synchronized null
        runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    fun appendErrorLog(entryText: String, maxBytes: Int) {
        synchronized(lock) {
            val file = diagFile("error_log.txt") ?: return
            runCatching {
                file.parentFile?.mkdirs()
                val fileLen = if (file.isFile) file.length() else 0L
                val existing = when {
                    !file.isFile -> ""
                    fileLen > maxBytes * 4L -> ""
                    fileLen > maxBytes -> {
                        val bytes = file.readBytes()
                        val keep = maxBytes / 2
                        val start = (bytes.size - keep).coerceAtLeast(0)
                        bytes.copyOfRange(start, bytes.size).decodeToString()
                    }
                    else -> file.readText(Charsets.UTF_8)
                }
                val combined = existing + entryText
                val trimmed = if (combined.length > maxBytes) {
                    combined.takeLast(maxBytes)
                } else {
                    combined
                }
                file.writeText(trimmed, Charsets.UTF_8)
            }
        }
    }

    fun clearErrorLog() {
        synchronized(lock) {
            diagFile("error_log.txt")?.let { runCatching { it.delete() } }
        }
    }

    fun memorySummary(): String {
        val runtime = Runtime.getRuntime()
        val usedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024L * 1024L)
        val maxMb = runtime.maxMemory() / (1024L * 1024L)
        val sysInfo = runCatching {
            val ctx = synchronized(lock) { appContext } ?: return@runCatching ""
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return@runCatching ""
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            val availMb = mi.availMem / (1024L * 1024L)
            val totalMb = mi.totalMem / (1024L * 1024L)
            val low = if (mi.lowMemory) " LOW" else ""
            ", sys $availMb/${totalMb}MB avail$low"
        }.getOrDefault("")
        return "heap $usedMb/${maxMb}MB$sysInfo"
    }

    fun platformSummary(): String =
        "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}"

    fun historicalExitSummary(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            val ctx = synchronized(lock) { appContext } ?: return@runCatching null
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return@runCatching null
            val exit = am.getHistoricalProcessExitReasons(null, 0, 1).firstOrNull() ?: return@runCatching null
            val reasonName = when (exit.reason) {
                ApplicationExitInfo.REASON_CRASH -> "CRASH"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
                ApplicationExitInfo.REASON_ANR -> "ANR"
                ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
                ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
                ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
                ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
                else -> "REASON_${exit.reason}"
            }
            val desc = exit.description?.trim()?.take(180).orEmpty()
            if (desc.isNotEmpty()) {
                "$reasonName (status=${exit.status}, $desc)"
            } else {
                "$reasonName (status=${exit.status})"
            }
        }.getOrNull()
    }

    fun installUncaughtHandler(onUncaught: (threadName: String, throwable: Throwable) -> Unit) {
        synchronized(lock) {
            val current = Thread.getDefaultUncaughtExceptionHandler()
            val existing = installedHandler
            if (existing != null && current === existing && existing.active) return
            existing?.active = false
            val next = ManagedUncaughtHandler(previous = current, onUncaught = onUncaught)
            installedHandler = next
            Thread.setDefaultUncaughtExceptionHandler(next)
        }
    }

    internal fun resetUncaughtHandlerForTest() {
        synchronized(lock) {
            val existing = installedHandler
            existing?.active = false
            if (existing != null && Thread.getDefaultUncaughtExceptionHandler() === existing) {
                Thread.setDefaultUncaughtExceptionHandler(existing.previous)
            }
            installedHandler = null
        }
    }

    suspend fun exportReportFile(fileName: String, content: String): BackupFileResult = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(BackupFilePlatform.localBackupDirectoryPath())
            if (!dir.exists()) dir.mkdirs()
            val safe = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val target = File(dir, safe)
            target.writeText(content, Charsets.UTF_8)
            BackupFileResult.Success(displayPath = target.absolutePath)
        }.getOrElse { err ->
            BackupFileResult.Error(err.message ?: "Unable to export diagnostics report")
        }
    }
}
