package com.jetbrains.kmpapp.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.serialization.json.Json

class LanClientUiStateTest {
    @Test
    fun imageCapabilitiesKeepLegacyAndPortableServersDistinct() {
        val legacy = Json.decodeFromString<DeviceInfo>("""{"deviceId":"legacy"}""")
        val portable = Json.decodeFromString<DeviceInfo>("""{"deviceId":"portable","capabilities":{"thumbnails":false}}""")
        val desktop = Json.decodeFromString<DeviceInfo>("""{"deviceId":"desktop","capabilities":{"thumbnails":true}}""")
        assertTrue(legacy.capabilities.thumbnails)
        assertFalse(portable.capabilities.thumbnails)
        assertTrue(desktop.capabilities.thumbnails)
    }

    @Test
    fun readonlyRootDisablesMutationsForWritableClient() {
        assertFalse(stateForRoot(Permissions.ReadOnly).canMutateCurrentFolder)
    }

    @Test
    fun writableRootEnablesMutationsForWritableClient() {
        assertTrue(stateForRoot(Permissions.ReadWrite).canMutateCurrentFolder)
    }

    @Test
    fun missingRootPermissionKeepsCompatibilityWithOlderServers() {
        assertTrue(stateForRoot("").canMutateCurrentFolder)
    }

    @Test
    fun publicPairCodeKeepsCaseAndUrlSafeCharacters() {
        assertEquals(
            "AbC_123-xyZ",
            LanConnectionPolicy.normalizedPairCode("  AbC_123-xyZ\r\n"),
        )
    }

    @Test
    fun pairingRequiresHttpsRegardlessOfCertificateMode() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { LanConnectionPolicy.secureBase("http://host:5000") }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { LanConnectionPolicy.secureBase("https://user@host") }
        assertEquals("https://host:5443", LanConnectionPolicy.secureBase("https://host:5443/"))
    }

    @Test
    fun pinsAreIsolatedByOrigin() {
        LanCertificatePins.synchronize("https://localhost:15443", "a".repeat(64))
        assertNull(LanCertificatePins.expected("https://localhost:15444"))
        assertEquals("a".repeat(64), LanCertificatePins.expected("https://localhost:15443"))
        LanCertificatePins.synchronize("https://localhost:15443", null)
    }

    @Test
    fun publicCertificateNullDecodesFromServerPayload() {
        val device = Json.decodeFromString<DeviceInfo>(
            """{"deviceId":"server-1","preferredAppBaseUrl":"https://files.example.com","certificateFingerprint":null,"https":{"enabled":true,"baseUrl":"https://files.example.com","certificateFingerprint":null}}""",
        )

        assertNull(device.certificateFingerprint)
        assertNull(device.https?.certificateFingerprint)
    }

    @Test
    fun tokenExpiryDecodesFromApprovedPairingStatus() {
        val status = Json.decodeFromString<PairStatusResponse>(
            """{"requestId":"request-1","status":"approved","clientTokenExpiresAt":"2027-01-01T00:00:00Z","token":"secret"}""",
        )

        assertEquals("2027-01-01T00:00:00Z", status.clientTokenExpiresAt)
    }

    private fun stateForRoot(rootPermission: String): LanClientUiState {
        val server = PairedServer(
            serverId = "server-1",
            serverName = "Server",
            host = "127.0.0.1",
            port = 5000,
            token = "token",
            permission = Permissions.ReadWrite,
        )
        return LanClientUiState(
            servers = listOf(server),
            selectedServerId = server.serverId,
            breadcrumbs = listOf(
                Breadcrumb("共享目录", null, "/"),
                Breadcrumb("Root", "root-1", "/", rootPermission),
            ),
        )
    }

    private object Permissions {
        const val ReadOnly = "readonly"
        const val ReadWrite = "readwrite"
    }
}
