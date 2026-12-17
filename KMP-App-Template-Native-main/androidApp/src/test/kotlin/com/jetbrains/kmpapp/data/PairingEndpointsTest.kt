package com.jetbrains.kmpapp.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingEndpointsTest {
    private val pin = "ab".repeat(32)
    private val primary = "https://100.65.0.2:5443"
    private val ticket = PairingPayload(
        scheme = "lan-file-access", serverId = "lab", host = "100.65.0.2", preferredAppBaseUrl = primary,
        https = NetworkEndpointInfo(enabled = true, port = 5443, mode = "selfsigned", baseUrl = primary),
        certificateFingerprint = pin, pairCode = "012345", pairingHosts = listOf("192.168.137.1"),
    )

    private fun device(id: String = "lab", cert: String = pin) =
        """{"scheme":"lan-file-access","deviceId":"$id","certificateFingerprint":"$cert"}"""

    private fun runProbe(
        response: suspend (String) -> String,
        test: suspend (LanFileServerApi) -> Unit,
    ) = runBlocking {
        val engine = MockEngine { req ->
            assertEquals(HttpMethod.Get, req.method)
            assertEquals("/api/device", req.url.encodedPath)
            assertEquals(5443, req.url.port)
            assertTrue(req.url.parameters.isEmpty())
            assertNull(req.headers[HttpHeaders.Authorization])
            respond(response(req.url.host), headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val client = HttpClient(engine) { install(ContentNegotiation) { json() } }
        try {
            val api = LanFileServerApi(Json) { _, expected ->
                assertEquals(pin, expected)
                client
            }
            withTimeout(3000) { test(api) }
        } finally {
            client.close()
            engine.close()
        }
    }

    @Test fun slowDefaultRouteDoesNotBlockHotspot() = runProbe({ host ->
        if (host == ticket.host) delay(10000)
        device()
    }) { api ->
        assertEquals("https://192.168.137.1:5443", api.findPairingEndpoint(ticket))
    }

    @Test fun mismatchedDeviceAndPinCannotWin() = runProbe({ host ->
        when (host) {
            ticket.host -> device(id = "other")
            "10.1.1.1" -> device(cert = "cd".repeat(32))
            else -> { delay(75); device() }
        }
    }) { api ->
        val multi = ticket.copy(pairingHosts = listOf("10.1.1.1", "192.168.137.1"))
        assertEquals("https://192.168.137.1:5443", api.findPairingEndpoint(multi))
    }

    @Test fun noMatchEvenWhenOneHandshakeIsCancelled() = runProbe({ host ->
        if (host == ticket.host) throw CancellationException("TLS rejected")
        device(id = "other")
    }) { api ->
        val failure = runCatching { api.findPairingEndpoint(ticket) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException && failure.message.orEmpty().contains("身份验证"))
    }

    @Test fun disallowInvalidTargetsBeforeNetworkAccess() = runProbe({ error("unexpected connection") }) { api ->
        for (ip in listOf("127.0.0.1", "192.168.1.1:8080", "10.0.0.1/path", "169.254.1.1", "8.8.8.8", "10.0.0.999")) {
            val failure = runCatching { api.findPairingEndpoint(ticket.copy(pairingHosts = listOf(ip))) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
        }
    }
}
