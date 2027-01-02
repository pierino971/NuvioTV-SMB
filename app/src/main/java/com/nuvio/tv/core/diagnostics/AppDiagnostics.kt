package com.nuvio.tv.core.diagnostics

import android.util.Log
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.branding.AppBrandingRepository
import com.nuvio.tv.core.memory.AppMemoryPressure
import com.nuvio.tv.data.backup.BackupFileResult
import com.nuvio.tv.data.mediaserver.ServerException
import java.io.PrintWriter
import java.io.Writer
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

data class DiagnosticErrorEntry(
    val timestampEpochMs: Long,
    val tag: String,
    val message: String,
    val exceptionClass: String? = null,
    val stackTrace: String? = null,
    val isCrash: Boolean = false
)

object AppDiagnostics {
    private const val MAX_MEMORY_ENTRIES = 40
    private const val MAX_STACK_TRACE_CHARS = 2400
    private const val MAX_LOG_FILE_BYTES = 64 * 1024
    private const val EMERGENCY_RESERVE_CONSTRAINED_BYTES = 256 * 1024
    private const val EMERGENCY_RESERVE_DEFAULT_BYTES = 512 * 1024
    private const val BREADCRUMB_WRITE_THROTTLE_MS = 15_000L

    private val lock = Any()
    private val ringBuffer = ArrayDeque<DiagnosticErrorEntry>(MAX_MEMORY_ENTRIES)
    private var handlerInstalled = false
    private var uncleanExitChecked = false

    @Volatile
    private var emergencyReserve: ByteArray? = null

    @Volatile
    private var activeSessionId: String? = null

    @Volatile
    private var crashedSessionId: String? = null

    @Volatile
    private var lastBreadcrumb: String = "app_start"

    private val crashRecordingActive = AtomicBoolean(false)
    private val pendingSessionIo = AtomicReference<PendingSessionIo?>(null)
    private val sessionDrainScheduled = AtomicBoolean(false)

    private var activeSessionStartedAtMs: Long = 0L
    private var lastWrittenBreadcrumb: String? = null
    private var lastSessionWriteAtMs: Long = 0L

    private val sessionExecutor by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "nuvio-diag-session").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY
            }
        }
    }

    private val _recentErrors = MutableStateFlow<List<DiagnosticErrorEntry>>(emptyList())
    val recentErrors: StateFlow<List<DiagnosticErrorEntry>> = _recentErrors.asStateFlow()

    private val _lastCrashReport = MutableStateFlow<String?>(null)
    val lastCrashReport: StateFlow<String?> = _lastCrashReport.asStateFlow()

    private val _unseenCrashReport = MutableStateFlow<String?>(null)
    val unseenCrashReport: StateFlow<String?> = _unseenCrashReport.asStateFlow()

    internal var nowMsProvider: () -> Long = System::currentTimeMillis
    internal var sessionIdProvider: () -> String = {
        UUID.randomUUID().toString().replace("-", "").take(16)
    }
    internal var platformSummaryProvider: () -> String = AppDiagnosticsPlatform::platformSummary
    internal var memorySummaryProvider: () -> String = AppDiagnosticsPlatform::memorySummary
    internal var historicalExitSummaryProvider: () -> String? = AppDiagnosticsPlatform::historicalExitSummary
    internal var lastCrashWriter: (String?) -> Boolean = AppDiagnosticsPlatform::writeLastCrash
    internal var sessionIoRunner: (Runnable) -> Unit = { task ->
        runCatching { sessionExecutor.execute(task) }
    }

    fun install() {
        val shouldCheckUnclean = synchronized(lock) {
            val first = !handlerInstalled
            handlerInstalled = true
            val check = !uncleanExitChecked
            uncleanExitChecked = true
            first || check
        }
        allocateEmergencyReserve()
        runCatching {
            AppDiagnosticsPlatform.installUncaughtHandler { threadName, throwable ->
                recordCrash(threadName, throwable)
            }
        }
        if (shouldCheckUnclean) {
            checkUncleanPreviousSession()
        }
        refreshFromDisk()
    }

    /**
     * Re-wraps the default uncaught exception handler if another library (e.g. Sentry)
     * installed its own handler after [install], ensuring [AppDiagnostics] always writes
     * `last_crash.txt` first before external SDKs allocate or serialize under OOM.
     */
    fun ensureUncaughtHandlerFirst() {
        allocateEmergencyReserve()
        synchronized(lock) {
            handlerInstalled = true
        }
        runCatching {
            AppDiagnosticsPlatform.installUncaughtHandler { threadName, throwable ->
                recordCrash(threadName, throwable)
            }
        }
    }

    private fun allocateEmergencyReserve() {
        if (emergencyReserve != null) return
        val size = try {
            if (AppMemoryPressure.isConstrainedHeap()) {
                EMERGENCY_RESERVE_CONSTRAINED_BYTES
            } else {
                EMERGENCY_RESERVE_DEFAULT_BYTES
            }
        } catch (_: Throwable) {
            EMERGENCY_RESERVE_CONSTRAINED_BYTES
        }
        emergencyReserve = try {
            ByteArray(size)
        } catch (_: Throwable) {
            null
        }
    }

    internal fun hasEmergencyReserveForTest(): Boolean = emergencyReserve != null

    internal fun emergencyReserveSizeForTest(): Int = emergencyReserve?.size ?: 0

    fun markSessionForeground(screenOrAction: String? = null) {
        try {
            val now = nowMsProvider()
            val sanitizedAction = screenOrAction?.let(::sanitizeBreadcrumb)
            val payload = synchronized(lock) {
                var sid = activeSessionId
                if (activeSessionStartedAtMs <= 0L || sid.isNullOrBlank()) {
                    activeSessionStartedAtMs = now
                    sid = try {
                        sessionIdProvider().ifBlank { "s-$now" }
                    } catch (_: Throwable) {
                        "s-$now"
                    }
                    activeSessionId = sid
                }
                if (!sanitizedAction.isNullOrBlank()) {
                    lastBreadcrumb = sanitizedAction
                }
                lastWrittenBreadcrumb = lastBreadcrumb
                lastSessionWriteAtMs = now
                SessionMarkerSnapshot(
                    sessionId = sid,
                    startedAtMs = activeSessionStartedAtMs,
                    updatedAtMs = now,
                    breadcrumb = lastBreadcrumb
                )
            }
            enqueueSessionIo(PendingSessionIo.Write(payload))
        } catch (_: Throwable) {
            // Never crash lifecycle callbacks
        }
    }

    fun recordBreadcrumb(action: String) {
        try {
            val sanitized = sanitizeBreadcrumb(action)
            if (sanitized.isBlank()) return
            val now = nowMsProvider()
            val payload = synchronized(lock) {
                lastBreadcrumb = sanitized
                val sid = activeSessionId
                if (activeSessionStartedAtMs <= 0L || sid.isNullOrBlank()) return
                val changed = sanitized != lastWrittenBreadcrumb
                val elapsed = (now - lastSessionWriteAtMs).coerceAtLeast(0L)
                if (!changed && elapsed < BREADCRUMB_WRITE_THROTTLE_MS) return
                lastWrittenBreadcrumb = sanitized
                lastSessionWriteAtMs = now
                SessionMarkerSnapshot(
                    sessionId = sid,
                    startedAtMs = activeSessionStartedAtMs,
                    updatedAtMs = now,
                    breadcrumb = sanitized
                )
            }
            enqueueSessionIo(PendingSessionIo.Write(payload))
        } catch (_: Throwable) {
            // Never crash callers recording breadcrumbs
        }
    }

    fun markSessionBackground() {
        try {
            synchronized(lock) {
                activeSessionStartedAtMs = 0L
                activeSessionId = null
                lastWrittenBreadcrumb = null
                lastSessionWriteAtMs = 0L
            }
            enqueueSessionIo(PendingSessionIo.Clear)
        } catch (_: Throwable) {
            // Never crash lifecycle callbacks
        }
    }

    private data class SessionMarkerSnapshot(
        val sessionId: String,
        val startedAtMs: Long,
        val updatedAtMs: Long,
        val breadcrumb: String
    )

    private sealed interface PendingSessionIo {
        data class Write(val snapshot: SessionMarkerSnapshot) : PendingSessionIo
        data object Clear : PendingSessionIo
    }

    private fun enqueueSessionIo(op: PendingSessionIo) {
        pendingSessionIo.set(op)
        if (sessionDrainScheduled.compareAndSet(false, true)) {
            sessionIoRunner(Runnable { drainPendingSessionIo() })
        }
    }

    private fun drainPendingSessionIo() {
        try {
            while (true) {
                val op = pendingSessionIo.getAndSet(null) ?: break
                when (op) {
                    PendingSessionIo.Clear -> {
                        try {
                            AppDiagnosticsPlatform.writeSessionState(null)
                        } catch (_: Throwable) {
                            // Best-effort clear
                        }
                    }
                    is PendingSessionIo.Write -> {
                        val snapshot = op.snapshot
                        // If session crashed or transitioned to background before this queued write ran, skip it.
                        if (snapshot.sessionId == crashedSessionId || activeSessionId != snapshot.sessionId) {
                            continue
                        }
                        val version = try {
                            "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
                        } catch (_: Throwable) {
                            "unknown"
                        }
                        val memory = try {
                            memorySummaryProvider()
                        } catch (_: Throwable) {
                            "unknown"
                        }
                        val content = buildString {
                            appendLine("sessionId=${snapshot.sessionId}")
                            appendLine("startedAt=${snapshot.startedAtMs}")
                            appendLine("updatedAt=${snapshot.updatedAtMs}")
                            appendLine("version=$version")
                            appendLine("breadcrumb=${snapshot.breadcrumb}")
                            appendLine("memory=$memory")
                        }
                        if (snapshot.sessionId == crashedSessionId || activeSessionId != snapshot.sessionId) {
                            continue
                        }
                        AppDiagnosticsPlatform.writeSessionState(content)
                    }
                }
            }
        } catch (_: Throwable) {
            // Best-effort session marker I/O
        } finally {
            sessionDrainScheduled.set(false)
            if (pendingSessionIo.get() != null && sessionDrainScheduled.compareAndSet(false, true)) {
                sessionIoRunner(Runnable { drainPendingSessionIo() })
            }
        }
    }

    internal fun checkUncleanPreviousSession() {
        try {
            val previousRaw = runCatching { AppDiagnosticsPlatform.readSessionState() }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: return

            // Always consume the previous session marker so it can never be synthesized twice.
            runCatching { AppDiagnosticsPlatform.writeSessionState(null) }

            val fields = linkedMapOf<String, String>()
            previousRaw.lineSequence().forEach { line ->
                val idx = line.indexOf('=')
                if (idx > 0) {
                    fields[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
                }
            }
            val prevSessionId = fields["sessionId"]?.takeIf { it.isNotBlank() }
            val startedAt = fields["startedAt"]?.toLongOrNull() ?: 0L
            val updatedAt = fields["updatedAt"]?.toLongOrNull() ?: startedAt
            val prevVersion = fields["version"].orEmpty().ifBlank {
                try {
                    "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
                } catch (_: Throwable) {
                    "unknown"
                }
            }
            val prevBreadcrumb = fields["breadcrumb"].orEmpty().ifBlank { "unknown" }
            val prevMemory = fields["memory"].orEmpty().ifBlank { "unknown" }

            val existingCrash = runCatching { AppDiagnosticsPlatform.readLastCrash() }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
            val existingCrashTs = existingCrash?.let(::parseCrashTimestamp)
            val existingCrashSessionId = existingCrash?.let(::parseCrashSessionId)
            val alreadyRecordedForSession = when {
                prevSessionId != null && existingCrashSessionId != null -> existingCrashSessionId == prevSessionId
                else -> existingCrashTs != null && startedAt > 0L && existingCrashTs >= startedAt
            }
            if (alreadyRecordedForSession) {
                // A Java exception crash report was already recorded during that session.
                return
            }

            val now = nowMsProvider()
            var reportTs = if (updatedAt > 0L) updatedAt else now
            if (existingCrashTs != null && reportTs <= existingCrashTs) {
                reportTs = maxOf(now, existingCrashTs + 1L)
            }
            val platform = try {
                platformSummaryProvider()
            } catch (_: Throwable) {
                "unknown"
            }
            val exitInfo = try {
                historicalExitSummaryProvider()
            } catch (_: Throwable) {
                null
            }
            val causeLine = "Previous session ended unexpectedly without a Java exception — " +
                "likely native crash (SIGSEGV/SIGABRT), ANR, or Android Low Memory Killer (SIGKILL)"

            val synthesized = buildString {
                appendLine("CRASH @$reportTs | UncleanExit: Previous session ended unexpectedly without a Java exception")
                appendLine("Version: $prevVersion")
                if (!prevSessionId.isNullOrBlank()) {
                    appendLine("Session: $prevSessionId")
                }
                appendLine("Platform: $platform")
                appendLine("Last Memory: $prevMemory")
                appendLine("Last Breadcrumb: $prevBreadcrumb")
                if (startedAt > 0L) appendLine("Session Started: $startedAt")
                if (updatedAt > 0L) appendLine("Last Active: $updatedAt")
                if (!exitInfo.isNullOrBlank()) appendLine("OS Exit Info: $exitInfo")
                appendLine("Cause: $causeLine")
            }

            if (lastCrashWriter(synthesized)) {
                _lastCrashReport.value = synthesized
            }
            recordError(
                tag = "UncleanExit",
                message = "$causeLine (last: $prevBreadcrumb, mem: $prevMemory)",
                throwable = null,
                isCrash = true
            )
        } catch (_: Throwable) {
            // Never crash app startup while inspecting previous session state
        }
    }

    private fun parseCrashSessionId(report: String): String? {
        return report.lineSequence()
            .take(6)
            .map { it.trim() }
            .firstOrNull { it.startsWith("Session:") }
            ?.removePrefix("Session:")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun parseCrashTimestamp(report: String): Long? {
        val firstLine = report.lineSequence().firstOrNull()?.trim() ?: return null
        if (!firstLine.startsWith("CRASH @")) return null
        val afterAt = firstLine.removePrefix("CRASH @")
        val digits = afterAt.takeWhile { it.isDigit() }
        return digits.toLongOrNull()
    }

    private fun sanitizeBreadcrumb(raw: String): String {
        val flattened = raw.replace('\n', ' ').replace('\r', ' ').trim().take(160)
        return try {
            redactSensitive(flattened).take(160)
        } catch (_: Throwable) {
            flattened
        }
    }

    fun refreshFromDisk() {
        val lastCrash = runCatching { AppDiagnosticsPlatform.readLastCrash() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
        val ackMarker = runCatching { AppDiagnosticsPlatform.readCrashAcknowledgedMarker() }
            .getOrNull()
            ?.trim()
        _lastCrashReport.value = lastCrash
        val crashMarker = lastCrash?.lineSequence()?.firstOrNull()?.trim()
        _unseenCrashReport.value = if (lastCrash != null && crashMarker != null && crashMarker != ackMarker) {
            lastCrash
        } else {
            null
        }
    }

    fun dismissUnseenCrash() {
        val report = _unseenCrashReport.value ?: _lastCrashReport.value
        val marker = report?.lineSequence()?.firstOrNull()?.trim()
        if (!marker.isNullOrBlank()) {
            runCatching { AppDiagnosticsPlatform.writeCrashAcknowledgedMarker(marker) }
        }
        _unseenCrashReport.value = null
    }

    fun recordError(
        tag: String,
        message: String,
        throwable: Throwable? = null,
        isCrash: Boolean = false
    ) {
        try {
            val now = try {
                nowMsProvider()
            } catch (_: Throwable) {
                0L
            }
            val safeMessage = try {
                redactSensitive(message.take(1200)).take(600)
            } catch (_: Throwable) {
                message.take(200)
            }
            val exClass = throwable?.let { t ->
                try {
                    t.javaClass.simpleName.takeIf { it.isNotBlank() } ?: t.javaClass.name
                } catch (_: Throwable) {
                    "Throwable"
                }
            }
            val stack = throwable?.let { t ->
                try {
                    formatStackTrace(t)
                } catch (_: Throwable) {
                    null
                }
            }
            val entry = DiagnosticErrorEntry(
                timestampEpochMs = now,
                tag = tag,
                message = safeMessage,
                exceptionClass = exClass,
                stackTrace = stack,
                isCrash = isCrash
            )
            val snapshot = synchronized(lock) {
                if (ringBuffer.size >= MAX_MEMORY_ENTRIES) {
                    ringBuffer.removeFirst()
                }
                ringBuffer.addLast(entry)
                ringBuffer.toList().asReversed()
            }
            _recentErrors.value = snapshot

            val formattedLine = formatEntryForLog(entry)
            runCatching {
                AppDiagnosticsPlatform.appendErrorLog(formattedLine, MAX_LOG_FILE_BYTES)
            }
            if (throwable != null && !isCrash) {
                runCatching { Log.w("AppDiagnostics", "[$tag] $safeMessage", throwable) }
            }
        } catch (_: Throwable) {
            // Never allow diagnostics logging (e.g. from an OOM catch block) to throw or escalate.
        }
    }

    fun recordCrash(threadName: String, throwable: Throwable) {
        // Release emergency heap reserve immediately before any allocations so GC can reclaim
        // headroom if this crash is an OutOfMemoryError.
        emergencyReserve = null

        // Prevent a simultaneous second crashing thread from overwriting an in-progress/upgraded
        // report with a minimal Phase 1 fallback.
        if (!crashRecordingActive.compareAndSet(false, true)) return
        try {
            // Lock-free snapshot + invalidation of the active session marker so queued background
            // breadcrumb writes cannot recreate session_state.txt after we clear it, and so we can
            // never deadlock on AppDiagnostics.lock if a thread crashed while holding it.
            val crashSessionId = activeSessionId
            if (!crashSessionId.isNullOrBlank()) {
                crashedSessionId = crashSessionId
            }
            activeSessionId = null
            pendingSessionIo.set(null)

            val now = try {
                nowMsProvider()
            } catch (_: Throwable) {
                0L
            }
            val rawClassName = try {
                throwable.javaClass.name
            } catch (_: Throwable) {
                "Throwable"
            }
            val version = try {
                "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
            } catch (_: Throwable) {
                "unknown"
            }

            // Phase 1: Write minimal zero-regex / zero-reflection fallback report first so a secondary
            // OOM during full formatting can never leave the user without a crash report.
            val fallbackReport = try {
                val sessionLine = if (!crashSessionId.isNullOrBlank()) "Session: $crashSessionId\n" else ""
                "CRASH @$now | $rawClassName\n" +
                    "Version: $version\n" +
                    sessionLine +
                    "Thread: $threadName\n" +
                    "Exception: $rawClassName\n" +
                    "(Minimal fallback report)\n"
            } catch (_: Throwable) {
                "CRASH @$now | Throwable\n"
            }
            val wroteFallback = try {
                lastCrashWriter(fallbackReport)
            } catch (_: Throwable) {
                false
            }
            if (wroteFallback) {
                try {
                    AppDiagnosticsPlatform.writeSessionState(null)
                } catch (_: Throwable) {
                    // Best-effort clear so next boot shows this Java crash instead of unclean-exit
                }
                try {
                    _lastCrashReport.value = fallbackReport
                } catch (_: Throwable) {
                    // Ignore
                }
            }

            // Phase 2: Attempt to upgrade to full formatted report with every step individually guarded.
            val platform = try {
                platformSummaryProvider()
            } catch (_: Throwable) {
                "unknown"
            }
            val memory = try {
                memorySummaryProvider()
            } catch (_: Throwable) {
                "unknown"
            }
            val breadcrumb = try {
                lastBreadcrumb
            } catch (_: Throwable) {
                null
            }
            val exClass = try {
                throwable.javaClass.simpleName.takeIf { it.isNotBlank() } ?: rawClassName
            } catch (_: Throwable) {
                rawClassName
            }
            val rawMsg = try {
                throwable.message.orEmpty().take(500)
            } catch (_: Throwable) {
                ""
            }
            val safeMsg = try {
                redactSensitive(rawMsg).ifBlank { "(no message)" }
            } catch (_: Throwable) {
                "(no message)"
            }
            val stack = try {
                formatStackTrace(throwable)
            } catch (_: Throwable) {
                ""
            }

            val fullReport = try {
                buildString {
                    appendLine("CRASH @$now | $exClass: ${safeMsg.take(180)}")
                    appendLine("Version: $version")
                    if (!crashSessionId.isNullOrBlank()) {
                        appendLine("Session: $crashSessionId")
                    }
                    appendLine("Platform: $platform")
                    appendLine("Memory: $memory")
                    if (!breadcrumb.isNullOrBlank()) {
                        appendLine("Last Breadcrumb: $breadcrumb")
                    }
                    appendLine("Thread: $threadName")
                    appendLine("Exception: $exClass: $safeMsg")
                    if (stack.isNotBlank()) {
                        appendLine("Stack trace:")
                        appendLine(stack)
                    }
                }
            } catch (_: Throwable) {
                null
            }

            if (!fullReport.isNullOrBlank()) {
                val wroteFull = try {
                    lastCrashWriter(fullReport)
                } catch (_: Throwable) {
                    false
                }
                if (wroteFull) {
                    try {
                        AppDiagnosticsPlatform.writeSessionState(null)
                    } catch (_: Throwable) {
                        // Best-effort clear
                    }
                    try {
                        _lastCrashReport.value = fullReport
                    } catch (_: Throwable) {
                        // Ignore
                    }
                }
            }

            recordError(
                tag = "Crash/$threadName",
                message = "$exClass: $safeMsg",
                throwable = throwable,
                isCrash = true
            )
        } finally {
            crashRecordingActive.set(false)
        }
    }

    fun buildFullReport(): String {
        val version = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
        val platform = runCatching { platformSummaryProvider() }.getOrDefault("unknown")
        val memory = runCatching { memorySummaryProvider() }.getOrDefault("unknown")
        val lastCrash = _lastCrashReport.value
            ?: runCatching { AppDiagnosticsPlatform.readLastCrash() }.getOrNull()
        val diskLog = runCatching { AppDiagnosticsPlatform.readErrorLog() }.getOrNull().orEmpty()
        val memEntries = _recentErrors.value

        val brandName = runCatching { AppBrandingRepository.effectiveAppName() }.getOrDefault("Nuvio")
        return buildString {
            appendLine("=== $brandName Diagnostics Report ===")
            appendLine("Version: $version")
            appendLine("Platform: $platform")
            appendLine("Memory: $memory")
            appendLine()
            val displaySummary = runCatching {
                com.nuvio.tv.core.player.DisplayCapabilities.lastDiagnosticSummary()
            }.getOrNull()
            if (!displaySummary.isNullOrBlank()) {
                appendLine("--- Display / AFR Capabilities ---")
                appendLine(displaySummary.trim())
                appendLine()
            }
            appendLine("--- Last Recorded Crash ---")
            if (lastCrash.isNullOrBlank()) {
                appendLine("None")
            } else {
                appendLine(redactSensitive(lastCrash).trim())
            }
            appendLine()
            appendLine("--- Recent Runtime Errors (${memEntries.size}) ---")
            if (memEntries.isEmpty() && diskLog.isBlank()) {
                appendLine("None")
            } else if (diskLog.isNotBlank()) {
                appendLine(redactSensitive(diskLog).trim())
            } else {
                memEntries.forEach { entry ->
                    append(formatEntryForLog(entry))
                }
            }
            val tsState = runCatching {
                com.nuvio.tv.data.mediaserver.tailscale.TailscaleRepository.uiState.value
            }.getOrNull()
            if (tsState != null) {
                appendLine()
                appendLine("--- Tailscale Status ---")
                appendLine("State: ${tsState.state.name}, supported=${tsState.isSupported}, selfIp=${tsState.selfIp ?: "none"}, onlinePeers=${tsState.onlinePeersCount}/${tsState.peers.size}")
                tsState.lastDialError?.takeIf { it.isNotBlank() }?.let {
                    appendLine("Last dial error: ${redactSensitive(it)}")
                }
                tsState.errorMessage?.takeIf { it.isNotBlank() }?.let {
                    appendLine("Last error: ${redactSensitive(it)}")
                }
                val tailLogs = tsState.recentLogs.takeLast(15)
                if (tailLogs.isNotEmpty()) {
                    appendLine("Recent logs:")
                    tailLogs.forEach { line -> appendLine(redactSensitive(line)) }
                }
            }
        }
    }

    suspend fun exportReportToFile(): BackupFileResult {
        val now = nowMsProvider()
        val content = withContext(Dispatchers.IO) { buildFullReport() }
        val brandSlug = runCatching { AppBrandingRepository.effectiveAppName() }
            .getOrDefault("nuvio")
            .lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .ifEmpty { "nuvio" }
        return AppDiagnosticsPlatform.exportReportFile(
            fileName = "$brandSlug-diagnostics-$now.txt",
            content = content
        )
    }

    fun clearLogs() {
        synchronized(lock) {
            ringBuffer.clear()
        }
        _recentErrors.value = emptyList()
        _lastCrashReport.value = null
        _unseenCrashReport.value = null
        runCatching { lastCrashWriter(null) }
        runCatching { AppDiagnosticsPlatform.writeCrashAcknowledgedMarker(null) }
        runCatching { AppDiagnosticsPlatform.clearErrorLog() }
    }

    fun userMessageFor(throwable: Throwable, fallback: String): String {
        return try {
            val raw = when (throwable) {
                is OutOfMemoryError -> {
                    val mem = try {
                        memorySummaryProvider()
                    } catch (_: Throwable) {
                        "unknown"
                    }
                    "Low memory ($mem). Try closing other apps or reducing indexed folders."
                }
                is ServerException -> throwable.message?.takeIf { it.isNotBlank() } ?: throwable.failure.name
                else -> throwable.message?.takeIf { it.isNotBlank() }
                    ?: throwable.javaClass.simpleName.takeIf { it.isNotBlank() }
                    ?: fallback
            }
            val safe = try {
                redactSensitive(raw).trim()
            } catch (_: Throwable) {
                fallback
            }
            if (safe.isEmpty()) fallback else safe.take(240)
        } catch (_: Throwable) {
            fallback
        }
    }

    internal fun redactSensitive(input: String): String {
        if (input.isEmpty()) return input
        var text = input
        text = URL_CREDENTIALS_REGEX.replace(text) { match -> "${match.groupValues[1]}***:***@" }
        text = AUTH_HEADER_REGEX.replace(text) { match -> "${match.groupValues[1]}[REDACTED]" }
        text = KV_SECRET_REGEX.replace(text) { match -> "${match.groupValues[1]}[REDACTED]" }
        text = JSON_SECRET_REGEX.replace(text) { match -> "${match.groupValues[1]}[REDACTED]\"" }
        return text
    }

    internal fun resetForTest() {
        synchronized(lock) {
            ringBuffer.clear()
            handlerInstalled = false
            uncleanExitChecked = false
            activeSessionStartedAtMs = 0L
            activeSessionId = null
            crashedSessionId = null
            lastBreadcrumb = "app_start"
            lastWrittenBreadcrumb = null
            lastSessionWriteAtMs = 0L
        }
        crashRecordingActive.set(false)
        pendingSessionIo.set(null)
        sessionDrainScheduled.set(false)
        emergencyReserve = null
        nowMsProvider = System::currentTimeMillis
        sessionIdProvider = { UUID.randomUUID().toString().replace("-", "").take(16) }
        platformSummaryProvider = AppDiagnosticsPlatform::platformSummary
        memorySummaryProvider = AppDiagnosticsPlatform::memorySummary
        historicalExitSummaryProvider = AppDiagnosticsPlatform::historicalExitSummary
        lastCrashWriter = AppDiagnosticsPlatform::writeLastCrash
        sessionIoRunner = { task -> runCatching { sessionExecutor.execute(task) } }
        AppDiagnosticsPlatform.resetUncaughtHandlerForTest()
        _recentErrors.value = emptyList()
        _lastCrashReport.value = null
        _unseenCrashReport.value = null
    }

    private class BoundedCharWriter(private val maxChars: Int) : Writer() {
        private val buffer = StringBuilder(minOf(maxChars, 512))
        var truncated: Boolean = false
            private set

        override fun write(cbuf: CharArray, off: Int, len: Int) {
            if (len <= 0) return
            val remaining = maxChars - buffer.length
            if (remaining <= 0) {
                truncated = true
                return
            }
            if (len > remaining) {
                buffer.append(cbuf, off, remaining)
                truncated = true
            } else {
                buffer.append(cbuf, off, len)
            }
        }

        override fun flush() = Unit
        override fun close() = Unit
        override fun toString(): String = buffer.toString()
    }

    internal fun formatStackTrace(throwable: Throwable): String {
        val writer = BoundedCharWriter(MAX_STACK_TRACE_CHARS)
        val raw = try {
            val pw = PrintWriter(writer)
            throwable.printStackTrace(pw)
            pw.flush()
            writer.toString()
        } catch (_: Throwable) {
            try {
                throwable.javaClass.name
            } catch (_: Throwable) {
                "Throwable"
            }
        }
        val wasTruncated = writer.truncated || raw.length > MAX_STACK_TRACE_CHARS
        val bounded = if (raw.length > MAX_STACK_TRACE_CHARS) raw.take(MAX_STACK_TRACE_CHARS) else raw
        val redacted = try {
            redactSensitive(bounded)
        } catch (_: Throwable) {
            "(redaction unavailable)"
        }
        return if (wasTruncated) {
            "$redacted\n... (truncated)"
        } else {
            redacted
        }
    }

    private fun formatEntryForLog(entry: DiagnosticErrorEntry): String = buildString {
        val kind = if (entry.isCrash) "CRASH" else "ERROR"
        append("[$kind @${entry.timestampEpochMs}] [${entry.tag}] ${entry.message}")
        if (!entry.exceptionClass.isNullOrBlank()) {
            append(" (${entry.exceptionClass})")
        }
        appendLine()
        val firstFrames = entry.stackTrace
            ?.lineSequence()
            ?.take(8)
            ?.joinToString("\n")
        if (!firstFrames.isNullOrBlank()) {
            appendLine(firstFrames)
        }
    }

    private val URL_CREDENTIALS_REGEX = Regex(
        """((?:smb|cifs|https?|ftp)://)([^/\s:@]+:[^/\s@]+)@""",
        RegexOption.IGNORE_CASE
    )
    private val AUTH_HEADER_REGEX = Regex(
        """(Authorization\s*[:=]\s*(?:Bearer|Basic|Token)\s+)[^\s,;"]+""",
        RegexOption.IGNORE_CASE
    )
    private val KV_SECRET_REGEX = Regex(
        """(\b(?:password|passwd|pass|token|access_token|refresh_token|api_key|apikey|secret|auth)\s*=\s*)[^\s&;,\]"']+""",
        RegexOption.IGNORE_CASE
    )
    private val JSON_SECRET_REGEX = Regex(
        """("(?:password|passwd|token|access_token|refresh_token|api_key|apikey|secret)"\s*:\s*")[^"]*["]""",
        RegexOption.IGNORE_CASE
    )
}
