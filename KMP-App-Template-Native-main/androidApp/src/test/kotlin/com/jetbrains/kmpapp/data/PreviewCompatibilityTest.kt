package com.jetbrains.kmpapp.data

import io.ktor.client.HttpClient
import com.jetbrains.kmpapp.screens.usesDarkTheme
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
    @Test
    fun channelsAreOptInAndSkipOnlyAppliesToOneRelease() {
        val defaults = UpdateSettings()
        assertFalse(defaults.due(100L))
        val start = defaults.copy(enabled = true, lastCheck = 100L)
        assertFalse(start.due(86_400_099L))
        assertTrue(start.due(86_400_100L))
        val release = start.parseRelease("""{"tag_name":"v3.10.0","url":"https://other.org"}""")
        assertTrue(release.available)
        assertEquals("https://github.com/BCSDL/LanFileServer-Mobile-App/releases/latest", release.page)
        val skip = release.copy(skipped = "3.10.0")
        assertFalse(skip.available)
        assertTrue(skip.parseRelease("""{"tag_name":"3.10.1"}""").available)
        assertFalse(skip.copy(latest = "3.1.0").available)
        assertFalse(skip.withChannel("https://example.org/manifest").available)
        assertTrue(runCatching { start.parseRelease("""{"tag_name":"v4.0.0-beta"}""") }.isFailure)
    }

    @Test
    fun customFeedDoesNotReceiveFileCredentialsOrOpenOtherSites() = runBlocking {
        val feed = UpdateSettings().withChannel("https://example.org/releases.json")
        for (url in listOf("http://example.org", "https://user@example.org", "https://example.org/?key=X")) {
            assertTrue(runCatching { feed.withChannel(url) }.isFailure)
        }
        val json = """{"version":"4.1.1","url":"https://example.org/download"}"""
        assertTrue(runCatching { feed.parseRelease(json.replace("example.org", "other.org")) }.isFailure)
        val client = HttpClient(MockEngine { request ->
            assertNull(request.headers[HttpHeaders.Authorization])
            assertNull(request.headers[HttpHeaders.Cookie])
            assertEquals(feed.channel, request.url.toString())
            respond(json)
        })
        client.use { assertTrue(feed.fetch(it).available) }
    }

    @Test
    fun themeOverridesBothSystemAppearances() {
        for (dark in listOf(true, false)) {
            assertEquals(dark, usesDarkTheme(ThemeMode.System, dark))
            assertTrue(usesDarkTheme(ThemeMode.Dark, dark))
            assertFalse(usesDarkTheme(ThemeMode.Light, dark))
        }
    }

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
                "/api/stream" -> {
                    val length = if (request.url.parameters["path"] == "/large.png") 5_000_000 else 5
                    assertEquals("bytes=0-" + (length - 1), request.headers[HttpHeaders.Range])
                    assertEquals("\"v1\"", request.headers[HttpHeaders.IfRange])
                    respond(ByteArray(length), status, headersOf(
                        HttpHeaders.ContentRange to listOf("bytes 0-" + (length - 1) + "/" + length),
                        HttpHeaders.ContentLength to listOf(length.toString()),
                    ))
                }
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
    fun mediaUsesAuthenticatedStreamWithoutPrefetchingFilesOrFollowingPlaylists() =
        withServer("{}", HttpStatusCode.OK) { repo, calls ->
            val paired = server.copy(certificateFingerprint = "af".repeat(32))
            val formats = mapOf(
                PreviewKind.Video to "MP4 m4v MOV qt webm mkv avi 3gp 3gpp 3g2 mpg mpeg m2ts mts flv wmv ogv",
                PreviewKind.Audio to "mp3 m4a M4B aac wav wave flac ogg oga opus aif aiff aifc caf amr ac3 eac3 mka weba wma",
            )
            for ((kind, extensions) in formats) {
                for (ext in extensions.split(" ")) {
                    val name = "片段 #1+2.$ext"
                    val file = photo.copy(name = name, path = "/$name", size = 5_000_000_000)
                    assertTrue(repo.canPreview(file))
                    assertFalse(repo.canAutoThumbnail(paired, file))
                    val media = repo.preview(paired, file)
                    assertEquals(media, repo.rowThumbnail(paired, file))
                    assertEquals(kind, media.kind)
                    assertEquals(file.size, media.size)
                    assertEquals(paired.token, media.bearerToken)
                    assertEquals(paired.certificateFingerprint, media.certificateFingerprint)
                    assertEquals("https://localhost:5443/api/stream?rootId=r&path=%2F%E7%89%87%E6%AE%B5%20%231%2B2.$ext", media.streamUrl)
                }
            }
            assertFalse(repo.canPreview(photo.copy(name = "external.m3u8")))
            assertFalse(repo.canPreview(photo.copy(name = "external.mpd")))
            assertTrue(calls.isEmpty())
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
            assertTrue(preview.coverBytes == null)
            assertTrue(preview.streamUrl.endsWith("/api/stream?rootId=r&path=%2Fa%20b.png"))
            assertEquals(listOf("/api/device"), calls)
        }

    @Test
    fun photoPagingFollowsVisibleOrderAndSkipsRestrictedItems() =
        withServer("{}", HttpStatusCode.OK) { repo, calls ->
            val original = repo.preview(server, photo)
            val next = photo.copy(path = "/z.png")
            val hidden = photo.copy(path = "/locked.png", rights = FileRights(preview = false))
            val items = listOf(photo, hidden, photo.copy(path = "/other.png", rootId = "other"),
                photo.copy(name = "doc.pdf", path = "/doc.pdf"), next)
            assertEquals(next, repo.adjacentPhoto(items, original, 1))
            assertEquals(photo, repo.adjacentPhoto(items, repo.preview(server, next), -1))
            assertNull(repo.adjacentPhoto(items, original, -1))
            assertNull(repo.adjacentPhoto(items.drop(1), original, 1))
            assertTrue(calls.isEmpty())
        }

    @Test
    fun originalImageSampleRequiresAuthorizedBoundedRange() {
        val meta = """{"deviceId":"demo","capabilities":{"thumbnails":false,"validatedRanges":true}}"""
        val small = photo.copy(size = 5, etag = "v1")
        withServer(meta, HttpStatusCode.PartialContent) { repo, calls ->
            assertNull(repo.rowThumbnail(server, small.copy(rights = FileRights(preview = false))))
            assertNull(repo.rowThumbnail(server, small.copy(size = MAX_COVER_INPUT + 1L)))
            assertTrue(repo.rowThumbnail(server, small)?.coverBytes?.isNotEmpty() == true)
            val large = small.copy(path = "/large.png", size = 5_000_000)
            assertEquals(5_000_000, repo.rowThumbnail(server, large)?.coverBytes?.size)
            assertEquals(listOf("/api/device", "/api/stream", "/api/stream"), calls)
        }
        withServer(meta, HttpStatusCode.OK) { repo, _ ->
            assertNull(repo.rowThumbnail(server, small))
        }
    }

    @Test
    fun mismatchedDeviceDoesNotReceiveThumbnailRequests() =
        withServer("""{"deviceId":"different","capabilities":{"thumbnails":true}}""", HttpStatusCode.OK) { repo, calls ->
            assertNull(repo.rowThumbnail(server, photo))
            assertEquals(listOf("/api/device"), calls)
        }

    @Test
    fun legacyServerUsesThumbnailEndpoint() =
        withServer("""{"deviceId":"demo"}""", HttpStatusCode.OK) { repo, calls ->
            assertTrue(repo.preview(server, photo).streamUrl.contains("/api/stream?"))
            assertTrue(calls.isEmpty())
            assertTrue(repo.rowThumbnail(server, photo)?.coverBytes?.isNotEmpty() == true)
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
    fun originalOfficeImagesAndPdfUsePinnedStreamsWithoutPrefetch() =
        withServer("{}", HttpStatusCode.OK) { repo, calls ->
            for (ext in "doc docx xls xlsx ppt pptx pdf rtf odt ods odp jpg webp avif heic tiff".split(" ")) {
                val file = photo.copy(name = "x.$ext", path = "/x.$ext")
                val preview = repo.preview(server, file)
                assertTrue(preview.streamUrl.endsWith("/api/stream?rootId=r&path=%2Fx.$ext"))
                assertEquals(server.token, preview.bearerToken)
            }
            assertTrue(calls.isEmpty())
        }

    @Test
    fun forbiddenDoesNotFallBackToOriginalImage() =
        withServer("""{"deviceId":"demo"}""", HttpStatusCode.Forbidden) { repo, calls ->
            assertNull(repo.rowThumbnail(server, photo))
            val denied = photo.copy(rights = photo.rights.copy(preview = false))
            assertTrue(runCatching { repo.preview(server, denied) }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(listOf("/api/device", "/api/thumbnail"), calls)
        }
}
