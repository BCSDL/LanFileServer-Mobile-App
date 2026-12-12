package com.jetbrains.kmpapp.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewCompatibilityTest {
    private val photo = FileItem(rootId = "r", name = "a b.png", path = "/a b.png")
    private val server = PairedServer("demo", "demo", "localhost", 5443, baseUrl = "https://localhost:5443", token = "test")

    private fun withServer(
        metadata: String,
        status: HttpStatusCode,
        check: suspend (LanClientRepository, List<String>) -> Unit,
    ) = runBlocking {
        val calls = mutableListOf<String>()
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            calls.add(path)
            when (path) {
                "/api/device" -> respond(metadata, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                "/api/thumbnail" -> respond("image", status)
                else -> error("Unexpected request: $path")
            }
        }
        val format = Json { ignoreUnknownKeys = true }
        val client = HttpClient(engine) { install(ContentNegotiation) { json(format) } }
        try {
            val repository = LanClientRepository(
                LanFileServerApi(client, format), LanClientStorage(KeyValueStore(), format), FileDownloadStore(), format,
            )
            check(repository, calls)
        } finally {
            client.close()
            engine.close()
        }
    }

    @Test
    fun plaintextCredentialsDoNotReachNetwork() = runBlocking {
        var calls = 0
        val client = HttpClient(MockEngine { calls++; error("Unexpected network request") })
        try {
            val api = LanFileServerApi(client, Json)
            val http = "http://localhost:5000"
            assertTrue(runCatching { api.requestPairing(http, "demo", "id", "name") }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { api.pairStatus(http, "request") }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { api.listenPairEvents(http, "request") {} }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { api.thumbnail(server.copy(baseUrl = http), photo, 32) }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(0, calls)
        } finally { client.close() }
    }

    @Test
    fun portableSkipsImageTrafficButKeepsTextSummariesAndManualPreview() =
        withServer("""{"deviceId":"demo","capabilities":{"thumbnails":false}}""", HttpStatusCode.OK) { repo, calls ->
            assertNull(repo.thumbnail(server, photo))
            assertFalse(repo.canAutoThumbnail(server, photo))
            assertTrue(repo.canAutoThumbnail(server, photo.copy(name = "report.txt")))
            val preview = repo.preview(server, photo)
            assertTrue(preview.imageBase64.isEmpty())
            assertTrue(preview.streamUrl.endsWith("/api/stream?rootId=r&path=%2Fa%20b.png"))
            assertEquals(listOf("/api/device"), calls)
        }

    @Test
    fun legacyServerUsesThumbnailEndpoint() =
        withServer("""{"deviceId":"demo"}""", HttpStatusCode.OK) { repo, calls ->
            assertTrue(repo.preview(server, photo).imageBase64.isNotEmpty())
            assertEquals(listOf("/api/device", "/api/thumbnail"), calls)
        }

    @Test
    fun notImplementedIsRememberedOnlyForThatServer() =
        withServer("""{"deviceId":"demo"}""", HttpStatusCode.NotImplemented) { repo, calls ->
            assertNull(repo.thumbnail(server, photo))
            assertTrue(repo.preview(server, photo).streamUrl.isNotEmpty())
            assertTrue(repo.canAutoThumbnail(server.copy(serverId = "other"), photo))
            assertEquals(listOf("/api/device", "/api/thumbnail"), calls)
        }

    @Test
    fun forbiddenDoesNotFallBackToOriginalImage() =
        withServer("""{"deviceId":"demo"}""", HttpStatusCode.Forbidden) { repo, calls ->
            val failure = runCatching { repo.preview(server, photo) }.exceptionOrNull()
            assertTrue(failure is LanApiException && failure.isPermissionDenied)
            assertEquals(listOf("/api/device", "/api/thumbnail"), calls)
        }
}
