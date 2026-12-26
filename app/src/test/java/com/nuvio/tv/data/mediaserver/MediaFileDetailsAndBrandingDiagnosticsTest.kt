package com.nuvio.tv.data.mediaserver

import com.nuvio.tv.core.branding.AppBrandingLogoMode
import com.nuvio.tv.core.branding.AppBrandingState
import com.nuvio.tv.core.branding.EffectiveBrandWordmarkMode
import com.nuvio.tv.core.branding.applyAppBranding
import com.nuvio.tv.core.branding.escapeBrandingHtml
import com.nuvio.tv.core.branding.resolveEffectiveWordmarkMode
import com.nuvio.tv.core.diagnostics.AppDiagnostics
import com.nuvio.tv.core.diagnostics.AppDiagnosticsPlatform
import com.nuvio.tv.core.tracking.TrackingExternalIds
import java.io.File
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaFileDetailsAndBrandingDiagnosticsTest {

    @Test
    fun formatsFileDetailsReportAndSizes() {
        assertEquals("1.5 KB (1,536 bytes)", formatFileSizeWithBytes(1536L))
        assertEquals("TMDB:27205 · IMDb:tt1375666", formatExternalIdsSummary(TrackingExternalIds(tmdb = 27205L, imdb = "tt1375666")))
        val report = formatMediaFileDetailsReport(
            listOf(
                ServerItemFileDetails(
                    serverName = "NAS",
                    providerName = "SMB",
                    shareOrServerUrl = "smb://192.168.1.2/Media",
                    folderPaths = listOf("Films/Inception"),
                    displayTitle = "Inception",
                    tmdbMatched = true,
                    externalIds = TrackingExternalIds(tmdb = 27205L),
                    files = listOf(
                        ServerFileDetailEntry(
                            fileName = "Inception.2010.mkv",
                            relativePath = "Films/Inception/Inception.2010.mkv",
                            sizeBytes = 2_147_483_648L,
                            qualityTags = listOf("1080p", "HEVC"),
                            sidecarSubtitles = listOf("Italian (Inception.it.srt)")
                        )
                    )
                )
            )
        )
        assertTrue(report.contains("Inception.2010.mkv"))
        assertTrue(report.contains("TMDB:27205"))
        assertTrue(report.contains("Italian (Inception.it.srt)"))
    }

    @Test
    fun appBrandingWordBoundaryAndLogoModes() {
        assertEquals("Welcome to MyCinema!", "Welcome to Nuvio!".applyAppBranding("MyCinema"))
        assertEquals("NuvioTV", "NuvioTV".applyAppBranding("MyCinema"))
        assertEquals("&lt;Bob &amp; &quot;Friends&quot; &#39;TV&#39;&gt;", "<Bob & \"Friends\" 'TV'>".escapeBrandingHtml())
        assertEquals(
            EffectiveBrandWordmarkMode.TEXT_WORDMARK,
            resolveEffectiveWordmarkMode(AppBrandingState(customAppName = "MyCinema", logoMode = AppBrandingLogoMode.AUTO), customLogoAvailable = false)
        )
        assertEquals(
            EffectiveBrandWordmarkMode.CUSTOM_IMAGE,
            resolveEffectiveWordmarkMode(AppBrandingState(customLogoPath = "/x.png", logoMode = AppBrandingLogoMode.AUTO), customLogoAvailable = true)
        )
        assertEquals(
            EffectiveBrandWordmarkMode.DEFAULT_LOGO,
            resolveEffectiveWordmarkMode(AppBrandingState(customAppName = "MyCinema", customLogoPath = "/x.png", logoMode = AppBrandingLogoMode.DEFAULT_LOGO), customLogoAvailable = true)
        )
    }

    @Test
    fun diagnosticsPersistsAndAcknowledgesCrashes() {
        val dir = createTempDirectory("nuvio-diag-test").toFile()
        try {
            AppDiagnosticsPlatform.initializeForDirectory(dir)
            AppDiagnostics.recordCrash("main", RuntimeException("boom password=secret123"))
            AppDiagnostics.refreshFromDisk()
            val unseen = AppDiagnostics.unseenCrashReport.value
            assertTrue(!unseen.isNullOrBlank())
            assertTrue(unseen!!.contains("boom"))
            assertTrue(!unseen.contains("secret123"))
            AppDiagnostics.dismissUnseenCrash()
            assertNull(AppDiagnostics.unseenCrashReport.value)
        } finally {
            AppDiagnosticsPlatform.initializeForDirectory(null)
            dir.deleteRecursively()
        }
    }
}
