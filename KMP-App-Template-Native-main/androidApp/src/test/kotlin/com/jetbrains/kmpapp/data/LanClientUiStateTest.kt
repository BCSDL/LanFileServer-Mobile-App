package com.jetbrains.kmpapp.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.serialization.json.Json

class LanClientUiStateTest {
    @Test
    fun localRemovalDoesNotClearSameNameOrNewerCopy() {
        val path = "/local/report.pdf"
        val history = DownloadHistoryItem("old", "report.pdf", "ok", localPath = path, localRevision = "v1")
        val other = history.copy(id = "other", localPath = "/other/report.pdf")
        val newer = history.copy(id = "new", localRevision = "v2")
        val task = DownloadTask("done", "host", "report.pdf", emptyList(), DownloadTaskKind.Files,
            status = DownloadTaskStatus.Succeeded, localPath = path, localRevision = "v1")
        val state = LanClientUiState(downloadHistory = listOf(history, other, newer), downloadQueue = listOf(task),
            lastDownloadedPath = path, lastDownloadedRevision = "v2")
        val removed = state.withoutLocalCopy(path, "v1")
        assertEquals(listOf(other, newer), removed.downloadHistory)
        assertEquals(path, removed.lastDownloadedPath)
        assertNull(removed.downloadQueue.single().localPath)
        assertNull(removed.withoutLocalCopy(path, "v2").lastDownloadedPath)
    }

    @Test
    fun legacyWritesDoNotImplicitlyGrantRenameOrDelete() {
        val item = Json.decodeFromString<FileItem>("""{"path":"/a.TXT","name":"a.TXT","permission":"readwrite"}""")
        assertFalse(item.canRename)
        assertFalse(item.rights.delete)
        val granted = item.copy(rights = FileRights(renameFile = true))
        assertTrue(granted.canRename)
        assertEquals("report.TXT", granted.renameTarget("report"))
        assertFalse(granted.copy(type = "folder").canRename)
        assertFalse(granted.copy(path = "/").canRename)
        assertThrows(IllegalArgumentException::class.java) { granted.copy(name = "noext").renameTarget("test.txt") }
    }

    private val pairingJson = Json { ignoreUnknownKeys = true }

    @Test
    fun scanningFillsHttpsFieldsAndClearsPreviousErrorTogether() {
        val pin = "ab".repeat(32)
        val payload = pairingJson.decodeFromString<PairingPayload>(
            """{"scheme":"lan-file-access","host":"192.168.0.8","port":5000,"serverId":"local",
                "https":{"enabled":true,"port":5443,"mode":"selfsigned","baseUrl":"https://192.168.0.8:5443",
                "certificateFingerprint":"$pin","certificateSubject":"example"},
                "pairCode":"012345","expiresAt":2000,"serverName":"工作站"}""",
        )
        payload.validateForScan(1999)
        val state = LanClientUiState(error = "previous", clientName = "test").withScannedPairing(payload)
        assertEquals("https://192.168.0.8:5443", state.manualHost)
        assertEquals("5443", state.manualPort)
        assertEquals("012345", state.pairCode)
        assertEquals("test", state.clientName)
        assertEquals(pin, state.discoveredDevice?.certificateFingerprint)
        assertNull(state.error)
        assertNull(state.pendingRequestId)
        assertThrows(IllegalArgumentException::class.java) { payload.validateForScan(2000) }
        assertThrows(IllegalArgumentException::class.java) {
            payload.copy(certificateFingerprint = "cd".repeat(32)).validateForScan(1999)
        }
    }

    @Test
    fun publicPairingUsesHttpsDefaultPortAndNeverDisplaysAnHttpFallback() {
        val payload = PairingPayload(preferredAppBaseUrl = "https://files.example.org/lan", port = 5000)
        val state = LanClientUiState().withScannedPairing(payload)
        assertEquals("443", state.manualPort)
        assertEquals(payload.preferredAppBaseUrl, state.manualHost)
        assertThrows(IllegalArgumentException::class.java) {
            state.withScannedPairing(payload.copy(preferredAppBaseUrl = "http://localhost:5000"))
        }
    }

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
