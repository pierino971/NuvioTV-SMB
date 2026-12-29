package com.nuvio.tv.core.diagnostics

import com.nuvio.tv.core.memory.AppMemoryPressure
import java.io.File
import java.io.PrintWriter
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AppDiagnosticsHardeningTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = createTempDirectory("nuvio-diag-hardening").toFile()
        AppDiagnostics.resetForTest()
        AppMemoryPressure.resetForTest()
        AppDiagnosticsPlatform.initializeForDirectory(tempDir)
        AppDiagnostics.sessionIoRunner = { it.run() }
    }

    @After
    fun tearDown() {
        AppDiagnostics.resetForTest()
        AppMemoryPressure.resetForTest()
        AppDiagnosticsPlatform.initializeForDirectory(null)
        tempDir.deleteRecursively()
    }

    @Test
    fun `allocates sized emergency reserve on install and releases immediately on recordCrash`() {
        AppMemoryPressure.apiLevelProvider = { 28 }
        AppMemoryPressure.heapProvider = {
            AppMemoryPressure.HeapSnapshot(usedBytes = 100L * 1024 * 1024, maxBytes = 224L * 1024 * 1024)
        }
        AppDiagnostics.install()
        assertTrue(AppDiagnostics.hasEmergencyReserveForTest())
        assertEquals(256 * 1024, AppDiagnostics.emergencyReserveSizeForTest())

        AppDiagnostics.recordCrash("main", OutOfMemoryError("Java heap space"))
        assertFalse(AppDiagnostics.hasEmergencyReserveForTest())

        AppDiagnostics.resetForTest()
        AppMemoryPressure.heapProvider = {
            AppMemoryPressure.HeapSnapshot(usedBytes = 100L * 1024 * 1024, maxBytes = 512L * 1024 * 1024)
        }
        AppDiagnostics.install()
        assertTrue(AppDiagnostics.hasEmergencyReserveForTest())
        assertEquals(512 * 1024, AppDiagnostics.emergencyReserveSizeForTest())
    }

    @Test
    fun `recordCrash preserves Phase 1 fallback report when Phase 2 formatting or writing throws OOM`() {
        AppDiagnostics.nowMsProvider = { 123_456L }
        val writeCalls = AtomicInteger(0)
        AppDiagnostics.lastCrashWriter = { content ->
            val call = writeCalls.incrementAndGet()
            if (call == 2) {
                throw OutOfMemoryError("Simulated secondary OOM during full crash write")
            }
            AppDiagnosticsPlatform.writeLastCrash(content)
        }
        AppDiagnostics.memorySummaryProvider = {
            throw OutOfMemoryError("Simulated OOM in memorySummary")
        }
        AppDiagnostics.platformSummaryProvider = {
            throw OutOfMemoryError("Simulated OOM in platformSummary")
        }

        AppDiagnostics.recordCrash("RenderThread", OutOfMemoryError("password=topsecret heap exhausted"))

        assertEquals(2, writeCalls.get())
        val onDisk = AppDiagnosticsPlatform.readLastCrash()
        assertNotNull(onDisk)
        assertTrue(onDisk!!.contains("CRASH @123456"))
        assertTrue(onDisk.contains("OutOfMemoryError"))
        assertTrue(onDisk.contains("RenderThread"))
        assertFalse("Fallback report must never leak raw secrets", onDisk.contains("topsecret"))

        AppDiagnostics.refreshFromDisk()
        assertEquals(onDisk, AppDiagnostics.unseenCrashReport.value)
    }

    @Test
    fun `formatStackTrace truncates before redaction and survives toString throwing OOM`() {
        val hugeError = object : RuntimeException("prefix password=mysecret " + "x".repeat(50_000)) {
            override fun toString(): String = throw OutOfMemoryError("toString exploded")
            override fun printStackTrace(s: PrintWriter) {
                s.println("SimulatedException: password=mysecret")
                repeat(2000) { idx ->
                    s.println("\tat com.nuvio.tv.DeepFrame.frame$idx(DeepFrame.kt:$idx)")
                }
            }
        }

        val formatted = AppDiagnostics.formatStackTrace(hugeError)
        assertTrue(formatted.contains("password=[REDACTED]"))
        assertFalse(formatted.contains("mysecret"))
        assertTrue(formatted.endsWith("... (truncated)"))
        assertTrue("Formatted stack trace should stay bounded, length=${formatted.length}", formatted.length <= 2600)

        val explodingTraceError = object : RuntimeException("boom") {
            override fun printStackTrace(s: PrintWriter) {
                throw OutOfMemoryError("printStackTrace exploded")
            }
            override fun toString(): String = throw OutOfMemoryError("toString exploded")
        }
        val fallbackTrace = AppDiagnostics.formatStackTrace(explodingTraceError)
        assertTrue(fallbackTrace.isNotBlank())
    }

    @Test
    fun `recordError never escalates OutOfMemoryError thrown during logging`() {
        AppDiagnostics.nowMsProvider = { throw OutOfMemoryError("clock OOM") }
        val hostileThrowable = object : OutOfMemoryError("secret=abc") {
            override fun printStackTrace(s: PrintWriter) {
                throw OutOfMemoryError("nested OOM")
            }
        }

        // Must complete cleanly without throwing.
        AppDiagnostics.recordError("SmbIndexStorage", "OOM reading index", hostileThrowable)
    }

    @Test
    fun `ensureUncaughtHandlerFirst runs AppDiagnostics before external handler without double recording`() {
        val callOrder = mutableListOf<String>()
        val originalHandler = Thread.getDefaultUncaughtExceptionHandler()
        try {
            val baseHandler = Thread.UncaughtExceptionHandler { _, _ ->
                callOrder += "base"
            }
            Thread.setDefaultUncaughtExceptionHandler(baseHandler)

            val crashWrites = AtomicInteger(0)
            AppDiagnostics.lastCrashWriter = { content ->
                if (content != null) {
                    val c = crashWrites.incrementAndGet()
                    if (c == 1) callOrder += "app_diagnostics"
                }
                AppDiagnosticsPlatform.writeLastCrash(content)
            }

            AppDiagnostics.install()

            // Simulate Sentry installing its own handler on top of AppDiagnostics.
            val prevBeforeSentry = Thread.getDefaultUncaughtExceptionHandler()
            val sentryHandler = Thread.UncaughtExceptionHandler { thread, throwable ->
                callOrder += "sentry"
                prevBeforeSentry?.uncaughtException(thread, throwable)
            }
            Thread.setDefaultUncaughtExceptionHandler(sentryHandler)

            // Re-wrap so AppDiagnostics runs first again.
            AppDiagnostics.ensureUncaughtHandlerFirst()

            val activeHandler = Thread.getDefaultUncaughtExceptionHandler()
            assertNotNull(activeHandler)
            activeHandler!!.uncaughtException(Thread.currentThread(), RuntimeException("boom"))

            assertEquals(listOf("app_diagnostics", "sentry", "base"), callOrder)
            // Phase 1 fallback + Phase 2 full = exactly 2 writes (NOT 4 from double invocation).
            assertEquals(2, crashWrites.get())
        } finally {
            AppDiagnostics.resetForTest()
            Thread.setDefaultUncaughtExceptionHandler(originalHandler)
        }
    }

    @Test
    fun `synthesizes unclean exit report when previous session died without Java crash`() {
        var now = 10_000L
        AppDiagnostics.nowMsProvider = { now }
        AppDiagnostics.memorySummaryProvider = { "heap 190/224MB, sys 180/2007MB avail LOW" }
        AppDiagnostics.platformSummaryProvider = { "Android 9 (API 28), Amlogic TX3MINI" }
        AppDiagnostics.historicalExitSummaryProvider = { null }

        // Session 1 starts in foreground, records screen breadcrumb, then dies natively (no markSessionBackground).
        AppDiagnostics.install()
        AppDiagnostics.markSessionForeground("activity:MainActivity:started")
        now = 12_500L
        AppDiagnostics.recordBreadcrumb("screen:library")
        assertNotNull(AppDiagnosticsPlatform.readSessionState())

        // Simulate cold start of Session 2.
        AppDiagnostics.resetForTest()
        AppDiagnostics.sessionIoRunner = { it.run() }
        now = 20_000L
        AppDiagnostics.nowMsProvider = { now }
        AppDiagnostics.platformSummaryProvider = { "Android 9 (API 28), Amlogic TX3MINI" }
        AppDiagnostics.historicalExitSummaryProvider = { null }
        AppDiagnostics.install()

        val unseen = AppDiagnostics.unseenCrashReport.value
        assertNotNull("Expected synthesized unclean-exit report", unseen)
        assertTrue(unseen!!.contains("UncleanExit"))
        assertTrue(unseen.contains("screen:library"))
        assertTrue(unseen.contains("heap 190/224MB"))
        assertTrue(unseen.contains("native crash"))
        assertNull("Dirty sentinel must be consumed after synthesis", AppDiagnosticsPlatform.readSessionState())

        // Dismiss and simulate Session 3 cold start without new dirty marker -> must not re-synthesize.
        AppDiagnostics.dismissUnseenCrash()
        assertNull(AppDiagnostics.unseenCrashReport.value)
        AppDiagnostics.resetForTest()
        AppDiagnostics.sessionIoRunner = { it.run() }
        AppDiagnostics.install()
        assertNull(AppDiagnostics.unseenCrashReport.value)
    }

    @Test
    fun `does not synthesize unclean exit on clean background exit`() {
        AppDiagnostics.nowMsProvider = { 50_000L }
        AppDiagnostics.install()
        AppDiagnostics.markSessionForeground("activity:MainActivity:started")
        AppDiagnostics.recordBreadcrumb("screen:home")
        AppDiagnostics.markSessionBackground()
        assertNull(AppDiagnosticsPlatform.readSessionState())

        AppDiagnostics.resetForTest()
        AppDiagnostics.sessionIoRunner = { it.run() }
        AppDiagnostics.install()
        assertNull(AppDiagnostics.unseenCrashReport.value)
        assertNull(AppDiagnostics.lastCrashReport.value)
    }

    @Test
    fun `does not overwrite real Java crash from same session, but synthesizes after older acknowledged crash`() {
        // Case A: Real Java crash in session 1 (t=1000..1500) must NOT be overwritten on next cold start.
        var now = 1_000L
        AppDiagnostics.nowMsProvider = { now }
        AppDiagnostics.install()
        AppDiagnostics.markSessionForeground("activity:MainActivity:started")
        now = 1_500L
        // Even if session_state.txt somehow remained on disk alongside a Java crash from the same session:
        AppDiagnosticsPlatform.writeLastCrash("CRASH @1500 | IllegalStateException: real java crash\n")

        AppDiagnostics.resetForTest()
        AppDiagnostics.sessionIoRunner = { it.run() }
        now = 2_000L
        AppDiagnostics.nowMsProvider = { now }
        AppDiagnostics.install()

        val preserved = AppDiagnostics.unseenCrashReport.value
        assertNotNull(preserved)
        assertTrue(preserved!!.contains("real java crash"))
        assertFalse(preserved.contains("UncleanExit"))

        // User acknowledges session 1's crash.
        AppDiagnostics.dismissUnseenCrash()
        assertNull(AppDiagnostics.unseenCrashReport.value)

        // Case B: Session 2 starts (t=3000) and dies natively (no new Java crash written).
        now = 3_000L
        AppDiagnostics.markSessionForeground("activity:MainActivity:started")
        now = 3_500L
        AppDiagnostics.recordBreadcrumb("screen:player/movie/123")

        // Cold start of Session 3 (t=4000) must synthesize a NEW unseen UncleanExit report.
        AppDiagnostics.resetForTest()
        AppDiagnostics.sessionIoRunner = { it.run() }
        now = 4_000L
        AppDiagnostics.nowMsProvider = { now }
        AppDiagnostics.install()

        val synthesized = AppDiagnostics.unseenCrashReport.value
        assertNotNull(synthesized)
        assertTrue(synthesized!!.contains("UncleanExit"))
        assertTrue(synthesized.contains("screen:player/movie/123"))
    }

    @Test
    fun `synthesizes unclean exit even when device clock jumps backwards after prior Java crash`() {
        // Session 1: device has NTP-synced clock (2025) and records a Java crash, which user dismisses.
        AppDiagnostics.nowMsProvider = { 1_750_000_000_000L }
        AppDiagnostics.sessionIdProvider = { "sess-1" }
        AppDiagnostics.install()
        AppDiagnostics.markSessionForeground("activity:MainActivity:started")
        AppDiagnostics.recordCrash("main", RuntimeException("session 1 crash"))
        AppDiagnostics.refreshFromDisk()
        AppDiagnostics.dismissUnseenCrash()
        assertNull(AppDiagnostics.unseenCrashReport.value)

        // Session 2: box reboots without NTP sync yet so clock resets backward to 2020; dies natively.
        AppDiagnostics.resetForTest()
        AppDiagnostics.sessionIoRunner = { it.run() }
        AppDiagnostics.nowMsProvider = { 1_577_836_800_000L }
        AppDiagnostics.sessionIdProvider = { "sess-2" }
        AppDiagnostics.install()
        AppDiagnostics.markSessionForeground("activity:MainActivity:started")
        AppDiagnostics.recordBreadcrumb("screen:smb_browser")
        assertNotNull(AppDiagnosticsPlatform.readSessionState())

        // Session 3: cold start MUST still synthesize UncleanExit for sess-2 despite backward clock!
        AppDiagnostics.resetForTest()
        AppDiagnostics.sessionIoRunner = { it.run() }
        AppDiagnostics.nowMsProvider = { 1_577_836_900_000L }
        AppDiagnostics.sessionIdProvider = { "sess-3" }
        AppDiagnostics.install()

        val unseen = AppDiagnostics.unseenCrashReport.value
        assertNotNull("Backward RTC clock jump must not suppress legitimate UncleanExit synthesis", unseen)
        assertTrue(unseen!!.contains("UncleanExit"))
        assertTrue(unseen.contains("Session: sess-2"))
        assertTrue(unseen.contains("screen:smb_browser"))
    }

    @Test
    fun `queued breadcrumb write racing recordCrash cannot recreate dirty session marker or overwrite Java crash`() {
        val queued = mutableListOf<Runnable>()
        AppDiagnostics.sessionIoRunner = { queued += it }
        AppDiagnostics.nowMsProvider = { 50_000L }
        AppDiagnostics.sessionIdProvider = { "sess-race" }

        AppDiagnostics.install()
        AppDiagnostics.markSessionForeground("activity:MainActivity:started")
        AppDiagnostics.recordBreadcrumb("screen:home")
        AppDiagnostics.recordBreadcrumb("screen:library")

        // Coalescing: rapid startup updates should queue only 1 drain task.
        assertEquals(1, queued.size)

        // Before the queued breadcrumb write executes, another thread hits an uncaught OOM with clock=0.
        AppDiagnostics.nowMsProvider = { 0L }
        AppDiagnostics.recordCrash("DefaultDispatcher-worker-1", OutOfMemoryError("heap exhausted"))

        // Now the delayed session IO runner executes after recordCrash().
        queued.forEach { it.run() }
        assertNull("Queued breadcrumb write must not recreate session_state.txt after crash", AppDiagnosticsPlatform.readSessionState())

        // Even if session_state.txt somehow survived on disk from the same session (worst-case crash mid-write),
        // sessionId correlation must preserve the Java crash on next cold start even with crashTs < startedAt!
        AppDiagnosticsPlatform.writeSessionState(
            "sessionId=sess-race\nstartedAt=50000\nupdatedAt=50000\nversion=test\nbreadcrumb=screen:library\nmemory=heap 200/224MB\n"
        )
        AppDiagnostics.resetForTest()
        AppDiagnostics.sessionIoRunner = { it.run() }
        AppDiagnostics.nowMsProvider = { 60_000L }
        AppDiagnostics.install()

        val unseen = AppDiagnostics.unseenCrashReport.value
        assertNotNull(unseen)
        assertTrue("Real Java crash must be preserved via sessionId correlation", unseen!!.contains("OutOfMemoryError"))
        assertFalse("Must not overwrite real Java crash with UncleanExit", unseen.contains("UncleanExit"))
    }
}
