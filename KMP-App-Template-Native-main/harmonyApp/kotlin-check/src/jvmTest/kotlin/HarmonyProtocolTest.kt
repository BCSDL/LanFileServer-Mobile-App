package lanfile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HarmonyProtocolTest {
    private val pin = "ab".repeat(32)
    private val qr = """{"scheme":"lan-file-access","serverId":"room","serverName":"工作站","host":"192.168.0.2",
        "pairCode":"AZ-X_09","expiresAt":1900000000000,"unknown":1,"certificateFingerprint":"$pin",
        "https":{"enabled":true,"mode":"selfsigned","baseUrl":"https://192.168.0.2:5443/","certificateFingerprint":"$pin"}}"""
    private val reply = """{"requestId":"one","status":"approved","token":"result","server":{"serverId":"room"}}"""

    @Test fun validTicket() {
        val ticket = parseTicket(qr)
        assertEquals("AZ-X_09", ticket.code)
        assertEquals("工作站", ticket.name)
        assertEquals("https://192.168.0.2:5443", ticket.base)
        assertTrue(readTicket(qr).contains(pin))
    }

    @Test fun publicProxy() {
        val proxy = qr.replace("selfsigned", "proxy").replace("\"$pin\"", "null")
            .replace("192.168.0.2:5443", "files.example.org/lan")
        assertEquals("", parseTicket(proxy).pin)
        assertEquals("https://files.example.org/lan", parseTicket(proxy).base)
    }

    @Test fun badPins() {
        assertEquals("", readTicket(qr.replaceFirst(pin, "11".repeat(32))))
        assertEquals("", readTicket(qr.replace(pin, "")))
        assertEquals("", readTicket(qr.replace("selfsigned", "proxy")))
    }

    @Test fun invalidPayloads() {
        for (invalid in listOf("not json", qr.replace("https://", "http://"), qr.replace("5443", "99999"),
            qr.replace("5443", "5443@other"), qr.replace("AZ-X_09", ""), qr.replace("lan-file-access", "share"))) {
            assertEquals("", readTicket(invalid))
        }
    }

    @Test fun scanErrorsDoNotIncludeQrSecrets() {
        for (input in listOf("WIFI:T:WPA;P:private-value;;", "https://host/share/one?key=private-value",
            """{"pairCode":"private-value","port":[]}""")) {
            val failure = runCatching { parseTicket(input) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertTrue(!failure.message.orEmpty().contains("private-value"))
        }
    }

    @Test fun approvalMatchesBothIds() {
        assertEquals("result", approvedToken(reply, "one", "room"))
        assertEquals("", approvedToken(reply, "two", "room"))
        assertEquals("", approvedToken(reply, "one", "other"))
        assertEquals("", approvedToken(reply.replace("approved", "pending"), "one", "room"))
    }

    @Test fun permissionIsNotRevocation() {
        assertEquals(401, authorizationStatus(401))
        assertEquals(403, authorizationStatus(403))
        assertEquals(0, authorizationStatus(500))
    }
}
