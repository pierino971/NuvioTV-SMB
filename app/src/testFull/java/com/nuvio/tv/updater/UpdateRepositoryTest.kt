package com.nuvio.tv.updater

import com.nuvio.tv.data.remote.api.GitHubReleaseApi
import com.nuvio.tv.data.remote.dto.GitHubAssetDto
import com.nuvio.tv.data.remote.dto.GitHubReleaseDto
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

class UpdateRepositoryTest {

    private fun errorResponse(code: Int): Response<GitHubReleaseDto> =
        Response.error(code, """{"message":"Not Found"}""".toResponseBody("application/json".toMediaType()))

    private fun listErrorResponse(code: Int): Response<List<GitHubReleaseDto>> =
        Response.error(code, """{"message":"Not Found"}""".toResponseBody("application/json".toMediaType()))

    @Test
    fun `stable channel returns NoEligibleUpdateException on HTTP 404`() = runBlocking {
        val api = mockk<GitHubReleaseApi> {
            coEvery { getLatestRelease(any(), any()) } returns errorResponse(404)
        }
        val repository = UpdateRepository(api)

        val result = repository.getLatestUpdate(UpdateChannel.STABLE)

        assertTrue(result.isFailure)
        assertTrue(
            "Expected NoEligibleUpdateException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is NoEligibleUpdateException
        )
    }

    @Test
    fun `stable channel surfaces HTTP 500 as GitHub API error`() = runBlocking {
        val api = mockk<GitHubReleaseApi> {
            coEvery { getLatestRelease(any(), any()) } returns errorResponse(500)
        }
        val repository = UpdateRepository(api)

        val result = repository.getLatestUpdate(UpdateChannel.STABLE)

        assertTrue(result.isFailure)
        assertFalse(result.exceptionOrNull() is NoEligibleUpdateException)
        assertEquals("GitHub API error: 500", result.exceptionOrNull()?.message)
    }

    @Test
    fun `beta channel surfaces HTTP 404 as GitHub API error`() = runBlocking {
        val api = mockk<GitHubReleaseApi> {
            coEvery { getReleases(any(), any(), any()) } returns listErrorResponse(404)
        }
        val repository = UpdateRepository(api)

        val result = repository.getLatestUpdate(UpdateChannel.BETA)

        assertTrue(result.isFailure)
        assertFalse(result.exceptionOrNull() is NoEligibleUpdateException)
        assertEquals("GitHub API error: 404", result.exceptionOrNull()?.message)
    }

    @Test
    fun `stable channel returns matching APK release on HTTP 200`() = runBlocking {
        val api = mockk<GitHubReleaseApi> {
            coEvery { getLatestRelease(any(), any()) } returns Response.success(
                GitHubReleaseDto(
                    tagName = "v1.2.0",
                    name = "1.2.0",
                    body = "Release notes",
                    draft = false,
                    prerelease = false,
                    assets = listOf(
                        GitHubAssetDto(
                            name = "app-full-universal-release.apk",
                            browserDownloadUrl = "https://example.com/app.apk",
                            size = 1234L
                        )
                    )
                )
            )
        }
        val repository = UpdateRepository(api)

        val result = repository.getLatestUpdate(UpdateChannel.STABLE)

        assertTrue(result.isSuccess)
        assertEquals("v1.2.0", result.getOrThrow().tag)
        assertEquals("app-full-universal-release.apk", result.getOrThrow().assetName)
    }

    @Test
    fun `beta channel returns NoEligibleUpdateException when release list is empty`() = runBlocking {
        val api = mockk<GitHubReleaseApi> {
            coEvery { getReleases(any(), any(), any()) } returns Response.success(emptyList())
        }
        val repository = UpdateRepository(api)

        val result = repository.getLatestUpdate(UpdateChannel.BETA)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is NoEligibleUpdateException)
    }

    @Test
    fun `stable channel rethrows CancellationException instead of wrapping in Result failure`() = runBlocking {
        val api = mockk<GitHubReleaseApi> {
            coEvery { getLatestRelease(any(), any()) } throws CancellationException("cancelled")
        }
        val repository = UpdateRepository(api)

        var caughtCancellation = false
        try {
            repository.getLatestUpdate(UpdateChannel.STABLE)
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue("Expected CancellationException to propagate", caughtCancellation)
    }
}
