package com.jetbrains.kmpapp.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VerifiedDownloadTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = PairedServer("demo", "demo", "localhost", 5443, baseUrl = "https://localhost:5443", token = "test")
    private val item = FileItem("test", "a b", "/a + b")

    @Test fun sharedDownloadRequiresExplicitSuccessForNegotiatedEmptyAndLargeFiles() = runBlocking {
        for (size in listOf(0, 131073)) {
            val content = ByteArray(size) { it.toByte() }
            val expected = java.security.MessageDigest.getInstance("SHA-256").digest(content)
                .joinToString("") { "%02x".format(it) }
            var status = HttpStatusCode.NoContent
            var calls = 0
            val engine = MockEngine { request ->
                assertEquals("Bearer test", request.headers[HttpHeaders.Authorization])
                assertEquals(item.path, request.url.parameters["path"])
                when (request.url.encodedPath) {
                    "/api/download" -> respond(content, headers = headersOf(
                        "X-LFS-Verify" to listOf("sha256"), HttpHeaders.ETag to listOf("\"v1\""),
                        HttpHeaders.ContentLength to listOf(size.toString()),
                    ))
                    "/api/download/verify" -> {
                        calls++
                        assertEquals("\"v1\"", request.headers[HttpHeaders.IfMatch])
                        assertEquals(expected, request.headers["X-Content-SHA256"])
                        respond("", status)
                    }
                    else -> error("Unexpected path")
                }
            }
            val client = HttpClient(engine) { install(HttpTimeout) }
            try {
                val api = LanFileServerApi(client, Json)
                val stage = temp.newFile()
                suspend fun stream() = api.downloadTo(server, listOf(item), false, stage.path)
                assertEquals(size.toLong(), stream())
                assertEquals(size, api.download(server, item).size)
                for (code in listOf(200, 401, 403, 412, 422, 503)) {
                    status = HttpStatusCode.fromValue(code)
                    val error = runCatching { stream() }.exceptionOrNull()
                    assertEquals(code, (error as LanApiException).statusCode)
                }
                assertEquals(8, calls)
            } finally {
                client.close()
                engine.close()
            }
        }
    }
}
