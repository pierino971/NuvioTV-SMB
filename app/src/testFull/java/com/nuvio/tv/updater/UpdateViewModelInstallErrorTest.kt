package com.nuvio.tv.updater

import android.content.Context
import com.nuvio.tv.R
import com.nuvio.tv.updater.model.AppUpdate
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class UpdateViewModelInstallErrorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        mockkObject(ApkInstaller)
    }

    @After
    fun tearDown() {
        unmockkObject(ApkInstaller)
        Dispatchers.resetMain()
    }

    @Test
    fun `launchSystemInstaller failure surfaces errorMessage and shows banner`() = runBlocking {
        val apkFile: File = tempFolder.newFile("update.apk")
        val context = mockk<Context>(relaxed = true) {
            every { getString(R.string.update_error_install_failed) } returns "Could not open the installer"
        }
        val repository = mockk<UpdateRepository>(relaxed = true)
        val preferences = mockk<UpdatePreferences>(relaxed = true) {
            every { updateBannerEnabled } returns flowOf(false)
            every { autoInstallEnabled } returns flowOf(false)
            every { autoInstallNoticeEnabled } returns flowOf(true)
            every { optimizeDuringInstall } returns flowOf(false)
            every { autoInstalledTag } returns flowOf(null)
            every { ignoredTag } returns flowOf(null)
            every { optimizedInstallNoticeShown } returns flowOf(true)
            coEvery { getOrInitializeUpdateChannel() } returns UpdateChannel.BETA
        }
        val downloadStore = mockk<UpdateDownloadStore>(relaxed = true) {
            coEvery { downloadedFileFor(any()) } returns null
            coEvery { download(any(), any()) } returns Result.success(apkFile)
        }
        every { ApkInstaller.canRequestPackageInstalls(context) } returns true
        every { ApkInstaller.launchSystemInstaller(context, apkFile) } throws
            IllegalStateException("No installer activity")

        val viewModel = UpdateViewModel(context, repository, preferences, downloadStore)
        testDispatcher.scheduler.advanceUntilIdle()

        // Seed update + downloaded APK path through private flow via downloadUpdate after setting update via check
        coEvery { repository.getLatestUpdate(any()) } returns Result.success(
            AppUpdate(
                tag = "v99.0.0",
                title = "v99.0.0",
                notes = "notes",
                releaseUrl = null,
                assetName = "app.apk",
                assetUrl = "https://example.com/app.apk",
                assetSizeBytes = 100L
            )
        )
        viewModel.checkForUpdates(force = true, showNoUpdateFeedback = false)
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.downloadUpdate()
        val state = withTimeout(5_000L) {
            while (viewModel.uiState.value.errorMessage == null) {
                testDispatcher.scheduler.advanceUntilIdle()
                delay(10)
            }
            viewModel.uiState.value
        }
        assertEquals("Could not open the installer: No installer activity", state.errorMessage)
        assertTrue(state.showBanner)
        assertNull(state.feedbackMessage)
    }

    @Test
    fun `launchSystemInstaller failure with blank exception message uses fallback string`() = runBlocking {
        val apkFile: File = tempFolder.newFile("update-blank.apk")
        val context = mockk<Context>(relaxed = true) {
            every { getString(R.string.update_error_install_failed) } returns "Could not open the installer"
        }
        val repository = mockk<UpdateRepository>(relaxed = true)
        val preferences = mockk<UpdatePreferences>(relaxed = true) {
            every { updateBannerEnabled } returns flowOf(false)
            every { autoInstallEnabled } returns flowOf(false)
            every { autoInstallNoticeEnabled } returns flowOf(true)
            every { optimizeDuringInstall } returns flowOf(false)
            every { autoInstalledTag } returns flowOf(null)
            every { ignoredTag } returns flowOf(null)
            every { optimizedInstallNoticeShown } returns flowOf(true)
            coEvery { getOrInitializeUpdateChannel() } returns UpdateChannel.BETA
        }
        val downloadStore = mockk<UpdateDownloadStore>(relaxed = true) {
            coEvery { downloadedFileFor(any()) } returns null
            coEvery { download(any(), any()) } returns Result.success(apkFile)
        }
        every { ApkInstaller.canRequestPackageInstalls(context) } returns true
        every { ApkInstaller.launchSystemInstaller(context, apkFile) } throws RuntimeException("   ")

        val viewModel = UpdateViewModel(context, repository, preferences, downloadStore)
        testDispatcher.scheduler.advanceUntilIdle()

        coEvery { repository.getLatestUpdate(any()) } returns Result.success(
            AppUpdate(
                tag = "v99.0.0",
                title = "v99.0.0",
                notes = "notes",
                releaseUrl = null,
                assetName = "app.apk",
                assetUrl = "https://example.com/app.apk",
                assetSizeBytes = 100L
            )
        )
        viewModel.checkForUpdates(force = true, showNoUpdateFeedback = false)
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.downloadUpdate()
        val state = withTimeout(5_000L) {
            while (viewModel.uiState.value.errorMessage == null) {
                testDispatcher.scheduler.advanceUntilIdle()
                delay(10)
            }
            viewModel.uiState.value
        }
        assertEquals("Could not open the installer", state.errorMessage)
        assertTrue(state.showBanner)
    }
}
