package lanfile

import com.jetbrains.kmpapp.data.LanApiException
import com.jetbrains.kmpapp.data.LanConnectionPolicy
import com.jetbrains.kmpapp.data.PairStatusResponse
import com.jetbrains.kmpapp.data.decodePairingPayload
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

@Serializable
internal data class Ticket(
    val id: String,
    val name: String,
    val base: String,
    val pin: String,
    val code: String,
    val expires: Long,
)

/** 只接受服务器声明的 HTTPS 地址；自签证书必须有唯一的 SHA-256 指纹。 */
internal fun parseTicket(raw: String): Ticket {
    val payload = json.decodePairingPayload(raw)
    val endpoint = requireNotNull(payload.https)
    val base = payload.preferredAppBaseUrl.ifBlank { endpoint.baseUrl }.trimEnd('/')
    require(endpoint.enabled && base == endpoint.baseUrl.trimEnd('/'))
    require(Regex("""https://(?:[a-zA-Z0-9.-]+|\[[0-9A-Fa-f:]+])(?::([0-9]{1,5}))?(?:/[a-zA-Z0-9._~-]+)*""")
        .matchEntire(base)?.let {
            it.groupValues[1].isEmpty() || it.groupValues[1].toInt() in 1..65535
        } == true)
    require(base.split('/').none { it == "." || it == ".." })
    val pins = listOfNotNull(payload.certificateFingerprint, endpoint.certificateFingerprint)
        .filter(String::isNotBlank).map { it.lowercase() }.distinct()
    val pin = pins.singleOrNull().orEmpty()
    require(pins.size <= 1)
    if (endpoint.mode == "selfsigned") require(pin.matches(Regex("[a-f0-9]{64}")))
    else require(pin.isEmpty())
    require(payload.serverId.isNotBlank() && payload.expiresAt > 0)
    val code = LanConnectionPolicy.normalizedPairCode(payload.pairCode)
    require(code == payload.pairCode.trim())
    return Ticket(payload.serverId, payload.serverName.ifBlank { payload.host }, base, pin, code, payload.expiresAt)
}

/** 原生边界不向 ArkTS 传播 Kotlin 异常或敏感请求内容。 */
fun readTicket(raw: String): String = try {
    json.encodeToString(Ticket.serializer(), parseTicket(raw))
} catch (_: IllegalArgumentException) {
    ""
}

/** 只接收本次请求所对应的服务器签发的凭据，保留扫码时确认的地址和指纹。 */
fun approvedToken(raw: String, requestId: String, serverId: String): String = try {
    val reply = json.decodeFromString<PairStatusResponse>(raw)
    require(reply.requestId == requestId && reply.server?.serverId == serverId && reply.status == "approved")
    reply.token.orEmpty().takeIf { it.isNotBlank() && it.none(Char::isWhitespace) }.orEmpty()
} catch (_: IllegalArgumentException) {
    ""
}

fun authorizationStatus(status: Int): Int {
    val error = LanApiException(status, "")
    return when {
        error.isAuthorizationFailure -> 401
        error.isPermissionDenied -> 403
        else -> 0
    }
}
