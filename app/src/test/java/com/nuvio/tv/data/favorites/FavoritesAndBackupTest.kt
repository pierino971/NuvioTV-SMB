package com.nuvio.tv.data.favorites

import com.nuvio.tv.core.server.BackupTransferWebServer
import com.nuvio.tv.data.backup.BackupExportOptions
import com.nuvio.tv.data.backup.BackupImportMode
import com.nuvio.tv.data.backup.NuvioBackupCodec
import com.nuvio.tv.data.backup.NuvioBackupService
import com.nuvio.tv.data.mediaserver.ServerConnection
import com.nuvio.tv.data.mediaserver.ServerLibrary
import com.nuvio.tv.data.mediaserver.ServerMediaKind
import com.nuvio.tv.domain.model.PosterShape
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FavoritesAndBackupTest {

    private val memoryStore = mutableMapOf<Int, StoredFavoritesPayload>()

    @Before
    fun setup() {
        memoryStore.clear()
        FavoritesRepository.storageLoader = { memoryStore[it] ?: StoredFavoritesPayload() }
        FavoritesRepository.storageSaver = { pid, payload -> memoryStore[pid] = payload }
        FavoritesRepository.clearLocalState()
    }

    @Test
    fun compatPosterShapeSerializerHandlesCrossAppFormats() {
        val jsonFromMobile = """{"id":"tt0133093","type":"movie","name":"The Matrix","posterShape":"Landscape","imdbRating":"8.7"}"""
        val decoded = FavoritesPayloadCodec.json.decodeFromString(FavoriteItem.serializer(), jsonFromMobile)
        assertEquals(PosterShape.LANDSCAPE, decoded.posterShape)
        assertEquals("8.7", decoded.imdbRating)

        val encoded = FavoritesPayloadCodec.json.encodeToString(FavoriteItem.serializer(), decoded)
        assertTrue(encoded.contains("\"Landscape\""))
    }

    @Test
    fun favoritesToggleIsolatesPerProfile() {
        FavoritesRepository.selectProfile(1)
        val movie = FavoriteItem(id = "tt1375666", type = "movie", name = "Inception")
        assertTrue(FavoritesRepository.toggle(movie))
        assertTrue(FavoritesRepository.isFavorite("tt1375666", "movie"))

        FavoritesRepository.selectProfile(2)
        assertFalse(FavoritesRepository.isFavorite("tt1375666", "movie"))

        FavoritesRepository.selectProfile(1)
        assertFalse(FavoritesRepository.toggle(movie))
        assertFalse(FavoritesRepository.isFavorite("tt1375666", "movie"))

        assertEquals("movie", canonicalFavoriteType("films"))
        assertEquals("movie", canonicalFavoriteType("movies"))
        assertEquals("series", canonicalFavoriteType("tvshows"))
        assertEquals("series", canonicalFavoriteType("shows"))
    }

    @Test
    fun backupV1ExportImportRemapsServerItemIdsAndStripsLoopbackArt() {
        val oldConn = ServerConnection(
            id = "c_old_1",
            providerId = "smb",
            name = "Home NAS",
            address = "smb://192.168.1.5/Media",
            remoteServerId = "192.168.1.5:445/media",
            remoteUserId = "guest",
            userName = "Guest",
            credentialRef = "k1",
            libraries = listOf(ServerLibrary("Films", "Films", ServerMediaKind.MOVIE, selected = true))
        )
        val payload = NuvioBackupService.buildExportPayload(
            options = BackupExportOptions(includeCredentials = false),
            profileId = 1,
            favoritesProvider = {
                listOf(
                    FavoriteItem(
                        id = "srv1:c_old_1:m123",
                        type = "movie",
                        name = "Test NAS Movie",
                        poster = "http://127.0.0.1:49999/smb-art/c_old_1/abc/poster.jpg?t=tok"
                    )
                )
            },
            connectionsProvider = { listOf(oldConn) },
            tokenProvider = { "secret-token" }
        )
        assertFalse(payload.includesCredentials)
        assertEquals(null, payload.favorites!!.first().poster)
        assertEquals(null, payload.mediaServers!!.first().token)

        val encoded = NuvioBackupCodec.encode(payload)
        val decoded = NuvioBackupCodec.decode(encoded)
        assertNotNull(decoded)

        val storedServers = mutableListOf<ServerConnection>()
        val summary = NuvioBackupService.applyImportPayload(
            payload = decoded!!,
            mode = BackupImportMode.REPLACE,
            profileId = 2,
            connectionsProvider = { emptyList() },
            storeServer = { conn, _ -> storedServers += conn }
        )
        assertEquals(1, summary.serversImported)
        assertEquals(1, summary.favoritesImported)
        val newConnId = summary.remappedConnectionIds["c_old_1"]
        assertNotNull(newConnId)
        assertEquals("srv1:$newConnId:m123", NuvioBackupService.remapServerItemId("srv1:c_old_1:m123", summary.remappedConnectionIds))
    }

    @Test
    fun backupTransferWebServerParsesQueryParametersForGetAndPost() {
        val port = ServerSocket(0).use { it.localPort }
        val exportFlags = mutableListOf<Boolean>()
        val importCalls = mutableListOf<Pair<String, Boolean>>()
        val server = BackupTransferWebServer(
            exportJsonProvider = { includeCreds ->
                exportFlags += includeCreds
                "backup.json" to """{"credentials":$includeCreds}"""
            },
            onImportJson = { body, replace ->
                importCalls += body to replace
                Result.success("ok:$replace")
            },
            port = port
        )
        server.start()
        try {
            val getTrue = (URL("http://127.0.0.1:$port/api/backup?credentials=true").openConnection() as HttpURLConnection).run {
                assertEquals(200, responseCode)
                inputStream.bufferedReader().use { it.readText() }.also { disconnect() }
            }
            val getFalse = (URL("http://127.0.0.1:$port/api/backup?credentials=false").openConnection() as HttpURLConnection).run {
                assertEquals(200, responseCode)
                inputStream.bufferedReader().use { it.readText() }.also { disconnect() }
            }
            assertEquals(listOf(true, false), exportFlags)
            assertEquals("""{"credentials":true}""", getTrue)
            assertEquals("""{"credentials":false}""", getFalse)

            val payload = """{"version":1,"favorites":[]}"""
            val payloadBytes = payload.toByteArray(StandardCharsets.UTF_8)
            val postReplace = (URL("http://127.0.0.1:$port/api/backup?mode=replace").openConnection() as HttpURLConnection).run {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setFixedLengthStreamingMode(payloadBytes.size)
                outputStream.use { it.write(payloadBytes) }
                assertEquals(200, responseCode)
                inputStream.bufferedReader().use { it.readText() }.also { disconnect() }
            }
            val postMerge = (URL("http://127.0.0.1:$port/api/backup?mode=merge").openConnection() as HttpURLConnection).run {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setFixedLengthStreamingMode(payloadBytes.size)
                outputStream.use { it.write(payloadBytes) }
                assertEquals(200, responseCode)
                inputStream.bufferedReader().use { it.readText() }.also { disconnect() }
            }
            assertEquals(listOf(payload to true, payload to false), importCalls)
            assertTrue(postReplace.contains("ok:true"))
            assertTrue(postMerge.contains("ok:false"))
        } finally {
            server.stop()
        }
    }
}
